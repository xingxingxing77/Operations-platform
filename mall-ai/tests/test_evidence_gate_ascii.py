"""Wave A / A2 的判据：词面证据闸 `has_evidence` 的 ASCII / 混排词兜底档。

三条主轴，对着 AGENTS.md §6 的硬规矩：
  ① **阳性对照**：中文那一档的行为**逐字不变** —— 新档只在旧档判不了的地方开口。判据形状是
     「纯中文对子集合上 `has_evidence == legacy_has_evidence` 逐条相等」，不是抽一条看一条；
  ② **变异证明**：三发摘掉就红 —— 退回纯 bigram（两格恢复档红）/ 去掉混排正则（`price` 那档红）/
     `token` 下限降到 1（单字母那发红）。下限那发钉在 `test_single_letter_is_not_evidence`；
  ③ **代价写进期望**：跨类目只靠品牌词相撞放过去的那类命中，**明写成一条 `is True` 的判据**，
     ⛔ 不许只在文档里承认代价。（现测代价：干扰档放过率 0.0681 → 0.0717，`noanswer` 档 0.0036 不动。）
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

# 逐字取自基准产物（`crosslingual-7` 的一条 gain=3 文档正文面 = name + sub_title + keywords）
RECOVERED_DOC_TEXT = ("优衣库 速干T恤 圆领 旅行 速干 圆领 官方直营 全国联保 "
                      "短袖,体恤,T恤衫,UNIQLO,速干,圆领,T恤")
# `price` 档同形状：查询里唯一有信息量的词就是混排词 `T恤` 本身（没有品牌词可救）
MIXED_DOC_TEXT = "优衣库 纯棉T恤 重磅 通勤 学生 官方直营 全国联保 短袖,体恤,T恤衫,UNIQLO,纯棉,重磅,T恤"

# 纯中文对子 = 旧档判得动的那一批，新档不许改变它们的归属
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
    """阳性对照：中文档逐条前后同值；期望为 True 的那些还必须**是中文档判出来的**（不是新档蒙对）。"""
    assert has_evidence(query, text) is expect
    assert legacy_has_evidence(query, text) is expect
    if expect:
        assert cjk_bigrams(query) & cjk_bigrams(text)


def test_ascii_brand_query_is_no_longer_killed() -> None:
    """"前"读数钉在这里：旧规则对 `crosslingual-7/84/86` 三条恒判无据（3/999，全档 gain=3 全杀）。

    查询侧 `恤` 前面站着 ASCII `T` ⇒ 汉字段只剩单字 ⇒ bigram 集为空 ⇒ 旧档连"判"都没发生。
    变异位 M2a：把 `has_evidence` 退回纯 bigram ⇒ 这一发红。
    """
    assert legacy_has_evidence("UNIQLO T恤", RECOVERED_DOC_TEXT) is False
    assert has_evidence("UNIQLO T恤", RECOVERED_DOC_TEXT) is True


def test_mixed_word_query_is_no_longer_killed() -> None:
    """`price` 那四条同形状（「599元以内的T恤」），靠混排整词 `t恤` 两侧同形接住。

    变异位 M3：摘掉 `_MIXED_RUN` ⇒ 查询侧只剩 `599`、正文侧只剩 `uniqlo` ⇒ 这一发红。
    ⛔ 不是把 token 下限降到 1 来救（那等于拿单个字母当证据，见下一条）。
    """
    assert "t恤" in word_tokens("599元以内的T恤")
    assert legacy_has_evidence("599元以内的T恤", MIXED_DOC_TEXT) is False
    assert has_evidence("599元以内的T恤", MIXED_DOC_TEXT) is True


def test_absent_ascii_token_is_still_no_evidence() -> None:
    """⛔ 新档不是"见到英文就放行"：词确实没出现在文本里 ⇒ 仍判无据。

    这条钉住 `evals/golden_set.json` 里 `evidence-ascii-query-cannot-be-judged` 的语义变更：
    改前恒 False（语言盲），改后 False 的理由是"词面没有"（真无据）。
    """
    assert has_evidence("abc", "蓝牙耳机") is False
    assert has_evidence("iPhone15", "优衣库 纯棉T恤 重磅") is False


def test_single_letter_is_not_evidence() -> None:
    """下限 2 有牙：单个字母/单个数字撑起的重叠不算证据（与中文要两个汉字同尺度）。

    变异位 M2b：`_MIN_WORD_TOKEN_LEN = 1` ⇒ `L` 与 `L` 相撞 ⇒ 这一发红。
    """
    assert _MIN_WORD_TOKEN_LEN == 2
    assert word_tokens("型号 L") == set()
    assert has_evidence("型号 L", "L 型支架") is False


def test_brand_only_overlap_across_categories_is_the_shipped_cost() -> None:
    """代价不是注释：同品牌、跨类目、中文段完全不相交的一对，新档**会**放行。

    这是词面闸"任一档重合即有据"的既有语义（中文档同形：`耳机` 撞上别处的 `耳机`），
    新档只是把同一尺度伸到 ASCII。拦得更严要动的是别的判据位，⛔ 不在这一批顺手改。
    """
    assert legacy_has_evidence("Nike 冰箱", "Nike 男款运动鞋 官方直营 跑鞋") is False
    assert has_evidence("Nike 冰箱", "Nike 男款运动鞋 官方直营 跑鞋") is True


def test_word_tokens_shape() -> None:
    """token 形状：大小写折叠、型号词整取、混排词同时收 1 字与 2 字两种尾巴。"""
    assert word_tokens("UNIQLO T恤") == {"uniqlo", "t恤"}
    assert {"7000mb", "4k", "4k屏", "16g", "512g"} <= word_tokens("读写7000MB 4K屏 16G+512G")
    assert word_tokens("七天无理由退换货说明") == set()


def test_probe_text_face_maps_artifact_keys() -> None:
    """量具自身的一发（批264 第一版就栽在这里）：产物是驼峰、ES 文档字段才是下划线。

    把 `ARTIFACT_KEY["sub_title"]` 写回 `sub_title` ⇒ 正文面静默少一段 `sub_title`，
    干扰档放过率从 0.0681 读成 0.0286（少一半，且方向是"看起来更严"，最容易被骗的一向）。
    """
    assert set(TEXT_FIELDS) <= set(ARTIFACT_KEY)   # 生产正文面的每一字段都要有映射
    assert ARTIFACT_KEY["sub_title"] == "subTitle"
    assert ARTIFACT_KEY["category_name"] == "categoryName"   # 干扰档取跨类目用的也是产物键
