"""`faq` 面的**单一定义**：索引名、mapping、切块、指纹、以及源（admin 的内部只读口）。

为什么要独立成一个模块：这一面的 mapping/切块原先只活在探针 `probes/p11_faq_face.py` 里，
而 A2.1 的对齐作业也要它 —— 抄第二遍就是给"两处慢慢漂开"留位置（本仓栽过同形的坑）。

🔴 **源**：`GET {admin}/internal/help/faq`（`InternalHelpController`，走 `X-Mall-Internal-Token`，D41）。
为什么不让作业直连库：Python 侧车没有 DB 驱动、也不该拿库口令；为什么不用后台的 `/help/list`：
那口在管理员登录态后面，作业是服务间调用。
"""

from __future__ import annotations

import hashlib
from typing import Any

import httpx

FAQ_INDEX = 'ai_faq_vector'

#: 与探针、与 `app/retrieval/service.py` 的 FACES['faq'] 必须一致（字段名对不上就是召不回）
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

#: ⛔ 不许写成 `{faq_id}`（一条 FAQ 会被切成多块，靠 `chunk_no` 才唯一）
def doc_id(faq_id: int, chunk_no: int) -> str:
    return f'{faq_id}-{chunk_no}'


def src_hash(title: str, chunk_text: str) -> str:
    """块级内容指纹：改标题或改这一段的正文字都会变 ⇒ 只重刷变过的块。"""
    return hashlib.sha1(f'{title}\n{chunk_text}'.encode('utf-8')).hexdigest()


def chunk_all(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """按「行内非空段落」切块（与探针 p11 同口径：`content` 按行拆、空行丢弃）。
    空正文的行**不产生块**（一块都没有 = 那条 FAQ 在向量面不存在，这是刻意的，不是漏）。"""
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
    """读 admin 的内部只读口。HTTP 非 200 / 形状不对都抛 —— 让作业那一趟明确失败，别静默当成"没有 FAQ"。"""
    r = await client.get(f'{admin_base.rstrip("/")}/internal/help/faq',
                         headers={'X-Mall-Internal-Token': internal_token}, timeout=30.0)
    if r.status_code != 200:
        raise RuntimeError(f'读 FAQ 源失败 HTTP {r.status_code}：{r.text[:160]}')
    body = r.json()
    if body.get('code') != 200 or not isinstance(body.get('data'), list):
        raise RuntimeError(f'FAQ 源形状不对：code={body.get("code")} data={"list" if isinstance(body.get("data"), list) else type(body.get("data")).__name__}')
    return body['data']
