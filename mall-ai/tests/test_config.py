"""配置装载判据（批66-4 的判据⑦：三键缺一 ⇒ fail-loud 起不来；本文件只测 `parse_config` 这一层）。

纯函数、零网络、零凭据：真进程读数（起服务、读 Nacos、`mall-ai 就绪 {apiKeyLength: 54}`）走
验证单的 E 档，不在这份单测里冒充。
"""

from __future__ import annotations

import pytest

from app.config import ConfigError, parse_config

GOOD = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
      api-key: k
    internal:
      token: t
    portal:
      base-url: http://127.0.0.1:8085
"""


def test_complete_config_parses():
    s = parse_config(GOOD)
    assert s.llm_base_url == "https://api.stepfun.com/v1"
    assert s.llm_model == "step-3.5-flash"
    assert s.llm_api_key == "k"
    assert s.internal_token == "t"


def test_missing_key_fails_loud_and_names_it():
    """判据⑦本体：缺键不许给默认值，要炸，且要点名缺的是哪把键。"""
    broken = GOOD.replace("      api-key: k\n", "")
    with pytest.raises(ConfigError) as e:
        parse_config(broken)
    assert "mall.ai.llm.api-key" in str(e.value), f"要点名缺哪把键，实得：{e.value}"


def test_blank_value_counts_as_missing():
    """空白值等价于缺键（`_dig(...)` 的 `not` 判定）——留个空串比缺键更隐蔽，一并钉住。"""
    broken = GOOD.replace("api-key: k", "api-key: ''")
    with pytest.raises(ConfigError) as e:
        parse_config(broken)
    assert "mall.ai.llm.api-key" in str(e.value)


def test_non_yaml_fails_loud_without_leaking_content():
    """非 YAML 也只回类型名，不把整份配置（可能含密钥）带进异常消息。"""
    with pytest.raises(ConfigError) as e:
        parse_config("mall: [ai\n  broken")
    assert "YAML" in str(e.value)
    assert "broken" not in str(e.value) or "mall" not in str(e.value).split("YAML")[0]


# ---------- 精排候选池缺省（A2.2 L1：批72-补4 把缺省 20 收到 10，拿召回宽度换延迟）----------

def test_rerank_candidates_default_is_ten():
    """缺省必须是 10。这不是"顺手改的数"：20 → 10 是显式取舍（N 与延迟近似线性）。"""
    s = parse_config(GOOD)
    assert s.rerank_candidates == 10
    assert s.fingerprint()['rerankCandidates'] == '10'


def test_rerank_candidates_read_from_config_not_hardcoded():
    """阳性对照：配了就得用配的。缺了这条，上面那条对"缺省"的断言可能是恒真的假读数。"""
    s = parse_config(GOOD + "    rerank:\n      candidates: 30\n")
    assert s.rerank_candidates == 30
    assert s.fingerprint()['rerankCandidates'] == '30'


# ---------- 别名表（`mall.ai.retrieval.lexicon`）的形状守卫 ----------

_LEX_BASE = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
      api-key: k
    internal:
      token: t
    portal:
      base-url: http://127.0.0.1:8085
"""


def test_lexicon_absent_means_empty_dict_not_crash():
    s = parse_config(_LEX_BASE)
    assert s.retrieval_lexicon == {}
    assert s.fingerprint()['lexiconSize'] == '0'


def test_lexicon_parsed_as_str_to_str():
    s = parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        智能手机: 手机通讯
        短袖: T恤
""")
    assert s.retrieval_lexicon == {'智能手机': '手机通讯', '短袖': 'T恤'}
    assert s.fingerprint()['lexiconSize'] == '2'


def test_lexicon_wrong_shape_is_config_error():
    """形状不对要 fail-loud：写成列表/带空值都不能悄悄当成"没有别名表"。"""
    with pytest.raises(ConfigError):
        parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        - 智能手机
""")
    with pytest.raises(ConfigError):
        parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        智能手机: "   "
""")
