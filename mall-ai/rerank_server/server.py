"""A2.2 L1 精排 sidecar：本地 cross-encoder（`bge-reranker-v2-m3`）的 CPU 推理服务。

🔴 为什么单开一个进程而不是塞进 `app/`：
  1. torch 是**可选依赖**（`mall-ai/requirements.txt` 刻意不含它）—— 主服务的镜像/venv 不该为了一个
     "配了才启用"的能力变重；
  2. 模型常驻约 1~2 GB，独立进程才能单独起停；
  3. 零 per-query 费用的**结构事实**就是"模型在本机、调用走 127.0.0.1"（判据① 的断网跑通证这个）。

跑法（模型目录见 `--model-dir`，默认读同目录下 `models/`）：
    .venv\\Scripts\\python.exe -m uvicorn rerank_server.server:app --host 127.0.0.1 --port 8011
依赖：`pip install -r rerank_server/requirements.txt`（torch CPU 档 + transformers）。

⛔ 本文件**不发任何云端请求**：它是"断网可跑"这条判据的承载体。
"""

from __future__ import annotations

import os
import time
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, Field

MODEL_DIR = Path(os.environ.get("MALL_RERANK_MODEL_DIR", Path(__file__).resolve().parent / "models"))
INTERNAL_TOKEN = os.environ.get("MALL_INTERNAL_TOKEN", "")
MAX_PAIRS = int(os.environ.get("MALL_RERANK_MAX_PAIRS", "200"))

app = FastAPI(title="mall-ai rerank sidecar", version="1.0")
_state: dict = {"model": None, "tokenizer": None, "torch": None, "loaded_ms": None}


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
    _state["model"] = model
    _state["torch"] = torch
    _state["loaded_ms"] = int((time.monotonic() - started) * 1000)


@app.get("/health")
def health() -> dict:
    return {"code": 200, "modelDir": str(MODEL_DIR), "modelDirExists": MODEL_DIR.exists(),
            "loaded": _state["model"] is not None, "loadedMs": _state["loaded_ms"],
            "maxPairs": MAX_PAIRS, "tokenSet": bool(INTERNAL_TOKEN)}


@app.post("/rerank")
def rerank(req: RerankRequest, x_mall_internal_token: str = Header(default="")) -> dict:
    # 与主服务的内部口同口径：缺/错凭据一律真 401（这是会吃 CPU 的口，不能匿名驱动）
    if INTERNAL_TOKEN and x_mall_internal_token != INTERNAL_TOKEN:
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
