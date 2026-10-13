"""A2.2 L1 精排 sidecar：本地 cross-encoder（`bge-reranker-v2-m3`）的 CPU 推理服务。

🔴 为什么单开一个进程而不是塞进 `app/`：
  1. torch 是**可选依赖**（`mall-ai/requirements.txt` 刻意不含它）—— 主服务的镜像/venv 不该为了一个
     "配了才启用"的能力变重；
  2. 模型常驻约 1~2 GB，独立进程才能单独起停；
  3. 零 per-query 费用的**结构事实**就是"模型在本机、调用走 127.0.0.1"（判据① 的断网跑通证这个）。

跑法（模型目录见 `--model-dir`，默认读同目录下 `models/`）：
    .venv\\Scripts\\python.exe -m uvicorn rerank_server.server:app --host 127.0.0.1 --port 8011
依赖：`pip install -r rerank_server/requirements.txt`（torch CPU 档 + transformers）。

🔴 **必须配 `MALL_INTERNAL_TOKEN`**（与主服务同一枚，主服务经 `X-Mall-Internal-Token` 发过来）：
   没配 ⇒ `/rerank` 一律 503（**fail-closed**，⛔ 不做匿名服务）。旧写法 `if INTERNAL_TOKEN and …`
   在未配置时把守卫整段跳过 ⇒ 任何本机进程都能匿名驱动这个吃 CPU 的口（批116 修）。

🔴 **量化档（`MALL_RERANK_QUANTIZE`，缺省 `int8`）**：2026-10-01 批72-补 实测把 fp32 换成
   **持久化权重 int8 动态量化**（`torch.ao.quantization.quantize_dynamic` 只量 `nn.Linear`）后，
   同一批真商品语料上 **N=20 P50 3819 ms → 1737 ms（2.20×）**，且排名不变（top-5 全同、top-1 同）。
   量化**失败一律回落 fp32 并打 WARNING**（绝不因为一个档位把 sidecar 弄得起不来）。
   要回旧档：`MALL_RERANK_QUANTIZE=none`。⚠️ 该 API 在 torch 里有 deprecation 警告（迁 `torchao`），
   因此**必须有回落**——哪天它真被移除了，这里退化成 fp32 而不是 500。

⛔ 本文件**不发任何云端请求**：它是"断网可跑"这条判据的承载体。
"""

from __future__ import annotations

import hmac
import logging
import os
import time
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, Field

LOGGER = logging.getLogger("mall-ai.rerank-server")

MODEL_DIR = Path(os.environ.get("MALL_RERANK_MODEL_DIR", Path(__file__).resolve().parent / "models"))
INTERNAL_TOKEN = os.environ.get("MALL_INTERNAL_TOKEN", "")
MAX_PAIRS = int(os.environ.get("MALL_RERANK_MAX_PAIRS", "200"))

QUANTIZE_MODES = ("int8", "none")


def resolve_quantize_mode(value: str | None) -> str:
    """把 `MALL_RERANK_QUANTIZE` 规整成 `int8` | `none`。

    缺省/空串 ⇒ `int8`（延迟是卡上那条未达标项，缺省就该是修好的那一档）；
    **未知值当场报错**（fail-loud，与主服务「缺配置起不来」同口径）——⛔ 别猜一个近似档。
    """
    mode = (value or "").strip().lower() or "int8"
    if mode not in QUANTIZE_MODES:
        raise ValueError(f"MALL_RERANK_QUANTIZE 只认 {QUANTIZE_MODES}，实际是 {value!r}")
    return mode


QUANTIZE_MODE = resolve_quantize_mode(os.environ.get("MALL_RERANK_QUANTIZE"))

app = FastAPI(title="mall-ai rerank sidecar", version="1.0")
_state: dict = {"model": None, "tokenizer": None, "torch": None, "loaded_ms": None,
                "quantized": False, "quantize_error": None}


class RerankRequest(BaseModel):
    query: str = Field(min_length=1, max_length=500)
    documents: list[str] = Field(min_length=1, max_length=MAX_PAIRS)


def _load() -> None:
    if _state["model"] is not None:
        return
    import torch  # noqa: PLC0415 - 延迟导入：装了才可能起得来
    from transformers import AutoModelForSequenceClassification, AutoTokenizer  # noqa: PLC0415

    started = time.monotonic()
    _state["tokenizer"] = AutoTokenizer.from_pretrained(str(MODEL_DIR))
    model = AutoModelForSequenceClassification.from_pretrained(str(MODEL_DIR))
    model.eval()
    if QUANTIZE_MODE == "int8":
        try:
            from torch.ao.quantization import quantize_dynamic  # noqa: PLC0415

            model = quantize_dynamic(model, {torch.nn.Linear}, dtype=torch.qint8)
            model.eval()
            _state["quantized"] = True
        except Exception as e:  # noqa: BLE001 - 档位坏掉只该降级，不该让 sidecar 起不来
            _state["quantized"] = False
            _state["quantize_error"] = f"{type(e).__name__}: {e}"
            LOGGER.warning("int8 量化失败 ⇒ 回落 fp32（服务照常）：%s", _state["quantize_error"])
    _state["model"] = model
    _state["torch"] = torch
    _state["loaded_ms"] = int((time.monotonic() - started) * 1000)


@app.get("/health")
def health() -> dict:
    return {"code": 200, "modelDir": str(MODEL_DIR), "modelDirExists": MODEL_DIR.exists(),
            "loaded": _state["model"] is not None, "loadedMs": _state["loaded_ms"],
            "maxPairs": MAX_PAIRS, "tokenSet": bool(INTERNAL_TOKEN),
            "quantizeMode": QUANTIZE_MODE, "quantized": _state["quantized"],
            "quantizeError": _state["quantize_error"]}


@app.post("/rerank")
def rerank(req: RerankRequest, x_mall_internal_token: str = Header(default="")) -> dict:
    # 与主服务的内部口同口径：缺/错凭据一律真 401（这是会吃 CPU 的口，不能匿名驱动）
    if not INTERNAL_TOKEN:
        # 🔴 fail-closed：**没配凭据就不服务**（旧写法 `if INTERNAL_TOKEN and …` 在未配置时
        #    守卫整段跳过 ⇒ 匿名可调）。退回 503 而不是 200，调用方按非 200 走熔断回落（rerank.py:74）。
        raise HTTPException(status_code=503, detail="内部凭据未配置（MALL_INTERNAL_TOKEN）⇒ 拒绝服务")
    if not hmac.compare_digest(x_mall_internal_token.encode("utf-8"), INTERNAL_TOKEN.encode("utf-8")):
        # 批342：恒时比较（与主服务 `_internal_token_matches`、Java `MessageDigest.isEqual` 同口径）
        raise HTTPException(status_code=401, detail="缺少内部凭据")
    if not MODEL_DIR.exists():
        raise HTTPException(status_code=503, detail=f"模型目录不存在：{MODEL_DIR}")
    _load()
    torch = _state["torch"]
    started = time.monotonic()
    pairs = [(req.query, d) for d in req.documents]
    with torch.no_grad():
        batch = _state["tokenizer"]([p[0] for p in pairs], [p[1] for p in pairs],
                                    padding=True, truncation=True, max_length=512, return_tensors="pt")
        logits = _state["model"](**batch).logits.view(-1)
        scores = torch.sigmoid(logits).tolist()
    return {"code": 200, "scores": [round(float(s), 6) for s in scores],
            "model": MODEL_DIR.name, "tookMs": int((time.monotonic() - started) * 1000)}
