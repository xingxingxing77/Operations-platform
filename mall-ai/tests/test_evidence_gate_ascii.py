"""词面证据闸 `has_evidence` 的测试：ASCII / 中英混排词兜底分支。

三条主轴：
  ① 对照：纯中文分支的行为逐条不变 —— 新分支只在旧分支判不了的地方生效。
     测试方式是「纯中文对子集合上 `has_evidence == legacy_has_evidence` 逐条相等」，不是抽查；
  ② 摘除验证：每处新规则都有"去掉就不成立"的测试 —— 退回纯 bigram（两个恢复用例失败）/
     去掉混排正则（`price` 组用例失败）/ `token` 长度下限降到 1（单字母用例失败）。
     下限那条固定在 `test_single_letter_is_not_evidence`；
  ③ 代价写进期望：跨类目只靠品牌词相撞放过去的那类命中，明确断言为 `is True`，
     不允许只在文档里承认代价。（实测代价：干扰组放过率 0.0681 → 0.0717，
     `noanswer` 组 0.0036 不变。）
"""

from __future__ import annotations

import pytest

from app.tools.faq_tools import (
    _MIN_WORD_TOKEN_LEN,
    cjk_bigrams,
    has_evidence,
    word_tokens,
)
from jobs.evidence_gate_probe import ARTIFACT_KEY, TEXT_FIELDS, legacy_has_evidence

# 逐字取自评测产物（`crosslingual-7` 的一条 gain=3 文档的正文面 = name + sub_title + keywords）
RECOVERED_DOC_TEXT = ("优衣库 速干T恤 圆领 旅行 速干 圆领 官方直营 全国联保 "
                      "短袖,体恤,T恤衫,UNIQLO,速干,圆领,T恤")
# `price` 组同形状：查询里唯一有信息量的词就是混排词 `T恤` 本身（没有品牌词可借助）
MIXED_DOC_TEXT = "优衣库 纯棉T恤 重磅 通勤 学生 官方直营 全国联保 短袖,体恤,T恤衫,UNIQLO,纯棉,重磅,T恤"

# 纯中文对子 = 旧规则已经判得动的那一批，新规则不许改变它们的归属
CJK_ONLY_PAIRS = [
    ("退换货", "七天无理由退换货说明", True),
    ("耳机", "蓝牙耳机 主动降噪", True),
    ("耳机", "手机壳专用保护套", False),
    ("下单后多久发货", "下单后多久发货：付款后 48 小时内发出", True),
    ("你们有以旧换新的政策吗", "优惠券怎么用，能不能叠加：下单时自动抵扣", False),
    ("有没有卖火箭的", "耐克运动鞋 男款 官方直营 跑鞋", False),
    ("运费多少钱", "本商品满 99 元包邮，不满收取 12 元快递费", False),
    ("发票怎么开", "下单后备注发票抬头即可开具电子发票", True),
]


@pytest.mark.parametrize("query,text,expect", CJK_ONLY_PAIRS)
def test_cjk_tier_assignments_are_unchanged(query: str, text: str, expect: bool) -> None:
    """对照：中文规则逐条前后同值；期望为 True 的那些还必须确实由中文规则判出（不是新规则碰巧命中）。"""
    assert has_evidence(query, text) is expect
    assert legacy_has_evidence(query, text) is expect
    if expect:
        assert cjk_bigrams(query) & cjk_bigrams(text)


def test_ascii_brand_query_is_no_longer_killed() -> None:
    """改动前的情况钉在这里：旧规则对 `crosslingual-7/84/86` 三条恒判无据（3/999，gain=3 全被杀）。

    查询侧 `恤` 前面站着 ASCII `T` ⇒ 汉字段只剩单字 ⇒ bigram 集合为空 ⇒ 旧规则连判断都没发生。
    摘除验证：把 `has_evidence` 退回纯 bigram，这一条就会失败。
    """
    assert legacy_has_evidence("UNIQLO T恤", RECOVERED_DOC_TEXT) is False
    assert has_evidence("UNIQLO T恤", RECOVERED_DOC_TEXT) is True


def test_mixed_word_query_is_no_longer_killed() -> None:
    """`price` 那四条同形状（「599元以内的T恤」），靠混排整词 `t恤` 两侧同形接住。

    摘除验证：去掉 `_MIXED_RUN` 后，查询侧只剩 `599`、正文侧只剩 `uniqlo`，这一条就会失败。
    解法不是把 token 长度下限降到 1（那等于拿单个字母当证据，见下一条）。
    """
    assert "t恤" in word_tokens("599元以内的T恤")
    assert legacy_has_evidence("599元以内的T恤", MIXED_DOC_TEXT) is False
    assert has_evidence("599元以内的T恤", MIXED_DOC_TEXT) is True


def test_absent_ascii_token_is_still_no_evidence() -> None:
    """新规则不是"见到英文就放行"：词确实没出现在文本里，仍判无据。

    这条测试对应 `evals/golden_set.json` 里 `evidence-ascii-query-cannot-be-judged` 的语义变更：
    改动前恒为 False（旧规则对英文无能为力），改动后 False 的理由是"词面确实没有"（真的无据）。
    """
    assert has_evidence("abc", "蓝牙耳机") is False
    assert has_evidence("iPhone15", "优衣库 纯棉T恤 重磅") is False


def test_single_letter_is_not_evidence() -> None:
    """长度下限 2 真实生效：单个字母/单个数字撑起的重叠不算证据（与中文要求两个汉字同尺度）。

    摘除验证：把 `_MIN_WORD_TOKEN_LEN` 改成 1，`L` 与 `L` 相撞，这一条就会失败。
    """
    assert _MIN_WORD_TOKEN_LEN == 2
    assert word_tokens("型号 L") == set()
    assert has_evidence("型号 L", "L 型支架") is False


def test_brand_only_overlap_across_categories_is_the_shipped_cost() -> None:
    """已知代价（用断言固定，不只是文档里说说）：同品牌、跨类目、中文段完全不相交的一对，新规则会放行。

    这是词面闸"任一分支重合即算有据"的既有语义（中文分支同形：`耳机` 撞上别处的 `耳机` 也算有据），
    新分支只是把同一尺度扩展到 ASCII。要拦得更严需要改动别的判定位置，不在这里顺手改。
    """
    assert legacy_has_evidence("Nike 冰箱", "Nike 男款运动鞋 官方直营 跑鞋") is False
    assert has_evidence("Nike 冰箱", "Nike 男款运动鞋 官方直营 跑鞋") is True


def test_word_tokens_shape() -> None:
    """token 形状：大小写折叠、型号词整体提取、混排词同时收 1 字与 2 字两种尾巴。"""
    assert word_tokens("UNIQLO T恤") == {"uniqlo", "t恤"}
    assert {"7000mb", "4k", "4k屏", "16g", "512g"} <= word_tokens("读写7000MB 4K屏 16G+512G")
    assert word_tokens("七天无理由退换货说明") == set()


def test_probe_text_face_maps_artifact_keys() -> None:
    """这条测试验证量具自身：评测产物用驼峰键名，ES 文档字段才是下划线命名。

    如果把 `ARTIFACT_KEY["sub_title"]` 错写回 `sub_title`，正文面会静默少一段 `sub_title`，
    干扰组的放过率从 0.0681 被误读成 0.0286 —— 少一半，且偏差方向是"看起来更严格"，
    最容易骗过读者。（第一版探针就栽在这里。）
    """
    assert set(TEXT_FIELDS) <= set(ARTIFACT_KEY)   # 生产正文面的每个字段都要有映射
    assert ARTIFACT_KEY["sub_title"] == "subTitle"
    assert ARTIFACT_KEY["category_name"] == "categoryName"   # 干扰组取跨类目样本用的也是产物键
