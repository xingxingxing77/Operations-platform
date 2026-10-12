"""批132（乙）→ 批206 判据：`trace_id` 与 Langfuse trace 的**关联键** + 全程 recorder 形状
（全离线，⛔ 不发任何网络请求）。

D68 第 3 条要的是「契约 `done.traceId` 不改字段、只换生产者……接上 Langfuse 时用同一个 id 做关联键」。
批206 把批132 的「turn 级单节点」升级成「root 开在轮次起点 + 子 span（图/生成）+ 降级自动打分」，
判据跟着换代：

1. 关联键**原样**递给 SDK（日志里那个 id == trace 的 id，中间不再生成第二个）；
2. 🔴 形状守门：`langfuse==4.15.4` 收到 36 位带连字符的 id 时报的是
   「not a valid 32 lowercase hex … **Ignoring trace ID**」⇒ 它是**静默另起一条 trace**，
   不是报错。所以"两边指同一条链"这件事只能自己守，⛔ 不能指望 SDK 拒；
3. 未配三键 ⇒ 不构造客户端、上报零调用（**能力关闭**，不是启动失败）；
4. 配齐三键 ⇒ 恰好构造一次；
5. SDK 抛异常 ⇒ 上报失败**不许**改变对话结果（与批79「副作用不许打断主流程」同族）；
6. metadata 出门前过 `redact()` ⇒ `security/redact.py` 表内那些凭据键不打出去，表外的业务词照原文
   （第一版我拿表外的 `ticket` 当靶子，那格是**假判据** —— 见该条正文）；
7. 🔴 接线：`/chat/stream` 真流路上 root + 两条子 span（cs-graph / llm-chat）全部挂在**同一个**
   trace id 下，子 span 的 `parent_span_id` == root 的 id —— 那条"死代码而 97 条判据全绿"
   的病（批70）只能靠这条真流路判据治；
8. 降级轮自动补一枚 `degraded` 布尔分（UI 筛坏轮次的一等入口），正常轮**不许**多打。

探针③ 的读数（同批实测，记进 `docs/backend/observability.md` §7.1）：4.15.4 里
`from langfuse.decorators import observe` ⇒ **ModuleNotFoundError**，`from langfuse import observe` 可用。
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

# 🔴 批236 · T-46：api-key / internal token / langfuse secret-key 三键不再进 dataId，改环境变量注入
ENV_OK = {"MALL_AI_LLM_API_KEY": "k", "MALL_AI_INTERNAL_TOKEN": "t"}
ENV_LANGFUSE = dict(ENV_OK, MALL_AI_LANGFUSE_SECRET_KEY="sk-lf-1")

LANGFUSE_ON = GOOD + """    langfuse:
      host: http://127.0.0.1:3000
      public-key: pk-lf-1
"""

# SDK 认的 trace id 形状（实测：uuid4().hex 原样被接受、observation.trace_id 逐字相等）
TID = "c35aecce733f4f9491f24942d9e36b4f"


class RecordingClient:
    """替身：记下每一次 start_observation / create_score 的入参，⛔ 不发网络。
    `raises` = 每个方法都炸（判据⑤ 的"观测面挂了"）。"""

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
    """判据① 关联键原样：root 收到的 trace_id == 我们日志/帧里那个，一个字符都不许多或少。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="有没有降噪的耳机")
    assert r.alive
    assert r.end(metadata={"frames": 3}) is True
    assert len(c.calls) == 1
    # 🔴 断的是**传进去的那枚上下文里的 id**，不是"客户端里有个 id"——后者对"SDK 自己另生成一个"照样绿
    assert c.calls[0]["trace_context"]["trace_id"] == TID
    assert c.calls[0]["name"] == "chat-turn"
    assert c.ended == 1, "开了不结 = trace 永远不落盘"


def test_2_malformed_id_is_refused_before_the_sdk():
    """判据② 形状守门（阳性对照：同一个 client，合法 id 照发）。

    不守这格的后果不是报错，是**静默分家**：SDK 会 Ignoring trace ID 然后自己起一条，
    日志里的 trace_id 与 UI 里的 trace 再也对不上，而这批判据① 那条会红在"两边同指一条链"上。
    """
    c = RecordingClient()
    hyphenated = str(uuid4())          # 36 位带连字符 —— SDK 实测会"忽略并另起"
    assert TRACE_ID_SHAPE.match(hyphenated) is None
    r = start_turn(c, trace_id=hyphenated, name="chat-turn", input_text="x")
    assert not r.alive
    assert r.end(metadata={"a": 1}) is False
    assert c.calls == [], "非法形状不许递给 SDK"

    r2 = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")   # 阳性对照
    assert r2.end() is True
    assert len(c.calls) == 1


def test_3_unconfigured_means_no_client_and_no_send():
    """判据③ 未配三键 ⇒ 不构造、零上报，且**配置本身照常解析**（服务起得来那格不许回归）。

    反证类断言（"没上报"）不配正向对照就等于没测 —— 正向对照在判据④。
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
    """判据④ 阳性对照：三键齐 ⇒ 构造一次，且 host/两把 key 都送到构造函数里。"""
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
    # 🔴 指纹里不许出现 key 的值或长度（新增的观测面按这条口径，不沿用旧的 apiKeyLength 写法）
    blob = repr(s.fingerprint())
    assert "pk-lf-1" not in blob and "sk-lf-1" not in blob


def test_5_sdk_failure_does_not_break_the_turn(caplog):
    """判据⑤ 副作用不许打断主流程：SDK 炸了（root/子span/打分/收口全路径），只记 WARNING、不抛。"""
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
    """判据⑥ 出门脱敏：metadata 过 `security/redact.py` 那道表再递给 SDK。

    🔴 键名照 redact **实际的清单**来（`apikey/internaltoken/secret/password/authorization/...`），
    ⛔ 不是我想象的那份 —— 第一版我拿 `ticket` 试，它不在表里、照样原文出去，那格其实是假判据。
    顺带钉住 `token` 那档歧义口径：它既当凭据键也当业务词（优惠券/分享 token），只在值像长凭据串时打码。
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
    """判据⑧（批206 新增）：子 span 带同一 trace_id + `parent_span_id` == root 的 id ——
    UI 里树形挂靠靠的就是这两个字段；root 没起来时子 span 必须是 no-op（不许裸挂到别的 trace 上）。"""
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
    """判据⑨（批206 新增）：metadata.aiFallback 为真 ⇒ end 自动补一枚 `degraded` BOOLEAN 分，
    comment 带 finishReason；正常轮**不许**多打（阳性对照在同一个用例里）。"""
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
    """幂等：收两次只落一次（finally 与错误路径都可能摸到 end，重复收不许把账写两遍）。"""
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x")
    assert r.end(metadata={"n": 1}) is True
    assert r.end(metadata={"n": 2}) is False
    assert len(c.updated) == 1 and c.ended == 1


async def test_7_the_real_turn_reports_under_the_frames_own_trace_id(build_app):
    """判据⑦ 接线（本批的重头）：走**真流路**一轮，`done` 帧里那个 traceId 必须就是递给 SDK 的 id，
    且 root + 两条子 span 全在同一个 id 下。

    前面的判据测的都是桥接件本身 —— 桥接件写对了但**没人调**，账面照样全绿。这不是假想：
    批70 的自签票验签四件就曾在主干上是死代码而 97 条判据全绿（`tests/test_reachability.py` 的由来）。
    所以这条不测形状，只测一件事：`/chat/stream` 真的把这一轮交给了这个关联键。
    🔴 它同时是「同一 traceId 在日志与 UI 两边指同一条链」的**离线那一半**；UI 那一半属甲（要真起 Langfuse）。
    """
    app = build_app(pieces=("你", "好", "，我是 AI 助手"))
    spy = RecordingClient()
    app.state.langfuse = spy                      # 夹具里没有这一格（生产由 lifespan 装配）

    status, headers, body = await open_stream(app)
    assert status == 200, body
    frames = parse_frames(body)
    assert frames[-1][0] == "done", frames
    trace_in_frame = frames[-1][1]["traceId"]     # D68 第 3 条：契约字段不动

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
    """判据⑩（批232 新增）：票根问不到（`PortalUnreachable`）的**降级轮也必须有观测面 root** ——
    此前这一支在 `start_turn`（main.py:692）之前就 return ⇒ 整轮不进 Langfuse
    （批232 Langfuse 甲 判据③ 现场照出的缺口：降级轮的 done.traceId 在 events 表里 count=0）。"""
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


# ————— 批324 甲 · session 归组（propagate_attributes 接线）———————————————————

class _AttrSpy:
    """替身 `propagate_attributes`：记下每次进出的 session_id（⛔ 不发网络）。"""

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
    """判据⑪：给了 session_id ⇒ root 与**每个**子 span 的创建都发生在
    `propagate_attributes(session_id=…)` 里（v4 的归组读的是事件上的属性，只给 root 带就赌实现细节了）。"""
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
    """判据⑫（阳性对照）：不给 session_id ⇒ 一次都不碰 propagate_attributes，观测照常开。"""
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
    """判据⑬：归组件炸了 ⇒ 退回无 session 上报，⛔ 本轮**不许**把 root 一起带没（批79 同族：观测面失败不改对话结果）。"""
    import langfuse

    monkeypatch.setattr(langfuse, "propagate_attributes", _AttrSpy(raises=RuntimeError("boom")))
    c = RecordingClient()
    r = start_turn(c, trace_id=TID, name="chat-turn", input_text="x", session_id="sess-9")
    assert r.alive is True, "接不上归组只该降级到无 session，不该整格关闭"
    assert r.end(metadata={}) is True
    assert len(c.calls) == 1


if __name__ == "__main__":                     # noqa: 只给手工单跑用
    raise SystemExit(pytest.main([__file__, "-q"]))
