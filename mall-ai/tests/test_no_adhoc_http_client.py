"""把一条规则固化成测试：请求处理过程中不许临时创建并关闭 httpx 客户端。

规则内容：`app/` 下所有源码都不出现请求内 `async with httpx.AsyncClient()` 现建现关的写法。
写成测试而不是一次性 grep，是为了以后改代码时当场暴露违规。

配套自检：同一个扫描器必须在 `tests/` 下能扫到这种写法（`test_rate_limit.py` 的 `_post_insight`
就是例子），否则"app/ 下 0 命中"可能只是扫描条件永远不匹配造成的假通过。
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
