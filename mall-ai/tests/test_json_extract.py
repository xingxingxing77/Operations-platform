"""批186 · `app/json_extract.py` 的判据。

这个模块的存在理由有两条，各配读数：
1. **一处实现** —— 同一段「找平衡大括号」的算法原来在 5 个文件里各抄了一份（每份各带缺陷）；
2. **做对** —— 认字符串字面量（`"` + `\\` 转义）：字符串里落单的 `{` / `}` 不带偏计数
   （`{\"reason\":\"按 } 收口\"}` 这种，朴素计数版会截成半个对象）。
"""

from __future__ import annotations

from app.json_extract import first_json_object, iter_candidates, iter_json_objects


def test_plain_object() -> None:
    assert list(iter_json_objects('{"a":1}')) == ['{"a":1}']


def test_ignores_prose_braces_that_are_not_objects() -> None:
    # 围栏外的散文里出现花括号 ⇒ 只产出各自配对的对象
    assert list(iter_json_objects('先说明 {不是对象} 再给 {"a":1}')) == ['{不是对象}', '{"a":1}']


def test_lone_closing_brace_inside_string_does_not_truncate() -> None:
    # 🔴 朴素计数版在这里会截成 '{"reason":"按 }' ⇒ 解析失败；认字符串后应拿到完整对象
    raw = '{"reason":"按 } 收口"}'
    assert list(iter_json_objects(raw)) == [raw]


def test_lone_opening_brace_inside_string_does_not_swallow() -> None:
    # 落单的 `{` 在朴素版里会让 depth 永远回不到 0 ⇒ 一个候选都产不出
    raw = '{"reason":"按 { 起手"}'
    assert list(iter_json_objects(raw)) == [raw]


def test_escaped_quote_and_brace_inside_string() -> None:
    raw = '{"reason":"他说\\" } \\"就收口"}'
    assert list(iter_json_objects(raw)) == [raw]


def test_nested_objects_are_one_candidate() -> None:
    raw = '{"a":{"b":1},"c":{}}'
    assert list(iter_json_objects(raw)) == [raw]


def test_unbalanced_object_yields_nothing() -> None:
    assert list(iter_json_objects('{"a":1')) == []


def test_iter_candidates_prefers_fenced_content_first() -> None:
    raw = '参考 {"x":1} 说明\n```json\n{"real":2}\n```'
    cands = list(iter_candidates(raw))
    assert cands[0] == '{"real":2}'
    assert '{"x":1}' in cands


def test_iter_candidates_dedups() -> None:
    raw = '```json\n{"a":1}\n``` 和 {"a":1}'
    cands = list(iter_candidates(raw))
    assert cands.count('{"a":1}') == 1


def test_first_json_object_returns_none_when_absent() -> None:
    assert first_json_object('没有大括号') is None
    assert first_json_object('{"a":1}') == '{"a":1}'
