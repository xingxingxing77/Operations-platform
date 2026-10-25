# -*- coding: utf-8 -*-
"""L6-1 专用 BM25 判据：分块/白名单/敏感扫描、检索不过向量、详情状态与版本。"""

from __future__ import annotations

import json
from pathlib import Path

import httpx
import pytest

from app import ops_scenarios
from app.retrieval import runbook

ROOT = Path(__file__).resolve().parents[2]


def _client(handler):
    return httpx.AsyncClient(transport=httpx.MockTransport(handler))


def test_chunking_is_deterministic_and_bounded():
    spec = {
        "doc_id": "RB-T-1", "version": "v1", "title": "测试资料",
        "content": "## 一\n\n第一段。\n\n第二段。\n\n## 二\n\n第三段。",
        "scene": "payment_not_posted", "domains": ["A"], "review_status": "approved",
        "valid_from": "2026-10-24T00:00:00Z", "valid_until": None,
        "source": {"repo": "mall-dev", "path": "x.md", "commit": "abc"},
    }
    a = runbook.chunk_document(**spec)
    b = runbook.chunk_document(**spec)
    assert a == b
    assert [c["chunk_id"] for c in a] == [c["chunk_id"] for c in b]
    assert all(c["chunk_id"].startswith("RB-T-1:v1:s") for c in a)
    assert all(len(c["content"]) <= runbook.MAX_CHUNK_CHARS for c in a)
    assert all(c["record_kind"] == "chunk" for c in a)
    assert len({c["content_hash"] for c in a}) == len(a)


def test_manifest_corpus_builds_and_matches_registry_scenes():
    manifest = runbook.load_manifest(ROOT / "mall-ai/evals/ops_runbook_manifest.json")
    chunks = runbook.build_chunks(manifest, ROOT, commit="test-commit")
    assert len(chunks) >= 6
    for chunk in chunks:
        assert chunk["source"]["commit"] == "test-commit"
        assert chunk["review_status"] == "approved"
        assert chunk["scene"] in ops_scenarios.SCENARIO_BY_ID


def test_whitelist_and_sensitive_content_reject_whole_document(tmp_path):
    (tmp_path / "ok.md").write_text("## 一\n\n正常内容。", encoding="utf-8")
    manifest = {"whitelist_prefixes": ["document/ops/runbook/"],
                "docs": [{"doc_id": "D1", "version": "v1", "title": "t", "path": "ok.md",
                          "review_status": "approved"}]}
    with pytest.raises(runbook.RunbookImportError, match="白名单"):
        runbook.build_chunks(manifest, tmp_path, commit="c")

    rel = "document/ops/runbook/s.md"
    path = tmp_path / rel
    path.parent.mkdir(parents=True)
    path.write_text("## 一\n\n手机号 13812345678", encoding="utf-8")
    manifest["docs"][0]["path"] = rel
    with pytest.raises(runbook.RunbookImportError, match="敏感"):
        runbook.build_chunks(manifest, tmp_path, commit="c")


def test_release_name_and_index_round_trip():
    index = runbook.index_name("20261024-1")
    assert index == "ai_ops_runbook_v20261024-1"
    assert runbook.parse_index_revision(index) == "20261024-1"
    with pytest.raises(runbook.RunbookImportError):
        runbook.index_name("bad/name")


@pytest.mark.asyncio
async def test_search_uses_bm25_only_and_returns_bm25_score():
    seen = {}

    def handler(request: httpx.Request):
        if request.url.path.startswith("/_alias/"):
            return httpx.Response(200, json={"ai_ops_runbook_v7": {"aliases": {}}})
        seen["body"] = json.loads(request.content.decode())
        return httpx.Response(200, json={"hits": {
            "total": {"value": 1, "relation": "eq"},
            "hits": [{"_id": "RB-1:v1:s01-1:001", "_score": 2.31, "_source": {
                "doc_id": "RB-1", "version": "v1", "chunk_id": "RB-1:v1:s01-1:001",
                "content_hash": "h", "title": "标题", "content": "正文内容",
                "source": {"repo": "mall-dev", "path": "p.md", "commit": "c"},
                "review_status": "approved", "valid_from": "2026-10-24T00:00:00Z",
                "valid_until": None, "record_kind": "chunk"}}]}})

    async with _client(handler) as client:
        result = await runbook.RunbookClient(es_base_url="http://es:9200", client=client).search("支付回调")
    assert result.status == 200
    body = seen["body"]
    assert body["query"]["bool"]["must"][0]["multi_match"]
    assert "knn" not in json.dumps(body) and "embedding" not in json.dumps(body)
    assert body["size"] == 20
    assert result.data["index_revision"] == "7"
    assert result.data["items"][0]["score_kind"] == "bm25"
    assert result.data["items"][0]["source"]["path"] == "p.md"


@pytest.mark.asyncio
async def test_search_no_hits_is_no_evidence_not_failure():
    def handler(request):
        if request.url.path.startswith("/_alias/"):
            return httpx.Response(200, json={"ai_ops_runbook_v7": {}})
        return httpx.Response(200, json={"hits": {"total": {"value": 0}, "hits": []}})

    async with _client(handler) as client:
        result = await runbook.RunbookClient(es_base_url="http://es", client=client).search("没有命中")
    assert result.status == 200
    assert result.data["items"] == [] and result.data["reason"] == "no-evidence"


@pytest.mark.asyncio
async def test_search_validates_query_and_paging():
    async with _client(lambda request: httpx.Response(500)) as client:
        rc = runbook.RunbookClient(es_base_url="http://es", client=client)
        assert (await rc.search("")).status == 400
        assert (await rc.search("x" * 257)).status == 400
        assert (await rc.search("x", page_size=51)).status == 400
        assert (await rc.search("x", page=51, page_size=50)).status == 400


@pytest.mark.asyncio
async def test_revision_mismatch_is_source_changed():
    def handler(request):
        return httpx.Response(200, json={"ai_ops_runbook_v9": {}}) if request.url.path.startswith("/_alias/") else httpx.Response(500)

    async with _client(handler) as client:
        result = await runbook.RunbookClient(es_base_url="http://es", client=client).search(
            "x", index_revision="8")
    assert result.status == 409 and result.data["reason"] == "source-changed"


@pytest.mark.asyncio
async def test_detail_states():
    def handler(request):
        if request.url.path.startswith("/_alias/"):
            return httpx.Response(200, json={"ai_ops_runbook_v3": {}})
        cid = request.url.path.rsplit("/", 1)[-1]
        if cid == "gone":
            return httpx.Response(200, json={"_source": {"record_kind": "tombstone",
                                                         "doc_id": "D", "version": "v1"}})
        if cid == "old":
            return httpx.Response(200, json={"_source": {"record_kind": "chunk", "version": "v2",
                                                         "valid_until": None, "content": "x"}})
        if cid == "expired":
            return httpx.Response(200, json={"_source": {"record_kind": "chunk", "version": "v1",
                                                         "valid_until": "2020-01-01T00:00:00Z",
                                                         "content": "x"}})
        return httpx.Response(404, json={})

    async with _client(handler) as client:
        rc = runbook.RunbookClient(es_base_url="http://es", client=client)
        assert (await rc.detail("gone")).data["reason"] == "withdrawn"
        assert (await rc.detail("old", version="v1")).data["reason"] == "source-changed"
        assert (await rc.detail("expired")).data["reason"] == "expired"
        assert (await rc.detail("nope")).status == 404


@pytest.mark.asyncio
async def test_unconfigured_es_is_search_unavailable():
    async with _client(lambda request: httpx.Response(500)) as client:
        result = await runbook.RunbookClient(es_base_url=None, client=client).search("x")
    assert result.status == 503 and result.data["reason"] == "search-unavailable"
