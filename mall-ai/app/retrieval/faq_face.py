"""`faq` 检索面的单一定义：索引名、mapping、切块、指纹，以及数据来源（admin 的内部只读接口）。

独立成模块的原因：这一面的 mapping 与切块逻辑原先只写在探针 `probes/p11_faq_face.py` 里，
数据对齐作业也要复用同一份定义——抄第二遍就等于给"两处慢慢漂开"留位置。

数据源是 `GET {admin}/internal/help/faq`（`InternalHelpController`，需带 `X-Mall-Internal-Token` 内部令牌）。
不让作业直连数据库：Python 侧车没有 DB 驱动，也不应该持有库口令；
不用后台管理页的 `/help/list`：那个接口在管理员登录态后面，服务间调用没有登录态。
"""

from __future__ import annotations

import hashlib
from typing import Any

import httpx

FAQ_INDEX = 'ai_faq_vector'

#: 必须与探针以及 `app/retrieval/service.py` 的 FACES['faq'] 保持一致：字段名对不上就召不回内容
FAQ_MAPPING: dict[str, Any] = {'mappings': {'properties': {
    'faq_id': {'type': 'long'},
    'chunk_no': {'type': 'integer'},
    'category': {'type': 'keyword'},
    'title': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'chunk_text': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'src_hash': {'type': 'keyword'},
    'vec': {'type': 'dense_vector', 'dims': 1024, 'similarity': 'cosine',
            'index': True, 'index_options': {'type': 'int8_hnsw', 'm': 16, 'ef_construction': 100}},
}}}

#: 文档 id 不能只用 `{faq_id}`：一条 FAQ 会被切成多块，要加上 `chunk_no` 才唯一
def doc_id(faq_id: int, chunk_no: int) -> str:
    return f'{faq_id}-{chunk_no}'


def src_hash(title: str, chunk_text: str) -> str:
    """块级内容指纹：由标题和该块正文计算，任一处改动都会变，刷新时只重做内容有变化的块。"""
    return hashlib.sha1(f'{title}\n{chunk_text}'.encode('utf-8')).hexdigest()


def chunk_all(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """按行内非空段落切块：`content` 按行拆分、丢弃空行（与探针 p11 的处理一致）。
    正文为空的行不产生任何块——一条没有块的 FAQ 在向量面不存在，这是刻意行为，不是遗漏。"""
    out: list[dict[str, Any]] = []
    for r in rows:
        content = str(r.get('content') or '')
        title = str(r.get('title') or '')
        faq_id = int(r['id'])
        for i, para in enumerate(p.strip() for p in content.splitlines() if p.strip()):
            out.append({'faq_id': faq_id, 'chunk_no': i, 'category': str(r.get('category') or ''),
                        'title': title, 'chunk_text': para, 'doc_id': doc_id(faq_id, i),
                        'embed_text': f'{title}｜{para}'})
    return out


async def fetch_faq_rows(client: httpx.AsyncClient, admin_base: str, internal_token: str) -> list[dict[str, Any]]:
    """读取 admin 的内部只读接口。HTTP 非 200 或响应形状不对都抛异常：
    让调用这次读取的作业明确失败，而不是静默当成"没有 FAQ"。"""
    r = await client.get(f'{admin_base.rstrip("/")}/internal/help/faq',
                         headers={'X-Mall-Internal-Token': internal_token}, timeout=30.0)
    if r.status_code != 200:
        raise RuntimeError(f'读 FAQ 源失败 HTTP {r.status_code}：{r.text[:160]}')
    body = r.json()
    if body.get('code') != 200 or not isinstance(body.get('data'), list):
        raise RuntimeError(f'FAQ 源形状不对：code={body.get("code")} data={"list" if isinstance(body.get("data"), list) else type(body.get("data")).__name__}')
    return body['data']
