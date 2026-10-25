# -*- coding: utf-8 -*-
"""L6-1 诊断知识库：白名单语料 → 专用 BM25 索引 → 版本化 alias。

四条边界（`plan1/补课线/L6-诊断知识库.md` §4）：
1. **只读白名单**：只导入 manifest 里登记且位于 `whitelist_prefixes` 下的文件；⛔ 递归导入整仓，
   ⛔ 读 `logs/`、环境文件、凭据配置、订单明细。敏感内容命中 ⇒ 整篇拒绝，只报路径不输出原文。
2. **专用 BM25**：只用 ES 全文 `_search`（ik 分词），⛔ 不调 embedding/kNN/LLM 精排。
3. **字符串 chunk 主键**：`chunk_id = doc_id:version:section:NNN`，ES `_id` 同源；⛔ 用 int 业务 id。
4. **版本化发布**：物理索引 `ai_ops_runbook_v<release>`，稳定读 alias `ai_ops_runbook`；
   发布先建新索引、核 count、再一次别名原子切换；撤稿写 tombstone（保留身份/版本/hash/状态）。
"""

from __future__ import annotations

import datetime as dt
import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence
from urllib.parse import quote

import httpx

INDEX_ALIAS = "ai_ops_runbook"
MAX_CHUNK_CHARS = 1200
MAX_QUERY_CHARS = 256
MAX_PAGE_SIZE = 50
MAX_DEEP_PAGING = 500
COLLECTOR_VERSION = "ops-runbook/v1"

#: 冻结的召回下限：低于它的命中不是"证据"，返回 no-evidence（⛔ 用低分串凑引用）
MIN_SCORE = 2.0

SEARCH_UNAVAILABLE = "search-unavailable"
NO_EVIDENCE = "no-evidence"
WITHDRAWN = "withdrawn"
EXPIRED = "expired"
SOURCE_CHANGED = "source-changed"
NOT_FOUND = "not_found"

#: 敏感内容扫描（命中即整篇拒绝；只报路径，不输出原文）
_SENSITIVE = (
    re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"),                 # 手机号
    re.compile(r"(?i)(password|passwd|secret|api[_-]?key|access[_-]?key|token)\s*[:=]\s*['\"]?[^\s'\"]{6,}"),
    re.compile(r"BEGIN [A-Z ]*PRIVATE KEY"),
    re.compile(r"AKIA[0-9A-Z]{16}"),
    re.compile(r"sk-[A-Za-z0-9]{20,}"),
)


class RunbookImportError(ValueError):
    """导入前校验失败（白名单/敏感内容/重复/hash）。"""


def normalize_content(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def content_hash(text: str) -> str:
    return hashlib.sha256(normalize_content(text).encode("utf-8")).hexdigest()


def index_name(release: str) -> str:
    if not re.fullmatch(r"[0-9A-Za-z._-]{1,40}", release or ""):
        raise RunbookImportError(f"release 非法：{release!r}（只允许字母数字 . _ -，≤40）")
    return f"{INDEX_ALIAS}_v{release}"


def parse_index_revision(concrete_index: str) -> str | None:
    prefix = f"{INDEX_ALIAS}_v"
    return concrete_index[len(prefix):] if concrete_index.startswith(prefix) else None


def mapping() -> dict:
    return {
        "settings": {"number_of_shards": 1, "number_of_replicas": 0},
        "mappings": {
            "properties": {
                "doc_id": {"type": "keyword"},
                "version": {"type": "keyword"},
                "chunk_id": {"type": "keyword"},
                "content_hash": {"type": "keyword"},
                "title": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart"},
                "content": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart"},
                "section": {"type": "keyword"},
                "scene": {"type": "keyword"},
                "domains": {"type": "keyword"},
                "review_status": {"type": "keyword"},
                "record_kind": {"type": "keyword"},
                "valid_from": {"type": "date"},
                "valid_until": {"type": "date"},
                "source": {"properties": {
                    "repo": {"type": "keyword"},
                    "path": {"type": "keyword"},
                    "commit": {"type": "keyword"},
                }},
            }
        },
    }


def _slug(text: str, fallback: str) -> str:
    cleaned = re.sub(r"[^0-9A-Za-z\u4e00-\u9fff]+", "-", text).strip("-")
    return (cleaned or fallback)[:48]


def chunk_document(*, doc_id: str, version: str, title: str, content: str,
                   scene: str, domains: Sequence[str], review_status: str,
                   valid_from: str | None, valid_until: str | None,
                   source: Mapping[str, str]) -> list[dict]:
    """按 `## ` 章节确定性分块；段落不跨文档拼接，单块 ≤1200 字符。"""
    text = normalize_content(content)
    sections: list[tuple[str, str]] = []
    current_title, buffer = "正文", []
    for line in text.split("\n"):
        if line.startswith("## "):
            if buffer:
                sections.append((current_title, "\n".join(buffer).strip()))
            current_title, buffer = line[3:].strip(), []
        else:
            buffer.append(line)
    if buffer:
        sections.append((current_title, "\n".join(buffer).strip()))
    if not sections:
        sections = [("正文", text)]

    chunks: list[dict] = []
    for s_index, (section_title, body) in enumerate(sections, start=1):
        if not body:
            continue
        for p_index, piece in enumerate(_pack(body, MAX_CHUNK_CHARS - len(section_title) - 4), start=1):
            section_key = f"s{s_index:02d}-{_slug(section_title, 'sec')}"
            chunk_id = f"{doc_id}:{version}:{section_key}:{p_index:03d}"
            content_text = f"{section_title}\n\n{piece}".strip()
            chunks.append({
                "doc_id": doc_id,
                "version": version,
                "chunk_id": chunk_id,
                "content_hash": content_hash(content_text),
                "title": title,
                "content": content_text,
                "section": section_title,
                "scene": scene,
                "domains": list(domains),
                "review_status": review_status,
                "record_kind": "chunk",
                "valid_from": valid_from,
                "valid_until": valid_until,
                "source": dict(source),
            })
    return chunks


def _pack(body: str, limit: int) -> list[str]:
    """按空行分段，段内超长按句号/换行硬切；不跨段拼接。"""
    limit = max(200, limit)
    pieces: list[str] = []
    for paragraph in re.split(r"\n\s*\n", body):
        paragraph = paragraph.strip()
        if not paragraph:
            continue
        while len(paragraph) > limit:
            cut = max(paragraph.rfind("。", 0, limit), paragraph.rfind("\n", 0, limit))
            cut = cut if cut > limit // 2 else limit
            pieces.append(paragraph[:cut + 1].strip())
            paragraph = paragraph[cut + 1:].strip()
        if paragraph:
            pieces.append(paragraph)
    return pieces


def _sensitive_hit(text: str) -> bool:
    return any(pattern.search(text) for pattern in _SENSITIVE)


def load_manifest(path: str | Path) -> dict:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if not data.get("docs"):
        raise RunbookImportError("manifest 没有 docs")
    return data


def build_chunks(manifest: Mapping, root: str | Path, *,
                 commit: str) -> list[dict]:
    """读白名单文件并分块；任何校验失败整篇拒绝（返回空不是成功）。"""
    root = Path(root)
    prefixes = tuple(manifest.get("whitelist_prefixes") or ())
    if not prefixes:
        raise RunbookImportError("manifest 缺 whitelist_prefixes")
    out: list[dict] = []
    seen_ids: set[str] = set()
    for doc in manifest["docs"]:
        rel = str(doc.get("path") or "")
        if not rel or not any(rel.startswith(prefix) for prefix in prefixes):
            raise RunbookImportError(f"路径不在白名单：{rel}")
        if rel.startswith("logs/") or "/logs/" in rel or rel.endswith((".env", ".pem", ".key")):
            raise RunbookImportError(f"禁止导入路径：{rel}")
        path = (root / rel).resolve()
        if root.resolve() not in path.parents:
            raise RunbookImportError(f"路径越界：{rel}")
        if not path.is_file():
            raise RunbookImportError(f"文件不存在：{rel}")
        text = path.read_text(encoding="utf-8")
        if _sensitive_hit(text):
            raise RunbookImportError(f"敏感内容命中，整篇拒绝：{rel}")
        source = {"repo": doc.get("repo") or "mall-dev", "path": rel,
                  "commit": str(doc.get("commit") or commit)}
        chunks = chunk_document(
            doc_id=str(doc["doc_id"]), version=str(doc["version"]), title=str(doc["title"]),
            content=text, scene=str(doc.get("scene") or ""),
            domains=doc.get("domains") or [], review_status=str(doc.get("review_status") or "draft"),
            valid_from=doc.get("valid_from"), valid_until=doc.get("valid_until"), source=source)
        for chunk in chunks:
            if chunk["chunk_id"] in seen_ids:
                raise RunbookImportError(f"chunk_id 重复：{chunk['chunk_id']}")
            seen_ids.add(chunk["chunk_id"])
            out.append(chunk)
    if not out:
        raise RunbookImportError("没有产生任何 chunk")
    return out


def ndjson(chunks: Iterable[Mapping], *, target_index: str) -> str:
    lines: list[str] = []
    for chunk in chunks:
        lines.append(json.dumps({"index": {"_index": target_index, "_id": chunk["chunk_id"]}},
                                ensure_ascii=False))
        lines.append(json.dumps(dict(chunk), ensure_ascii=False))
    return "\n".join(lines) + "\n"


@dataclass(frozen=True)
class RunbookResult:
    status: int
    data: dict


class RunbookClient:
    """ES 只读检索/详情 + 导入发布（导入方法与读方法分开调用）。"""

    def __init__(self, *, es_base_url: str | None, alias: str = INDEX_ALIAS,
                 client: httpx.AsyncClient | None = None, timeout_seconds: float = 3.0) -> None:
        self.es_base_url = (es_base_url or "").rstrip("/")
        self.alias = alias
        self._client = client
        self.timeout_seconds = timeout_seconds

    @property
    def configured(self) -> bool:
        return bool(self.es_base_url)

    def _http(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=httpx.Timeout(self.timeout_seconds))
        return self._client

    async def close(self) -> None:
        if self._client is not None:
            await self._client.aclose()
            self._client = None

    async def _request(self, method: str, path: str, *, body: dict | None = None) -> httpx.Response:
        client = self._http()
        if method == "GET":
            return await client.get(self.es_base_url + path)
        if method == "PUT":
            return await client.put(self.es_base_url + path, json=body or {})
        if method == "DELETE":
            return await client.delete(self.es_base_url + path)
        return await client.post(self.es_base_url + path, json=body or {})

    async def resolve_index(self) -> str | None:
        if not self.configured:
            return None
        resp = await self._request("GET", f"/_alias/{quote(self.alias, safe='')}")
        if resp.status_code != 200:
            return None
        try:
            names = list(resp.json().keys())
        except Exception:
            return None
        return names[0] if names else None

    async def search(self, query: str, *, page: int = 1, page_size: int = 20,
                     index_revision: str | None = None) -> RunbookResult:
        q = (query or "").strip()
        if not q or len(q) > MAX_QUERY_CHARS:
            return RunbookResult(400, {"reason": "invalid-query", "message": f"q 必填且 ≤{MAX_QUERY_CHARS} 字符"})
        if page < 1 or page_size < 1 or page_size > MAX_PAGE_SIZE:
            return RunbookResult(400, {"reason": "invalid-paging", "message": f"page≥1、1≤page_size≤{MAX_PAGE_SIZE}"})
        offset = (page - 1) * page_size
        if offset + page_size > MAX_DEEP_PAGING:
            return RunbookResult(400, {"reason": "deep-paging", "message": f"from+size 不得超过 {MAX_DEEP_PAGING}"})
        if not self.configured:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 未配置"})
        try:
            index = await self.resolve_index()
        except Exception:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 不可用"})
        if not index:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "知识库索引未发布"})
        current_revision = parse_index_revision(index)
        if index_revision is not None and index_revision != current_revision:
            return RunbookResult(409, {"reason": SOURCE_CHANGED, "index_revision": current_revision,
                                       "message": "索引版本已变化，请清旧页重查"})
        body = {
            "from": offset,
            "size": page_size,
            "track_total_hits": True,
            "min_score": MIN_SCORE,
            "query": {"bool": {
                "must": [{"multi_match": {"query": q, "fields": ["title^2", "content"]}}],
                "filter": [
                    {"term": {"record_kind": "chunk"}},
                    {"term": {"review_status": "approved"}},
                    {"range": {"valid_from": {"lte": "now"}}},
                    {"bool": {"should": [
                        {"range": {"valid_until": {"gte": "now"}}},
                        {"bool": {"must_not": [{"exists": {"field": "valid_until"}}]}},
                    ], "minimum_should_match": 1}},
                ],
            }},
            "sort": [{"_score": "desc"}, {"chunk_id": "asc"}],
        }
        try:
            resp = await self._request("POST", f"/{quote(index, safe='')}/_search", body=body)
        except Exception:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 请求失败"})
        if resp.status_code != 200:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE,
                                       "message": f"ES HTTP {resp.status_code}"})
        payload = resp.json()
        hits = payload.get("hits") or {}
        rows = hits.get("hits") or []
        items = [_hit_item(hit) for hit in rows]
        total = int(((hits.get("total") or {}).get("value")) or 0)
        return RunbookResult(200, {
            "items": items,
            "page": page,
            "page_size": page_size,
            "total": total,
            "index_revision": current_revision,
            "observed_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds"),
            "reason": None if total else NO_EVIDENCE,
        })

    async def detail(self, chunk_id: str, *, version: str | None = None,
                     index_revision: str | None = None) -> RunbookResult:
        if not chunk_id or len(chunk_id) > 191:
            return RunbookResult(400, {"reason": "invalid-chunk-id"})
        if not self.configured:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 未配置"})
        try:
            index = await self.resolve_index()
        except Exception:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 不可用"})
        if not index:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "知识库索引未发布"})
        current_revision = parse_index_revision(index)
        if index_revision is not None and index_revision != current_revision:
            return RunbookResult(409, {"reason": SOURCE_CHANGED, "index_revision": current_revision})
        try:
            resp = await self._request("GET",
                                       f"/{quote(index, safe='')}/_doc/{quote(chunk_id, safe='')}")
        except Exception:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE, "message": "ES 请求失败"})
        if resp.status_code == 404:
            return RunbookResult(404, {"reason": NOT_FOUND})
        if resp.status_code != 200:
            return RunbookResult(503, {"reason": SEARCH_UNAVAILABLE,
                                       "message": f"ES HTTP {resp.status_code}"})
        doc = (resp.json() or {}).get("_source") or {}
        if doc.get("record_kind") == "tombstone":
            return RunbookResult(410, {"reason": WITHDRAWN, "chunk_id": chunk_id,
                                       "doc_id": doc.get("doc_id"), "version": doc.get("version")})
        if version is not None and str(version) != str(doc.get("version")):
            return RunbookResult(409, {"reason": SOURCE_CHANGED,
                                       "current_version": doc.get("version")})
        if _expired(doc.get("valid_until")):
            return RunbookResult(410, {"reason": EXPIRED, "chunk_id": chunk_id})
        item = _hit_item({"_source": doc, "_score": None, "_id": chunk_id})
        item.pop("score", None)
        item.pop("score_kind", None)
        item["content"] = doc.get("content")
        item["index_revision"] = current_revision
        return RunbookResult(200, item)

    # ------------------------------------------------------------------ 导入/发布

    async def ensure_index(self, release: str) -> str:
        if not self.configured:
            raise RunbookImportError("ES 未配置")
        index = index_name(release)
        resp = await self._request("GET", f"/{quote(index, safe='')}")
        if resp.status_code == 200:
            raise RunbookImportError(f"索引已存在：{index}（发布必须建新索引，⛔ 原地覆盖）")
        if resp.status_code != 404:
            raise RunbookImportError(f"检查索引失败：HTTP {resp.status_code}")
        created = await self._request("PUT", f"/{quote(index, safe='')}", body=mapping())
        if created.status_code not in (200, 201):
            raise RunbookImportError(f"建索引失败：HTTP {created.status_code} {created.text[:160]}")
        return index

    async def bulk(self, chunks: Iterable[Mapping], *, target_index: str) -> dict:
        body = ndjson(chunks, target_index=target_index)
        resp = await self._get_client().post(
            self.es_base_url + f"/{quote(target_index, safe='')}/_bulk?refresh=true",
            content=body.encode("utf-8"),
            headers={"Content-Type": "application/x-ndjson"})
        if resp.status_code != 200:
            raise RunbookImportError(f"bulk HTTP {resp.status_code}")
        payload = resp.json()
        if payload.get("errors"):
            bad = [item for item in payload.get("items") or []
                   if (item.get("index") or {}).get("status", 200) >= 300]
            raise RunbookImportError(f"bulk 部分失败：{len(bad)} 条（示例 {bad[:1]}）")
        return payload

    def _get_client(self) -> httpx.AsyncClient:
        return self._http()

    async def count(self, target_index: str) -> int:
        resp = await self._request("GET", f"/{quote(target_index, safe='')}/_count")
        if resp.status_code != 200:
            raise RunbookImportError(f"count HTTP {resp.status_code}")
        return int((resp.json() or {}).get("count") or 0)

    async def publish_alias(self, release: str) -> dict:
        index = index_name(release)
        old = await self.resolve_index()
        actions: list[dict] = []
        if old and old != index:
            actions.append({"remove": {"index": old, "alias": self.alias}})
        actions.append({"add": {"index": index, "alias": self.alias}})
        resp = await self._request("POST", "/_aliases", body={"actions": actions})
        if resp.status_code != 200:
            raise RunbookImportError(f"切 alias 失败：HTTP {resp.status_code} {resp.text[:160]}")
        return {"index": index, "previous": old, "actions": actions}

    async def withdraw(self, *, release: str, chunk_id: str, reason: str = "withdrawn") -> dict:
        """撤稿：新建索引（调用方先把其余块导入），目标块写 tombstone。"""
        index = index_name(release)
        tombstone = {"chunk_id": chunk_id, "record_kind": "tombstone", "review_status": "withdrawn",
                     "withdrawn_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds"),
                     "reason": reason}
        await self.bulk([tombstone], target_index=index)
        return tombstone


def _expired(valid_until: str | None) -> bool:
    if not valid_until:
        return False
    try:
        until = dt.datetime.fromisoformat(str(valid_until).replace("Z", "+00:00"))
    except ValueError:
        return False
    if until.tzinfo is None:
        until = until.replace(tzinfo=dt.timezone.utc)
    return until < dt.datetime.now(dt.timezone.utc)


def _hit_item(hit: Mapping) -> dict:
    source = hit.get("_source") or {}
    content = str(source.get("content") or "")
    excerpt = content[:240]
    return {
        "doc_id": source.get("doc_id"),
        "version": source.get("version"),
        "chunk_id": source.get("chunk_id") or hit.get("_id"),
        "content_hash": source.get("content_hash"),
        "title": source.get("title"),
        "excerpt": excerpt,
        "truncated": len(content) > len(excerpt),
        "source": source.get("source"),
        "review_status": source.get("review_status"),
        "validity": {"valid_from": source.get("valid_from"), "valid_until": source.get("valid_until")},
        "section": source.get("section"),
        "domain": source.get("domains"),
        "score": hit.get("_score"),
        "score_kind": "bm25",
    }
