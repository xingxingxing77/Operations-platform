"""批346 · E 段复核（mall-ai）：embedding tick 的「待删」集合必须 hoist 出循环。

改前 dry-run 里 `sum(1 for d in have if d not in {c['doc_id'] for c in chunks})` 把集合字面量
内联在生成器里 ⇒ 集合被逐 `d` 重建 = `have × chunks` 的 O(n²)。本格按本仓源扫描判据的惯例
（`test_no_adhoc_http_client.py` 同款）钉住 hoist 形状：改回内联当场红。
"""
from pathlib import Path


def _job_source() -> str:
    path = Path(__file__).resolve().parents[1] / "jobs" / "embedding_job.py"
    text = path.read_text(encoding="utf-8")
    assert len(text) > 1000, "embedding_job.py 没读到（路径漂了）"
    return text


def test_deleted_count_hoists_the_chunk_id_set():
    src = _job_source()
    assert src.count("not in {c['doc_id'] for c in chunks}") == 0, "O(n²) 的内联集合形状又回来了"
    assert src.count("not in faq_chunk_ids") == 1
    assert src.count("not in comment_chunk_ids") == 1
