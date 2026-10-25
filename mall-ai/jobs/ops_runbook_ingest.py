# -*- coding: utf-8 -*-
"""L6-1 知识库导入/发布 CLI：白名单 → dry-run → 新索引 → bulk → count → alias 原子切换。

用法：
  python -m jobs.ops_runbook_ingest --dry-run
  python -m jobs.ops_runbook_ingest --publish --release 20261024-1

安全边界：
- 只读 manifest 白名单内的文件；敏感内容命中整篇拒绝；
- 发布必须建**新**索引（同名已存在即失败，⛔ 原地覆盖）；
- bulk 部分失败不切 alias；count 不符不切 alias；
- 运行账号只查 alias；导入账号才建索引/bulk/切 alias（部署时用独立凭据）。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import subprocess
from pathlib import Path

import httpx

from app.retrieval import runbook

LOGGER = logging.getLogger("mall-ai.ops_runbook_ingest")


def _commit(root: Path) -> str:
    try:
        out = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"],
                             capture_output=True, text=True, timeout=10)
        return out.stdout.strip() or "unknown"
    except Exception:
        return "unknown"


def _summary(chunks: list[dict]) -> dict:
    by_doc: dict[str, int] = {}
    for chunk in chunks:
        by_doc[chunk["doc_id"]] = by_doc.get(chunk["doc_id"], 0) + 1
    return {
        "chunk_count": len(chunks),
        "doc_count": len(by_doc),
        "by_doc": by_doc,
        "first_chunk_ids": [chunk["chunk_id"] for chunk in chunks[:5]],
        "sensitive_scan": "passed",
    }


async def _publish(settings, root: Path, chunks: list[dict], release: str) -> dict:
    client = runbook.RunbookClient(es_base_url=settings.es_base_url,
                                   client=httpx.AsyncClient(timeout=httpx.Timeout(10.0)))
    try:
        index = await client.ensure_index(release)
        await client.bulk(chunks, target_index=index)
        count = await client.count(index)
        if count != len(chunks):
            raise runbook.RunbookImportError(f"count 不符：导入 {len(chunks)} 条，索引内 {count} 条")
        alias = await client.publish_alias(release)
        return {"index": index, "count": count, "alias": alias}
    finally:
        await client.close()


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(name)s %(levelname)s %(message)s")
    parser = argparse.ArgumentParser(prog="jobs.ops_runbook_ingest",
                                     description="L6-1 知识库导入/发布")
    parser.add_argument("--manifest", default="mall-ai/evals/ops_runbook_manifest.json")
    parser.add_argument("--repo-root", default=".")
    parser.add_argument("--commit", default=None, help="来源 commit（缺省取 git HEAD）")
    parser.add_argument("--dry-run", action="store_true", help="只校验与分块，不碰 ES")
    parser.add_argument("--publish", action="store_true", help="建新索引、导入并切 alias")
    parser.add_argument("--release", default=None, help="发布版本号（publish 必填）")
    args = parser.parse_args(argv)

    root = Path(args.repo_root).resolve()
    manifest = runbook.load_manifest(root / args.manifest)
    commit = args.commit or _commit(root)
    chunks = runbook.build_chunks(manifest, root, commit=commit)
    summary = _summary(chunks)

    if not args.publish:
        print(json.dumps({"mode": "dry-run", "commit": commit, **summary},
                         ensure_ascii=False, indent=2))
        return 0

    if not args.release:
        print(json.dumps({"mode": "publish", "error": "缺 --release"}, ensure_ascii=False))
        return 2
    from app.config import load_settings
    settings = load_settings()
    if not settings.es_base_url:
        print(json.dumps({"mode": "publish", "error": "ES 未配置（mall.ai.es.base-url）"},
                         ensure_ascii=False))
        return 2
    try:
        result = asyncio.run(_publish(settings, root, chunks, args.release))
    except runbook.RunbookImportError as exc:
        print(json.dumps({"mode": "publish", "error": str(exc)}, ensure_ascii=False))
        return 1
    print(json.dumps({"mode": "publish", "commit": commit, **summary, **result},
                     ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
