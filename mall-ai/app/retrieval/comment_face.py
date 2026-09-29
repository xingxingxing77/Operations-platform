"""`comment` 面的**单一定义**：索引名、mapping、切块、指纹、以及源（portal 的内部只读口）。

🔴 与 faq 面同形（源是服务间 HTTP 口，不是 ES 读模型）：`pms_comment` 没有镜像进 ES，
而 Python 侧车既没有 DB 驱动、也不该拿库口令 ⇒ 走 `GET /mall-portal/internal/comment/for-index`
（`X-Mall-Internal-Token`，D41）。

切块口径：**一条评价一块**（评价正文是短文本，拆段反而把一句话切碎）；
文档 id 仍按 `{评价 id}-{块号}` 编（与 faq 面同一套，作业的差集逻辑因此可以共用）。
"""

from __future__ import annotations

import hashlib
from typing import Any

import httpx

COMMENT_INDEX = 'ai_comment_vector'

COMMENT_MAPPING: dict[str, Any] = {'mappings': {'properties': {
    'comment_id': {'type': 'long'},
    'chunk_no': {'type': 'integer'},
    'product_id': {'type': 'long'},
    'product_name': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'content': {'type': 'text', 'analyzer': 'ik_max_word', 'search_analyzer': 'ik_smart'},
    'star': {'type': 'integer'},
    'src_hash': {'type': 'keyword'},
    'vec': {'type': 'dense_vector', 'dims': 1024, 'similarity': 'cosine',
            'index': True, 'index_options': {'type': 'int8_hnsw', 'm': 16, 'ef_construction': 100}},
}}}


def doc_id(comment_id: int, chunk_no: int = 0) -> str:
    return f'{comment_id}-{chunk_no}'


def src_hash(product_name: str, content: str) -> str:
    """内容指纹：改正文或改商品名都会变 ⇒ 只有变过的那些评价重刷。"""
    return hashlib.sha1(f'{product_name}\n{content}'.encode('utf-8')).hexdigest()


def chunk_all(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """一条评价一块；**正文为空的行不产生块**（那条评价在向量面不存在，是刻意的）。"""
    out: list[dict[str, Any]] = []
    for r in rows:
        content = str(r.get('content') or '').strip()
        if not content:
            continue
        comment_id = int(r['id'])
        product_name = str(r.get('productName') or r.get('product_name') or '')
        out.append({'comment_id': comment_id, 'chunk_no': 0, 'product_id': r.get('productId'),
                    'product_name': product_name, 'content': content,
                    'star': r.get('star'), 'doc_id': doc_id(comment_id),
                    'embed_text': f'{product_name}｜{content}'.strip('｜'),
                    'src_hash': src_hash(product_name, content)})
    return out


async def fetch_comment_rows(client: httpx.AsyncClient, portal_base: str,
                             internal_token: str) -> list[dict[str, Any]]:
    """读 portal 的内部只读口。非 200 / 形状不对都抛 —— 让那一趟明确失败，别静默当成"没有评价"。"""
    r = await client.get(f'{portal_base.rstrip("/")}/internal/comment/for-index',
                         headers={'X-Mall-Internal-Token': internal_token}, timeout=30.0)
    if r.status_code != 200:
        raise RuntimeError(f'读评价源失败 HTTP {r.status_code}：{r.text[:160]}')
    body = r.json()
    data = body.get('data')
    if body.get('code') != 200 or not isinstance(data, list):
        raise RuntimeError(f'评价源形状不对：code={body.get("code")} data={type(data).__name__}')
    return data
