"""Langfuse 上报的关联键与 recorder 行为测试（全离线，不发任何网络请求）。

验证对话轮次的 trace_id 如何作为关联键传给 Langfuse SDK，覆盖以下契约：

1. 关联键原样递给 SDK：日志里的 trace id 与上报的 trace id 相同，中间不再生成第二个；
2. id 形状守门：langfuse==4.15.4 收到 36 位带连字符的 id 时只打印一句忽略并静默另起一条 trace，
   并不会抛错，所以"日志与 UI 指同一条链"必须自己先校验 id 形状，不能指望 SDK 拒绝；
3. 未配齐三把密钥时不构造客户端、零上报，服务仍正常启动（属于能力关闭，不是启动失败）；
4. 配齐三把密钥时恰好构造一次客户端；
5. SDK 抛异常时上报失败不改变对话结果，观测面的故障与主流程隔离；
6. metadata 递给 SDK 之前先过 security/redact.py 的脱敏表：表内的凭据键被打码，表外的业务词保持原文；
7. /chat/stream 真实流式链路上 root 与两条子 span（cs-graph、llm-chat）挂在同一个 trace id 下，
   子 span 的 parent_span_id 等于 root 的 span id；前面的用例只测桥接件本身，桥接件实现正确但没有
   被调用时照样通过，所以必须有这条走真实链路的用例；
8. 降级轮自动补一枚 degraded 布尔打分，方便在 UI 里筛出坏轮次；正常轮不多打。

关于 SDK 的实测约束：4.15.4 中 from langfuse.decorators import observe 会 ModuleNotFoundError，
只有 from langfuse import observe 可用。
"""

from __future__ import annotations

import logging
from uuid import uuid4

import pytest

from conftest import open_stream, parse_frames

from app.config import parse_config
from app.langfuse_report import (DEGRADED_SCORE, TRACE_ID_SHAPE, TurnRecorder, build_client,
                                 start_turn)

GOOD = """
mall:
  ai:
    llm:
      base-url: https://api.stepfun.com/v1
      model: m
    portal:
      base-url: http://127.0.0.1:8085
"""

# api-key、internal token、langfuse secret-key 三把密钥只从环境变量注入，不写进配置文件
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}
ENV_LANGFUSE = dict(ENV_OK, MALL_AI_LANGFUSE_SECRET_KEY="sk-lf-1")

LANGFUSE_ON = GOOD + """    langfuse:
      host: http://127.0.0.1:3000
      public-key: pk-lf-1
"""

# SDK 接受的 trace id 形状：32 位小写十六进制（uuid4 去掉连字符），实测原样被接受且逐字相等
TID = "c35aecce733f4f9491f24942d9e36b4f"


class RecordingClient:
    """Langfuse 客户端替身：记录每次 start_observation / create_score 的入参，不发网络请求。
    raises 传入异常时，每个方法都会抛出该异常，用于模拟观测端故障。"""

    def __init__(self, raises: Exception | None = None):
        self.calls: list[dict] = []
        self.updated: list[dict] = []
        self.ended = 0
        self.scores: list[dict] = []
        self.raises = raises
        self._n = 0

    def start_observation(self, **kwargs):
        if self.raises is not None:
            raise self.raises
        self.calls.append(kwargs)
        outer = self
        self._n += 1
        sid = f"obs-{self._n}"

        class Span:
            id = sid
            trace_id = (kwargs.get("trace_context") or {}).get("trace_id")

            def update(self, **kw):
                outer.updated.append({"observation": sid, **kw})

            def end(self, **kw):
                outer.ended += 1

        return Span()

    def create_score(self, **kwargs):
        if self.raises is not None:
            raise self.raises
        self.scores.append(kwargs)


def test_1_correlation_key_is_passed_verbatim():
    """关联键原样传递：root 收到的 trace_id 与日志、帧里的那枚完全一致，一个字符都不许多或少。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="有没有降噪的耳机")
    assert r.alive
    assert r.end(metadata={"frames": 3}) is True
    assert len(c.calls) == 1
    # 断言的是传进 trace_context 的那枚 id，而不是"客户端里存在某个 id"——后者在 SDK 自行另生成时也会通过
    assert c.calls[0]["trace_context"]["trace_id"] == TID
    assert c.calls[0]["name"] == "chat-turn"
    assert c.ended == 1, "开了不结 = trace 永远不落盘"


def test_2_malformed_id_is_refused_before_the_sdk():
    """id 形状守门：非法形状的 id 在递给 SDK 之前就被拒绝（同一个 client 用合法 id 作正向对照）。

    不守这一条的后果不是报错，而是静默分家：SDK 会忽略这枚 id 并自己另起一条 trace，
    日志里的 trace_id 与 UI 里的 trace 再也对不上。
    """
    c = RecordingClient()
    hyphenated = str(uuid4())          # 36 位带连字符的 uuid，SDK 会忽略它并另起一条 trace
    assert TRACE_ID_SHAPE.match(hyphenated) is None
    r = start_turn(c, trace_id=hyphenated, name="chat-turn", input_text="x")
    assert not r.alive
    assert r.end(metadata={"a": 1}) is False
    assert c.calls == [], "非法形状不许递给 SDK"

    r2 = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")   # 正向对照：合法 id 仍能正常上报
    assert r2.end() is True
    assert len(c.calls) == 1


def test_3_unconfigured_means_no_client_and_no_send():
    """未配齐三把密钥时不构造客户端、零上报，且配置本身照常解析（服务仍能启动）。

    "没有上报"这类反向断言要配一条正向对照才有意义，正向对照见下一个用例。
    """
    s = parse_config(GOOD, env=ENV_OK)             # 一个 langfuse 键都没有
    assert s.langfuse_host is None and s.langfuse_public_key is None
    assert build_client(s) is None
    c = RecordingClient()
    r = start_turn(None, trace_id=TID, name="chat-turn", input_text="x")
    assert not r.alive
    assert r.child("cs-graph").alive is False, "关了就是整格关：子 span 也不许冒出来"
    assert r.end(metadata={"a": 1}) is False
    assert c.calls == []
    assert s.fingerprint()["langfuseKeysSet"] == "N"


def test_4_all_three_keys_build_exactly_one_client(monkeypatch):
    """正向对照：三把密钥齐备时构造且只构造一次客户端，host 与两把 key 都传进构造函数。"""
    built: list[dict] = []

    class FakeLangfuse:
        def __init__(self, **kwargs):
            built.append(kwargs)

    import langfuse
    monkeypatch.setattr(langfuse, "Langfuse", FakeLangfuse, raising=False)

    s = parse_config(LANGFUSE_ON, env=ENV_LANGFUSE)
    client = build_client(s)
    assert len(built) == 1 and client is not None
    assert built[0]["host"] == "http://127.0.0.1:3000"
    assert built[0]["public_key"] == "pk-lf-1" and built[0]["secret_key"] == "sk-lf-1"
    assert s.fingerprint()["langfuseKeysSet"] == "Y"
    assert s.fingerprint()["langfuseBaseHost"] == "127.0.0.1:3000"
    # 指纹摘要里不能出现密钥的值或长度，避免把凭据信息带进日志
    blob = repr(s.fingerprint())
    assert "pk-lf-1" not in blob and "sk-lf-1" not in blob


def test_5_sdk_failure_does_not_break_the_turn(caplog):
    """观测端故障不打断主流程：SDK 在 root、子 span、打分、结束等任一路径抛异常，都只记 WARNING、不向上抛。"""
    boom = RuntimeError("clickhouse 没起")
    c = RecordingClient(raises=boom)
    with caplog.at_level(logging.WARNING):
        r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")   # root 起不来
        assert not r.alive
        assert r.child("cs-graph").alive is False
        assert r.end(metadata={"a": 1}) is False

        r2 = TurnRecorder(c, trace_id=TID, name="chat-turn")                 # root 起来后炸
        assert r2.child("llm-chat", as_type="generation").end(model="m") is False
        assert r2.score(DEGRADED_SCORE, value=1) is False
        assert r2.end(metadata={"a": 1}) is False
    assert "Langfuse" in caplog.text
    assert TID in caplog.text, "失败行必须带着那个 trace_id，否则事后追不到是哪一轮"


def test_6_metadata_is_redacted_before_leaving():
    """出门前脱敏：metadata 递给 SDK 之前先过 security/redact.py 那道脱敏表。

    断言用的键名取自脱敏表的实际清单（apikey、internaltoken、secret、password、authorization 等），
    不能凭印象编造：ticket 不在表内，会原文出去，因此不能拿它当脱敏靶子。
    token 一词存在歧义：它既可能是凭据键也可能是业务词（优惠券、分享 token），只在值看起来是长凭据串时打码。
    """
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")
    r.end(metadata={"internalToken": "tok-" + "x" * 24, "secret": "s" * 22,
                    "frames": 3, "token": "free-shipping"})
    assert len(c.updated) == 1
    sent = c.updated[0]["metadata"]
    assert sent["internalToken"] == "[已脱敏]" and sent["secret"] == "[已脱敏]"
    assert sent["token"] == "free-shipping", "短业务词不许被打码（否则 trace 里读不出用了哪张券）"
    assert sent["frames"] == 3, "脱敏不许顺手把正常读数一起洗掉"
    blob = repr(sent)
    assert "xxx" not in blob and "ssss" not in blob


def test_8_children_nest_under_the_root_span():
    """子 span 挂在 root 下：带同一个 trace_id，且 parent_span_id 等于 root 的 span id。
    UI 里的树形结构就靠这两个字段；root 没起来时子 span 必须是空操作，不能裸挂到别的 trace 上。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")
    root_id = "obs-1"          # 替身按调用序编号，root 是第一条
    g = r.child("cs-graph", as_type="chain", input={"questionChars": 5})
    g.end(output={"intent": "CHITCHAT"})
    gen = r.child("llm-chat", as_type="generation")
    gen.end(model="m", usage_details={"input": 10, "output": 5, "total": 15})
    r.end(metadata={"frames": 4})
    assert len(c.calls) == 3, "root + 两条子 span"
    for kwargs in c.calls[1:]:
        assert kwargs["trace_context"]["trace_id"] == TID
        assert kwargs["trace_context"]["parent_span_id"] == root_id, "子 span 必须挂在 root 下面"
    assert c.ended == 3, "三条都要收口"
    # 子 span 的 usage_details 原样到 SDK（成本读数别在半路丢）
    gen_update = [u for u in c.updated if u.get("usage_details")]
    assert gen_update and gen_update[0]["usage_details"]["total"] == 15


def test_9_degraded_turn_auto_scores_boolean():
    """降级轮自动补打分：metadata.aiFallback 为真时，end 自动补一枚 degraded 布尔分，
    comment 带 finishReason；正常轮不多打。两种情况写在同一个用例里互为对照。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")
    r.end(metadata={"finishReason": "fallback", "aiFallback": True})
    assert len(c.scores) == 1
    sc = c.scores[0]
    assert sc["name"] == DEGRADED_SCORE and sc["value"] == 1
    assert sc["data_type"] == "BOOLEAN"
    assert sc["trace_id"] == TID and "fallback" in sc["comment"]

    c2 = RecordingClient()
    r2 = start_turn(c2, trace_id=TID, name="chat-turn", input_text="x")
    r2.end(metadata={"finishReason": "stop", "aiFallback": False})
    assert c2.scores == [], "正常轮不许打降级分"


def test_10_end_is_idempotent():
    """end 幂等：调用两次只生效一次。finally 与错误处理路径都可能触发 end，重复调用不能重复上报。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")
    assert r.end(metadata={"n": 1}) is True
    assert r.end(metadata={"n": 2}) is False
    assert len(c.updated) == 1 and c.ended == 1


async def test_7_the_real_turn_reports_under_the_frames_own_trace_id(build_app):
    """真实链路接线（本文件的重点）：走 /chat/stream 完整一轮，done 帧里的 traceId 必须就是递给 SDK 的 id，
    且 root 与两条子 span 全挂在同一个 id 下。

    前面的用例测的都是桥接件本身；桥接件实现正确但没有被调用时，那些用例照样全通过。
    这不是假想：验签逻辑曾一度在主流程里是死代码，却因为只测桥接件而全部通过。
    所以这条不测形状，只验证一件事：/chat/stream 真的把这一轮交给了这个关联键。
    它同时覆盖"同一个 traceId 在日志与 UI 两边指同一条链"里可离线验证的那一半；
    UI 那一半需要真实运行 Langfuse 才能验证。
    """
    app = build_app(pieces=("你", "好", "，我是 AI 助手"))
    spy = RecordingClient()
    app.state.langfuse = spy                      # 测试夹具默认不带 langfuse，这里手动注入（生产环境由 lifespan 装配）

    status, headers, body = await open_stream(app)
    assert status == 200, body
    frames = parse_frames(body)
    assert frames[-1][0] == "done", frames
    trace_in_frame = frames[-1][1]["traceId"]     # done 帧的 traceId 字段名保持不变

    names = [k["name"] for k in spy.calls]
    assert names == ["chat-turn", "cs-graph", "llm-chat"], f"root+图+生成 三条，实得 {names}"
    assert spy.calls[0]["trace_context"]["trace_id"] == trace_in_frame
    assert spy.calls[0]["trace_context"]["trace_id"] == headers.get("x-trace-id")
    root_id = "obs-1"
    for kwargs in spy.calls[1:]:
        assert kwargs["trace_context"]["trace_id"] == trace_in_frame, "子 span 不许跑到别的 trace 上"
        assert kwargs["trace_context"]["parent_span_id"] == root_id
        assert kwargs["trace_context"]["parent_span_id"] != trace_in_frame
    assert spy.ended == 3, "开了不结 = 这一轮永远不会落进 Langfuse"
    # 图子 span 的 output 带路由读数（UI 里不用翻日志就知道这轮路由到哪）
    graph_out = [u for u in spy.updated if "intent" in (u.get("output") or {})]
    assert graph_out and graph_out[0]["output"]["intent"] == "CHITCHAT"


async def test_10_ticket_unreachable_degrades_with_a_trace(build_app, monkeypatch):
    """降级轮也要有观测面：问不到票根（PortalUnreachable）时，这一轮仍必须在 Langfuse 留下 root。

    如果这一支在 start_turn 之前就返回，整轮都不进 Langfuse，
    降级轮的 done.traceId 在事件表里就查不到记录。"""
    app = build_app(pieces=("x",))
    spy = RecordingClient()
    app.state.langfuse = spy

    from app.ticket import PortalUnreachable

    async def boom(*a, **k):
        raise PortalUnreachable("票根问不到")

    monkeypatch.setattr("app.main.resolve_ticket", boom, raising=True)

    status, headers, body = await open_stream(app)
    assert status == 200, body
    assert headers.get("x-ai-fallback") == "true"
    frames = parse_frames(body)
    assert [f[0] for f in frames] == ["delta", "done"], frames
    trace_in_frame = frames[-1][1]["traceId"]
    assert frames[-1][1]["finishReason"] == "fallback" and frames[-1][1]["aiFallback"] is True

    names = [k["name"] for k in spy.calls]
    assert names == ["chat-turn"], f"降级轮也必须开一枚 root（现在实得 {names}）"
    assert spy.calls[0]["trace_context"]["trace_id"] == trace_in_frame
    assert spy.ended == 1, "开了不结 = 降级轮永远不会落进 Langfuse"
    meta = spy.updated[0]["metadata"]
    assert meta["aiFallback"] is True and meta["finishReason"] == "fallback"
    assert meta["frames"] == 2


# —— session 归组（propagate_attributes 接线）——

class _AttrSpy:
    """propagate_attributes 的测试替身：记录每次进入与退出时携带的 session_id，不发网络请求。"""

    def __init__(self, raises: Exception | None = None):
        self.entered: list[str | None] = []
        self.exited = 0
        self.raises = raises

    def __call__(self, *, session_id=None):
        if self.raises is not None:
            raise self.raises
        outer = self

        class Ctx:
            def __enter__(self):
                outer.entered.append(session_id)
                return self

            def __exit__(self, *a):
                outer.exited += 1
                return False

        return Ctx()


def test_11_session_id_is_propagated_around_every_observation(monkeypatch):
    """提供 session_id 时，root 与每一个子 span 的创建都要发生在
    propagate_attributes(session_id=…) 上下文里：v4 的归组读的是事件上的属性，
    只在 root 上带 session_id 等于在赌实现细节。"""
    import langfuse

    spy = _AttrSpy()
    monkeypatch.setattr(langfuse, "propagate_attributes", spy)
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x", session_id="sess-9")
    r.child("cs-graph", as_type="chain")
    r.end()
    assert spy.entered == ["sess-9", "sess-9"], "root 与子 span 各要进一次"
    assert spy.exited == 2, "每次 enter 都必须配上 exit（不跨 await 持 token 的纪律）"
    assert len(c.calls) == 2, "root + child 照常发"


def test_12_without_session_id_nothing_is_propagated_positive_control(monkeypatch):
    """正向对照：不提供 session_id 时，一次都不调用 propagate_attributes，观测照常开启。"""
    import langfuse

    spy = _AttrSpy()
    monkeypatch.setattr(langfuse, "propagate_attributes", spy)
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")   # 无 session_id
    r.child("llm-chat", as_type="generation")
    assert r.end(metadata={"frames": 3}) is True
    assert spy.entered == [] and spy.exited == 0
    assert len(c.calls) == 2


def test_13_broken_propagate_hook_does_not_disable_the_observation_face(monkeypatch):
    """归组钩子本身抛异常时，退回无 session 上报，不影响本轮观测：root 仍要起来、仍要结束。
    观测面的故障不改变对话结果。"""
    import langfuse

    monkeypatch.setattr(langfuse, "propagate_attributes", _AttrSpy(raises=RuntimeError("boom")))
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x", session_id="sess-9")
    assert r.alive is True, "接不上归组只该降级到无 session，不该整格关闭"
    assert r.end(metadata={}) is True
    assert len(c.calls) == 1


if __name__ == "__main__":                     # noqa: 供命令行直接运行本文件时启用 pytest
    raise SystemExit(pytest.main([__file__, "-q"]))
