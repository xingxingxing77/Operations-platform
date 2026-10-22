"""配置装载的单元测试：必填配置键缺失时 `parse_config` 必须报错并点名缺哪一把；本文件只测解析层。

纯函数测试，不依赖网络与真实凭据；进程级读数（启动服务、连 Nacos、就绪日志）不在本文件覆盖范围。

凭据类配置键 `mall.ai.llm.api-key` / `mall.ai.internal.token` / `mall.ai.langfuse.secret-key` /
`mall.ai.ticket.secret` 的值不再写入 Nacos dataId，改为环境变量注入（`ENV_KEY_SOURCE`）；
dataId 里若仍带有这些键则拒绝启动，防止有人把明文密钥发回配置中心。
前两项必填、缺一即起不来；后两项缺失只是对应能力/观测降级、不阻止启动 —— 来源换了，性质没换。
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
    portal:
      base-url: http://127.0.0.1:8085
"""

# 两把必填凭据的环境变量注入形态（测试用假值，真实值不得出现在这份文件里）
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}


def test_complete_config_parses():
    s = parse_config(GOOD, env=ENV_OK)
    assert s.llm_base_url == "https://api.stepfun.com/v1"
    assert s.llm_model == "step-3.5-flash"
    assert s.llm_api_key == "k"
    assert s.internal_token == "t"


def test_missing_dataid_key_fails_loud_and_names_it():
    """dataId 侧：缺必填配置键不给默认值，直接报错并点名缺的是哪把键。"""
    broken = GOOD.replace("      base-url: https://api.stepfun.com/v1\n", "")
    with pytest.raises(ConfigError) as e:
        parse_config(broken, env=ENV_OK)
    assert "mall.ai.llm.base-url" in str(e.value), f"要点名缺哪把键，实得：{e.value}"


def test_missing_env_key_fails_loud_and_names_it():
    """环境变量侧：缺一把环境变量即报错，同时点名环境变量名与它对应的配置键。"""
    with pytest.raises(ConfigError) as e:
        parse_config(GOOD, env={"MALL_AI_INTERNAL_TOKEN": "t"})
    msg = str(e.value)
    assert "MALL_AI_LLM_API_KEY" in msg, f"要点名缺哪个环境变量，实得：{msg}"
    assert "mall.ai.llm.api-key" in msg, f"还要能追回配置键，实得：{msg}"


def test_blank_env_value_counts_as_missing():
    """空白值等价于缺键（留个空串比缺键更隐蔽）。"""
    with pytest.raises(ConfigError) as e:
        parse_config(GOOD, env={"MALL_AI_LLM_API_KEY": "   ", "MALL_AI_INTERNAL_TOKEN": "t"})
    assert "MALL_AI_LLM_API_KEY" in str(e.value)


@pytest.mark.parametrize("dotted,dataid_text", [
    ("mall.ai.llm.api-key",
     GOOD.replace("      model: step-3.5-flash\n",
                  "      model: step-3.5-flash\n      api-key: leaked\n")),
    ("mall.ai.internal.token", GOOD + "    internal:\n      token: leaked\n"),
    ("mall.ai.langfuse.secret-key", GOOD + "    langfuse:\n      secret-key: leaked\n"),
    ("mall.ai.ticket.secret", GOOD + "    ticket:\n      secret: leaked\n"),
])
def test_dataid_still_carrying_a_secret_key_is_rejected(dotted, dataid_text):
    """这些凭据键的值只允许来自环境变量，dataId 里出现即拒绝 —— 不允许悄悄忽略多余的密钥键，
    否则一次误发明文会变成无人察觉的回归。"""
    with pytest.raises(ConfigError) as e:
        parse_config(dataid_text, env=ENV_OK)
    assert dotted in str(e.value)


def test_ticket_secret_channel_changed_but_not_its_nature():
    """`MALL_AI_TICKET_SECRET` 的两个方向：给了 ⇒ `ticketSecretSet=Y`；不给 ⇒ 解析照常成功、只是标 N。
    票校验的降级路径（回源询问 Java 侧）不允许被改成启动失败 —— 换的是注入来源，不是性质。"""
    s_on = parse_config(GOOD, env=dict(ENV_OK, MALL_AI_TICKET_SECRET="s" * 32))
    assert s_on.ticket_secret == "s" * 32 and s_on.fingerprint()["ticketSecretSet"] == "Y"
    s_off = parse_config(GOOD, env=ENV_OK)
    assert s_off.ticket_secret is None and s_off.fingerprint()["ticketSecretSet"] == "N"


def test_langfuse_secret_missing_only_closes_observation_plane():
    """langfuse 三键不齐 ⇒ 观测面关闭、服务照常启动，这一行为不允许回归。
    对照用例见下一条（三键齐全 ⇒ KeysSet=Y）。"""
    s = parse_config(GOOD + "    langfuse:\n      host: http://127.0.0.1:3000\n      public-key: pk-lf-1\n",
                     env=ENV_OK)
    assert s.langfuse_secret_key is None
    assert s.fingerprint()["langfuseKeysSet"] == "N"


def test_langfuse_three_sources_together_set_keys_flag():
    """对照用例：host+public-key 来自 dataId、secret-key 来自环境变量，三键齐全才置 Y。"""
    s = parse_config(GOOD + "    langfuse:\n      host: http://127.0.0.1:3000\n      public-key: pk-lf-1\n",
                     env=dict(ENV_OK, MALL_AI_LANGFUSE_SECRET_KEY="sk-lf-1"))
    assert s.langfuse_secret_key == "sk-lf-1"
    assert s.fingerprint()["langfuseKeysSet"] == "Y"
    # fingerprint 只报告密钥长度、不报告明文值
    assert s.fingerprint()["apiKeyLength"] == "1"


def test_non_yaml_fails_loud_without_leaking_content():
    """非 YAML 也只回类型名，不把整份配置（可能含密钥）带进异常消息。"""
    with pytest.raises(ConfigError) as e:
        parse_config("mall: [ai\n  broken")
    assert "YAML" in str(e.value)
    assert "broken" not in str(e.value) or "mall" not in str(e.value).split("YAML")[0]


# ---------- 精排候选池默认值（曾为换取延迟把 20 调成 10，后依据 999 条标注集的实测读数改回 20）----------

def test_rerank_candidates_default_is_twenty():
    """默认值必须是 20（历史演变：100 → 20 → 10 → 20）。这不是随手定的数：
    20 → 10 是拿召回宽度换延迟；实测把候选池从 10 恢复到 20 后，
    同一份 999 条标注集上 `longtail` nDCG 的相对提升从 +42.10% 变为 +65.78%，
    `precision@10` +2.28%，最差护栏 -0.21%。"""
    s = parse_config(GOOD, env=ENV_OK)
    assert s.rerank_candidates == 20
    assert s.fingerprint()['rerankCandidates'] == '20'


def test_rerank_candidates_read_from_config_not_hardcoded():
    """对照用例：配置了就必须生效。缺了这条，上面那条对默认值的断言可能恒真、失去意义。"""
    s = parse_config(GOOD + "    rerank:\n      candidates: 30\n", env=ENV_OK)
    assert s.rerank_candidates == 30
    assert s.fingerprint()['rerankCandidates'] == '30'


# ---------- 别名表（`mall.ai.retrieval.lexicon`）的形状守卫 ----------

_LEX_BASE = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: step-3.5-flash
    portal:
      base-url: http://127.0.0.1:8085
"""


def test_lexicon_absent_means_empty_dict_not_crash():
    s = parse_config(_LEX_BASE, env=ENV_OK)
    assert s.retrieval_lexicon == {}
    assert s.fingerprint()['lexiconSize'] == '0'


def test_lexicon_parsed_as_str_to_str():
    s = parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        智能手机: 手机通讯
        短袖: T恤
""", env=ENV_OK)
    assert s.retrieval_lexicon == {'智能手机': '手机通讯', '短袖': 'T恤'}
    assert s.fingerprint()['lexiconSize'] == '2'


def test_lexicon_wrong_shape_is_config_error():
    """形状不对要 fail-loud：写成列表/带空值都不能悄悄当成"没有别名表"。"""
    with pytest.raises(ConfigError):
        parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        - 智能手机
""", env=ENV_OK)
    with pytest.raises(ConfigError):
        parse_config(_LEX_BASE + """    retrieval:
      lexicon:
        智能手机: "   "
""", env=ENV_OK)


# ---------- 成本告警线两键（此前字段/指纹/configure 都在，唯独解析装载没接上，现已补齐） ----------

def test_cost_alert_defaults_are_off():
    """默认值必须是 0（0 = 关闭）：未配置时不告警，也不阻止启动。"""
    s = parse_config(GOOD, env=ENV_OK)
    assert s.ai_cost_alert_total_tokens == 0
    assert s.ai_cost_alert_calls_per_capability == 0
    assert s.fingerprint()['aiCostAlertTotalTokens'] == '0'
    assert s.fingerprint()['aiCostAlertCallsPerCapability'] == '0'


def test_cost_alert_read_from_config_not_hardcoded():
    """对照用例：配置了就必须生效（缺这条，上面那条"默认 0"的断言可能恒真、失去意义）。"""
    s = parse_config(GOOD + "    cost-alert-total-tokens: 300000\n    cost-alert-calls-per-capability: 12\n",
                     env=ENV_OK)
    assert s.ai_cost_alert_total_tokens == 300000
    assert s.ai_cost_alert_calls_per_capability == 12
    assert s.fingerprint()['aiCostAlertTotalTokens'] == '300000'
    assert s.fingerprint()['aiCostAlertCallsPerCapability'] == '12'

