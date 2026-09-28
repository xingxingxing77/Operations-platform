"""判据⑦的机器可读形态：请求内不许现建现关 httpx 客户端。

判据原文是「`grep` 自证：全仓无请求内 `async with httpx.AsyncClient()` 现建现关」。
写成测试而不是只在日志里跑一次 grep，是为了让下一棒改代码时**当场红**。

🔴 配阳性对照：同一把扫描器必须在 `tests/` 下**能扫到**这个形状（`conftest.open_stream` 就是现成例子），
否则"app/ 下 0 命中"可能只是扫描器写的谓词永远不匹配。
"""

from __future__ import annotations

from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PATTERN = "async with httpx.AsyncClient("


def _scan(under: Path) -> list[str]:
    return [str(p.relative_to(ROOT)) for p in under.rglob("*.py") if PATTERN in p.read_text(encoding="utf-8")]


def test_positive_control_scanner_can_see_the_pattern():
    hits = _scan(ROOT / "tests")
    assert hits, "阳性对照失败：扫描器在 tests/ 下都扫不到，说明谓词写死了"


def test_app_never_builds_an_adhoc_http_client():
    assert _scan(ROOT / "app") == []
