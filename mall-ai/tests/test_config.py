"""配置装载判据（批66-4 的判据⑦：三键缺一 ⇒ fail-loud 起不来；本文件只测 `parse_config` 这一层）。

纯函数、零网络、零凭据：真进程读数（起服务、读 Nacos、`mall-ai 就绪 {apiKeyLength: 54}`）走
验证单的 E 档，不在这份单测里冒充。

🔴 批236 · T-46 改了取值的**来源**（不是改了「缺就起不来」这条性质）：
`mall.ai.llm.api-key` / `mall.ai.internal.token` / `mall.ai.langfuse.secret-key` / `mall.ai.ticket.secret`（续推轮第四把）
的值不再进 dataId，改环境变量注入（`ENV_KEY_SOURCE`）；dataId 里**还带着**这些键 ⇒ 也拒绝启动（防有人把明文发回去）。
前两项必填，后两项是「缺 = 能力/观测降级，不是起不来」——通道换了、性质没换，两条各有判据。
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

# 批236：两把必填凭据的环境变量注入形态（测试用假值；⛔ 真值不许进这份文件）
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}


def test_complete_config_parses():
    s = parse_config(GOOD, env=ENV_OK)
    assert s.llm_base_url == "https://api.stepfun.com/v1"
    assert s.llm_model == "step-3.5-flash"
    assert s.llm_api_key == "k"
    assert s.internal_token == "t"


def test_missing_dataid_key_fails_loud_and_names_it():
    """判据⑦的 dataId 半边：缺键不许给默认值，要炸，且要点名缺的是哪把键。"""
    broken = GOOD.replace("      base-url: https://api.stepfun.com/v1\n", "")
    with pytest.raises(ConfigError) as e:
        parse_config(broken, env=ENV_OK)
    assert "mall.ai.llm.base-url" in str(e.value), f"要点名缺哪把键，实得：{e.value}"


def test_missing_env_key_fails_loud_and_names_it():
    """判据⑦的 env 半边（批236 新增）：环境变量缺一把 ⇒ 炸，且同时点名 env 变量名与它对应的配置键。"""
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
    """批236 的牙：这些键的值只许待在环境变量里。dataId 里出现即拒绝 —— ⛔ 不许「悄悄忽略多出来的键」，
    那会让一次误发明文变成一次无人察觉的回归。"""
    with pytest.raises(ConfigError) as e:
        parse_config(dataid_text, env=ENV_OK)
    assert dotted in str(e.value)


def test_ticket_secret_channel_changed_but_not_its_nature():
    """续推轮那一把（第四把环境变量）的两向：env 给了 ⇒ `ticketSecretSet=Y`；env 不给 ⇒ **服务照常解析成功**、
    只是标 N（批70 的降级路「票回源问 Java」不许被改成启动失败 —— 换的是通道不是性质）。"""
    s_on = parse_config(GOOD, env=dict(ENV_OK, MALL_AI_TICKET_SECRET="s" * 32))
    assert s_on.ticket_secret == "s" * 32 and s_on.fingerprint()["ticketSecretSet"] == "Y"
    s_off = parse_config(GOOD, env=ENV_OK)
    assert s_off.ticket_secret is None and s_off.fingerprint()["ticketSecretSet"] == "N"


def test_langfuse_secret_missing_only_closes_observation_plane():
    """批132 乙案那格不许回归：langfuse 三键不齐 ⇒ 观测面关闭、服务照常起。
    阳性对照在下面这条（三键齐 ⇒ KeysSet=Y）。"""
    s = parse_config(GOOD + "    langfuse:\n      host: http://127.0.0.1:3000\n      public-key: pk-lf-1\n",
                     env=ENV_OK)
    assert s.langfuse_secret_key is None
    assert s.fingerprint()["langfuseKeysSet"] == "N"


def test_langfuse_three_sources_together_set_keys_flag():
    """阳性对照：host+public-key 来自 dataId、secret-key 来自 env ⇒ 三键齐才 Y。"""
    s = parse_config(GOOD + "    langfuse:\n      host: http://127.0.0.1:3000\n      public-key: pk-lf-1\n",
                     env=dict(ENV_OK, MALL_AI_LANGFUSE_SECRET_KEY="sk-lf-1"))
    assert s.langfuse_secret_key == "sk-lf-1"
    assert s.fingerprint()["langfuseKeysSet"] == "Y"
    # fingerprint 只报长度不报值（批233 遮 member_username 同族纪律）
    assert s.fingerprint()["apiKeyLength"] == "1"


def test_non_yaml_fails_loud_without_leaking_content():
    """非 YAML 也只回类型名，不把整份配置（可能含密钥）带进异常消息。"""
    with pytest.raises(ConfigError) as e:
        parse_config("mall: [ai\n  broken")
    assert "YAML" in str(e.value)
    assert "broken" not in str(e.value) or "mall" not in str(e.value).split("YAML")[0]


# ---------- 精排候选池缺省（A2.2 L1：批72-补4 曾 20 → 10 换延迟；批271 按 999 条标注集读数收回 20）----------

def test_rerank_candidates_default_is_twenty():
    """缺省必须是 20（沿革：卡面 100 → 20 → 10 → 20）。这不是"顺手改的数"：
    批72-补4 的 20 → 10 是拿召回宽度换延迟；批271 第一次量出那条取舍的代价 = pool 10 → 20 后
    `longtail` nDCG 相对 +42.10% → **+65.78%**、`precision@10` +2.28%、护栏最差 -0.21%
    （同一份 999 条标注集，见 `docs/testing.md` §90 与 `.qoder-tmp/b271-full.json`）。"""
    s = parse_config(GOOD, env=ENV_OK)
    assert s.rerank_candidates == 20
    assert s.fingerprint()['rerankCandidates'] == '20'


def test_rerank_candidates_read_from_config_not_hardcoded():
    """阳性对照：配了就得用配的。缺了这条，上面那条对"缺省"的断言可能是恒真的假读数。"""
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


# ---------- M7 成本告警线两键（批249：装载点补齐 —— 此前字段/指纹/configure 都在，唯独 parse 没接） ----------

def test_cost_alert_defaults_are_off():
    """缺省必须是 0（0 = 关闭；⛔ 不因没配就报，也不因没配就起不来）。"""
    s = parse_config(GOOD, env=ENV_OK)
    assert s.ai_cost_alert_total_tokens == 0
    assert s.ai_cost_alert_calls_per_capability == 0
    assert s.fingerprint()['aiCostAlertTotalTokens'] == '0'
    assert s.fingerprint()['aiCostAlertCallsPerCapability'] == '0'


def test_cost_alert_read_from_config_not_hardcoded():
    """阳性对照：配了就得用配的（缺这条，上面那条"缺省 0"可能是恒真的假读数）。"""
    s = parse_config(GOOD + "    cost-alert-total-tokens: 300000\n    cost-alert-calls-per-capability: 12\n",
                     env=ENV_OK)
    assert s.ai_cost_alert_total_tokens == 300000
    assert s.ai_cost_alert_calls_per_capability == 12
    assert s.fingerprint()['aiCostAlertTotalTokens'] == '300000'
    assert s.fingerprint()['aiCostAlertCallsPerCapability'] == '12'

