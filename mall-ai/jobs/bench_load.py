"""基准语料灌载器：把 corpus_gen 生成的合成商品向量化后，写入一个专用的基准 ES 索引。

为什么不直接改 jobs/embedding_job.py：
  1. 那件作业的对齐逻辑会删除 pms 库里已不存在的向量文档（见 embedding_job.py），
     基准语料灌进它管理的 ai_product_vector 索引会被立即清掉；
  2. 那件是生产链路（数据源为商品表、写入线上向量索引），本件是评测工装，两者不能混用；
  3. 生产链路的写入是逐条 PUT ?refresh=true（嵌入段已改批量，见 Embedder.embed_many），
     本件用批量 /api/embed（bs=64）加 _bulk，目的就是用同一批语料对比两种写法的实际耗时。

三条硬护栏：
  - 索引名拒绝生产四枚索引（ai_product_vector / ai_faq_vector / ai_comment_vector / pms），
    命中直接抛错；
  - mapping 直接复用 app/retrieval/es_hybrid.MAPPING，保证基准索引与生产索引结构一致，
      量出的差别只来自数据量与批量参数；
  - 商品文档的 publish_status/delete_status 按语料原值写入（不像 embedding_job 硬编码 1/0），
    这样 es_hybrid.knn() 不带 filter 时才能召回到下架/已删文档，暴露该缺口。

零模型调用费用（用本机 ollama 的 bge-m3）、零 DDL、不访问 MySQL。
默认只增量灌入不删除；只有显式传 --recreate 才重建整个索引。

用法：
    python jobs/bench_load.py --products 10000 --seed 20261009 --index ai_bench_product_vector \\
        --es http://localhost:9200 --ollama http://127.0.0.1:11434
"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from app.retrieval.es_hybrid import INDEX as PROD_PRODUCT_INDEX  # noqa: E402
from app.retrieval.es_hybrid import MAPPING  # noqa: E402
from app.retrieval.faq_face import FAQ_INDEX  # noqa: E402
from app.retrieval.comment_face import COMMENT_INDEX  # noqa: E402
from jobs import corpus_gen as cg  # noqa: E402
from jobs.embedding_job import src_hash  # noqa: E402  # 复用生产作业的指纹算法，保持单一来源

#: 生产四枚索引，本作业一律不写。pms 是前台搜索的读模型索引，另外三枚是在线 RAG 用的向量索引。
PROTECTED_INDICES = frozenset({PROD_PRODUCT_INDEX, FAQ_INDEX, COMMENT_INDEX, "pms"})
BENCH_INDEX_DEFAULT = "ai_bench_product_vector"
BGE_M3_DIMS = 1024


class LoadError(RuntimeError):
    pass


def guard_index(name: str) -> str:
    if name in PROTECTED_INDICES:
        raise LoadError(f"拒写生产索引 {name!r}（本件只写基准索引；生产四枚 = {sorted(PROTECTED_INDICES)}）")
    return name


def vector_doc(doc: cg.Doc) -> dict:
    """构造一条 ES 文档，字段集合与 es_hybrid.MAPPING 完全一致，不多写字段：
    多余的键会被 ES 动态映射成新字段，导致基准索引与生产索引结构不一致，测出的差别就不再只来自数据量。

    两处与生产作业刻意不同，正是本基准要对比的点：
      - publish_status/delete_status 使用语料原值（生产作业固定写 1/0），
        这样 es_hybrid.knn() 不带 filter 时才可能召回到下架或已删除的文档；
      - vec 向量字段由调用方补充，本函数只负责文档形状。
    """
    return {
        "product_id": doc.id,
        "name": doc.name,
        "sub_title": doc.sub_title,
        "keywords": doc.keywords,
        "category_name": doc.category_name,
        "price": doc.price,
        "pic": doc.pic,
        "publish_status": doc.publish_status,
        "delete_status": doc.delete_status,
        "src_hash": src_hash(doc.name, doc.sub_title, doc.keywords, doc.category_name),
    }


def bulk_lines(index: str, docs: list[dict]) -> str:
    """生成 NDJSON：一行动作、一行文档，结尾必须带换行。_id 取 product_id，重跑时覆盖而非重复。"""
    lines: list[str] = []
    for d in docs:
        lines.append(json.dumps({"index": {"_index": index, "_id": str(d["product_id"])}},
                                ensure_ascii=False))
        lines.append(json.dumps(d, ensure_ascii=False))
    return "\n".join(lines) + "\n"


async def _expect_ok(code: int, body, what: str) -> dict:
    if code >= 400:
        raise LoadError(f"{what} 失败 HTTP {code}：{str(body)[:200]}")
    return body if isinstance(body, dict) else {"raw": body}


async def _call(client: httpx.AsyncClient, method: str, url: str, *, json_body=None,
                content: bytes | None = None, headers: dict | None = None,
                timeout: float = 60.0) -> tuple[int, dict]:
    resp = await client.request(method, url, json=json_body, content=content, headers=headers, timeout=timeout)
    if resp.headers.get("content-type", "").startswith("application/x-ndjson") or not resp.content:
        return resp.status_code, {}
    try:
        return resp.status_code, resp.json()
    except Exception:  # noqa: BLE001 - ES/ollama 的错误体偶尔不是 JSON
        return resp.status_code, {"raw": resp.text[:300]}


async def ensure_index(client: httpx.AsyncClient, es: str, index: str, *, recreate: bool) -> dict:
    """创建索引（复用生产的 MAPPING）；索引已存在且未指定 --recreate 时保持原样，可幂等重跑。"""
    code, body = await _call(client, "GET", f"{es}/{index}")
    exists = code == 200
    if exists and recreate:
        code, body = await _call(client, "DELETE", f"{es}/{index}")
        await _expect_ok(code if code != 404 else code, body, f"删旧索引 {index}")
        exists = False
    if exists:
        return {"created": False, "note": "已存在 ⇒ 原样 upsert（没给 --recreate）"}
    code, body = await _call(client, "PUT", f"{es}/{index}", json_body=MAPPING)
    await _expect_ok(code, body, f"建索引 {index}")
    return {"created": True, "mapping": "复用 app/retrieval/es_hybrid.MAPPING"}


async def embed_batch(client: httpx.AsyncClient, ollama: str, model: str, texts: list[str]) -> list[list[float]]:
    """批量嵌入（POST /api/embed，input 传数组）。

    两个必须报错的检查：返回向量的条数与维度都要和输入对上。条数不一致意味着语料与向量错位，
    而且错位是静默的——每条文档仍然能拿到一个 1024 维向量，只是不属于它自己。
    """
    code, body = await _call(client, "POST", f"{ollama}/api/embed",
                             json_body={"model": model, "input": texts}, timeout=600.0)
    if code == 404:
        raise LoadError("这版 ollama 没有 /api/embed（批252 探针实测它是有的 ⇒ 先核对 ollama 版本）")
    await _expect_ok(code, body, "/api/embed")
    vectors = body.get("embeddings") or []
    if len(vectors) != len(texts):
        raise LoadError(f"批量嵌入回来 {len(vectors)} 条 ≠ 送出 {len(texts)} 条 ⇒ 向量会与文档错位，停")
    for i, vec in enumerate(vectors):
        if len(vec) != BGE_M3_DIMS:
            raise LoadError(f"第 {i} 条向量维度 {len(vec)} ≠ {BGE_M3_DIMS} ⇒ 索引 dims 与模型不匹配，停")
    return vectors


async def flush_bulk(client: httpx.AsyncClient, es: str, index: str, docs: list[dict]) -> int:
    """执行一次 _bulk 写入，返回写入条数；响应 errors=true 时取前几条失败原因抛错，不静默吞掉。"""
    payload = bulk_lines(index, docs).encode("utf-8")
    code, body = await _call(client, "POST", f"{es}/_bulk", content=payload,
                             headers={"Content-Type": "application/x-ndjson"}, timeout=180.0)
    await _expect_ok(code, body, "_bulk")
    if body.get("errors"):
        bad = [item.get("index", item) for item in (body.get("items") or [])
               if item.get("index", {}).get("error")][:3]
        raise LoadError(f"_bulk 有失败条目：{json.dumps(bad, ensure_ascii=False)[:400]}")
    return len(body.get("items") or [])


async def count_docs(client: httpx.AsyncClient, es: str, index: str) -> int:
    code, body = await _call(client, "GET", f"{es}/{index}/_count")
    await _expect_ok(code, body, f"_count {index}")
    return int(body.get("count", -1))


async def run(products: int, seed: int, index: str, es: str, ollama: str, model: str, *,
              embed_batch_size: int, bulk_chunk: int, recreate: bool,
              client: httpx.AsyncClient | None = None) -> dict:
    index = guard_index(index)
    docs = cg.gen_products(products, seed=seed)
    texts = [f"{d.name} {d.sub_title} {d.keywords}".strip() for d in docs]
    own_client = client is None
    client = client or httpx.AsyncClient(timeout=httpx.Timeout(600.0, connect=5.0), trust_env=False)
    t_all = time.monotonic()
    embed_secs = write_secs = 0.0
    written = 0
    try:
        created = await ensure_index(client, es, index, recreate=recreate)
        pending: list[dict] = []
        for start in range(0, len(docs), embed_batch_size):
            chunk = docs[start:start + embed_batch_size]
            t0 = time.monotonic()
            vectors = await embed_batch(client, ollama, model, texts[start:start + embed_batch_size])
            embed_secs += time.monotonic() - t0
            for doc, vec in zip(chunk, vectors):
                payload = vector_doc(doc)
                payload["vec"] = vec
                pending.append(payload)
            while len(pending) >= bulk_chunk:
                batch, pending = pending[:bulk_chunk], pending[bulk_chunk:]
                t0 = time.monotonic()
                written += await flush_bulk(client, es, index, batch)
                write_secs += time.monotonic() - t0
        if pending:
            t0 = time.monotonic()
            written += await flush_bulk(client, es, index, pending)
            write_secs += time.monotonic() - t0
        t0 = time.monotonic()
        await _call(client, "POST", f"{es}/{index}/_refresh")
        refresh_secs = time.monotonic() - t0
        counted = await count_docs(client, es, index)
        # 条数校验分两种：本次新建/重建的索引要求写入数与语料数逐条相等（少一条就是漏灌）；
        # 灌入既有索引（没给 --recreate）时只要求不少于语料数，因为里面本来就有旧文档。
        # 不能对新建的索引也放宽成「不少于」，否则漏灌会被读成通过。
        expected_exact = bool(created.get("created"))
        report = {
            "index": index, "indexCreated": created, "model": model,
            "products": len(docs), "written": written, "countAfter": counted,
            "countExpectation": "exact" if expected_exact else "at-least",
            "countMatches": (counted == len(docs)) if expected_exact else (counted >= len(docs)),
            "offShelfInIndex": sum(1 for d in docs if d.publish_status == 0),
            "deletedInIndex": sum(1 for d in docs if d.delete_status == 1),
            "embedSeconds": round(embed_secs, 2), "writeSeconds": round(write_secs, 2),
            "refreshSeconds": round(refresh_secs, 2), "wallSeconds": round(time.monotonic() - t_all, 2),
            "embedBatchSize": embed_batch_size, "bulkChunk": bulk_chunk,
            "docsPerSecondEmbed": round(len(docs) / embed_secs, 2) if embed_secs else None,
            "docsPerSecondWrite": round(written / write_secs, 2) if write_secs else None,
        }
        return report
    finally:
        if own_client:
            await client.aclose()


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="基准语料灌载器（专用索引，⛔ 拒写生产四枚）")
    ap.add_argument("--products", type=int, default=10000)
    ap.add_argument("--seed", type=int, default=20261009)
    ap.add_argument("--index", default=BENCH_INDEX_DEFAULT)
    ap.add_argument("--es", default="http://localhost:9200")
    ap.add_argument("--ollama", default="http://127.0.0.1:11434")
    ap.add_argument("--model", default="bge-m3:latest")
    ap.add_argument("--embed-batch", type=int, default=64)
    ap.add_argument("--bulk-chunk", type=int, default=500)
    ap.add_argument("--recreate", action="store_true", help="整枚重建后再灌（默认不重建）")
    ap.add_argument("--out", default="", help="把读数另存一份 JSON")
    args = ap.parse_args(argv)
    report = asyncio.run(run(args.products, args.seed, args.index, args.es, args.ollama, args.model,
                             embed_batch_size=args.embed_batch, bulk_chunk=args.bulk_chunk,
                             recreate=args.recreate))
    text = json.dumps(report, ensure_ascii=False, indent=1)
    print(text)
    if args.out:
        Path(args.out).write_text(text, encoding="utf-8")
    if not report["countMatches"]:
        print(f"🔴 对账不过：索引里 {report['countAfter']} 条 < 语料 {report['products']} 条", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
