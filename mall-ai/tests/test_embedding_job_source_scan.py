"""embedding tick 中"待删"集合须提取到循环外部，避免 O(n²) 重建。

扫描 `jobs/embedding_job.py` 源文本，验证集合推导已 hoist 为命名变量（`faq_chunk_ids`/`comment_chunk_ids`），
而非仍内联在生成器表达式中。"""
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
