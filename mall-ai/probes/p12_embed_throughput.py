"""p12 · embedding 吞吐探针（AI/RAG 优化战役 阶段0-2）。

为什么要有这一枪：用户 2026-10-09 拍的第三格是「**先跑吞吐探针再定规模**」——
批251 只量到"生成 1 万条语料 0.79 s"，那是**造数据**的速度，跟"把它们变成向量"完全是两件事。
没有这一枪，`--products` 那个数字就是拍的。

量的是**现网那条路**，不是理想路径（口径逐字对齐被测代码）：
  - 文本配方 = `f"{name} {sub_title} {keywords}"`（`jobs/embedding_job.py:216` 同一行）；
  - 端点 = `POST /api/embeddings`、`{'model','prompt'}` 一次一条（`app/retrieval/embedding.py:25`）；
  - 灌索引 = `for pid in need:` 顺序 await（`embedding_job.py:214-217`）⇒ **零并发**。

于是本探针量四档，就是为了回答"顺序单条到底浪费了多少"：
  A 冷启动首条（模型载入 —— 生产上第一次查询的延迟就是它）
  B 顺序单条（= 现网灌索引路径，N 条）
  C 批量 `/api/embed`（`input` 传数组；老版本 ollama 没有这个端点 ⇒ 404 就照实报，⛔ 不假装）
  D 并发单条（同一枚端点、asyncio 并发 —— 不改代码就能上的那一档）

🔴 零 LLM 花费（本机 ollama）、零写库、零 DDL。ES 侧写入成本（`?refresh=true` 逐条 PUT）
   **不在本探针内** —— 那要隧道 + 云机 ES，单独量（见日志 🟡）。

用法：
    python probes/p12_embed_throughput.py --seq 60 --batch 96 --concurrency 4
"""

from __future__ import annotations

import argparse
import asyncio
import json
import statistics
import sys
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from jobs import corpus_gen as cg  # noqa: E402

BASE = "http://127.0.0.1:11434"
MODEL = "bge-m3:latest"
DIMS = 1024


def texts(count: int, seed: int = 20261009) -> list[str]:
    """真语料的文本（与 `embedding_job.py:216` 同一配方），⛔ 不用 "hello world" 那种假负载。"""
    docs = cg.gen_products(count, seed=seed)
    return [f"{d.name} {d.sub_title} {d.keywords}".strip() for d in docs]


async def one(client: httpx.AsyncClient, text: str) -> tuple[float, int]:
    """一次单条嵌入。返回 (秒, 维度)。"""
    t0 = time.monotonic()
    r = await client.post(f"{BASE}/api/embeddings", json={"model": MODEL, "prompt": text}, timeout=180.0)
    if r.status_code != 200:
        raise RuntimeError(f"/api/embeddings HTTP {r.status_code}：{r.text[:120]}")
    vec = r.json().get("embedding") or []
    return time.monotonic() - t0, len(vec)


async def batch(client: httpx.AsyncClient, chunk: list[str]) -> tuple[float, int, str]:
    """一次批量嵌入（`/api/embed`，`input` 传数组）。返回 (秒, 拿到几条向量, 形状说明)。"""
    t0 = time.monotonic()
    r = await client.post(f"{BASE}/api/embed", json={"model": MODEL, "input": chunk}, timeout=600.0)
    if r.status_code == 404:
        return time.monotonic() - t0, 0, "endpoint-404（这版 ollama 没有 /api/embed）"
    if r.status_code != 200:
        raise RuntimeError(f"/api/embed HTTP {r.status_code}：{r.text[:160]}")
    body = r.json()
    vecs = body.get("embeddings") or []
    return time.monotonic() - t0, len(vecs), f"embeddings={len(vecs)} dims={len(vecs[0]) if vecs else 0}"


def pct(samples: list[float], p: float) -> float:
    ordered = sorted(samples)
    idx = min(len(ordered) - 1, max(0, int(round(p / 100 * (len(ordered) - 1)))))
    return round(ordered[idx] * 1000, 1)


async def run(seq_n: int, batch_n: int, concurrency: int, batch_size: int) -> dict:
    pool = texts(max(seq_n, batch_n, concurrency * 8))
    report: dict = {"model": MODEL, "base": BASE, "textCharsAvg":
                    round(statistics.mean(len(t) for t in pool), 1)}
    async with httpx.AsyncClient(timeout=httpx.Timeout(600.0, connect=5.0), trust_env=False) as client:
        # 🔴 trust_env=False：与 `app/main.py:134` 同口径 —— httpx 默认读 Windows 系统代理，
        #    会把发给 127.0.0.1 的请求也丢进代理 ⇒ 502 空体，看着像 ollama 挂了。

        # A 冷启动首条
        t0 = time.monotonic()
        first_secs, first_dims = await one(client, pool[0])
        report["A_coldStart"] = {"ms": round(first_secs * 1000, 1), "dims": first_dims,
                                 "wallMs": round((time.monotonic() - t0) * 1000, 1)}

        # B 顺序单条（现网灌索引路径）
        samples: list[float] = []
        t0 = time.monotonic()
        dims = 0
        for text in pool[1:1 + seq_n]:
            secs, dims = await one(client, text)
            samples.append(secs)
        wall = time.monotonic() - t0
        report["B_sequential"] = {
            "n": len(samples), "wallSeconds": round(wall, 2),
            "docsPerSecond": round(len(samples) / wall, 2),
            "p50ms": pct(samples, 50), "p95ms": pct(samples, 95),
            "maxMs": round(max(samples) * 1000, 1), "dims": dims,
            "extrapolate": {"10k_minutes": round(10_000 / (len(samples) / wall) / 60, 1),
                            "100k_minutes": round(100_000 / (len(samples) / wall) / 60, 1)},
        }

        # C 批量
        chunks = [pool[i:i + batch_size] for i in range(0, batch_n, batch_size)]
        got_total, c_wall, shapes = 0, 0.0, []
        t0 = time.monotonic()
        for chunk in chunks:
            secs, got, shape = await batch(client, chunk)
            c_wall += secs
            got_total += got
            shapes.append(shape)
        wall = time.monotonic() - t0
        report["C_batched"] = {
            "batchSize": batch_size, "chunks": len(chunks), "vectors": got_total,
            "wallSeconds": round(wall, 2),
            "docsPerSecond": round(got_total / wall, 2) if wall else 0.0,
            "shape": shapes[0] if shapes else "-",
            "speedupVsSequential": round((got_total / wall) / report["B_sequential"]["docsPerSecond"], 2)
            if got_total and report["B_sequential"]["docsPerSecond"] else None,
            "extrapolate": {"10k_minutes": round(10_000 / (got_total / wall) / 60, 1) if got_total else None,
                            "100k_minutes": round(100_000 / (got_total / wall) / 60, 1) if got_total else None},
        }

        # D 并发单条（不改代码就能上的那一档）
        d_n = concurrency * 8
        t0 = time.monotonic()
        sem = asyncio.Semaphore(concurrency)

        async def guarded(text: str) -> float:
            async with sem:
                secs, _ = await one(client, text)
                return secs

        await asyncio.gather(*(guarded(t) for t in pool[:d_n]))
        wall = time.monotonic() - t0
        report["D_concurrent"] = {
            "concurrency": concurrency, "n": d_n, "wallSeconds": round(wall, 2),
            "docsPerSecond": round(d_n / wall, 2),
            "speedupVsSequential": round((d_n / wall) / report["B_sequential"]["docsPerSecond"], 2),
            "extrapolate": {"10k_minutes": round(10_000 / (d_n / wall) / 60, 1)},
        }
    return report


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--seq", type=int, default=60)
    ap.add_argument("--batch", type=int, default=96)
    ap.add_argument("--batch-size", type=int, default=32)
    ap.add_argument("--concurrency", type=int, default=4)
    args = ap.parse_args()
    report = asyncio.run(run(args.seq, args.batch, args.concurrency, args.batch_size))
    print(json.dumps(report, ensure_ascii=False, indent=1))
    b, c, d = report["B_sequential"], report["C_batched"], report["D_concurrent"]
    best = max((("B 顺序单条", b["docsPerSecond"]), ("C 批量", c["docsPerSecond"]),
                ("D 并发单条", d["docsPerSecond"])), key=lambda x: x[1])
    print(f"\n=== 结论 === 现网路径(B) {b['docsPerSecond']} doc/s（P50 {b['p50ms']} ms / P95 {b['p95ms']} ms）"
          f"｜批量(C) {c['docsPerSecond']} doc/s｜并发(D) {d['docsPerSecond']} doc/s")
    print(f"最快档 = {best[0]} ⇒ 1 万条约 {round(10_000 / best[1] / 60, 1)} 分钟、"
          f"10 万条约 {round(100_000 / best[1] / 60, 1)} 分钟")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
