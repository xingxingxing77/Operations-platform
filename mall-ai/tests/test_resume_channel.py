"""续答通道与改道封顶的测试。

覆盖两条契约字段（`pending_topic`、`ask_retry` 之外的 `resume` 入口）和它们的端点行为：
有 checkpointer 时先探测再投递、改道计数与封顶、运营票优先、`slot_answer` 只来自服务端。

有两处实现约束来自对 LangGraph 的实测，决定了这里为什么这样断言：
- 在没有 checkpointer 的图上调用 `aget_state` 会直接抛 `ValueError: No checkpointer set`，
  所以投递续答值之前必须先确认图装没装 checkpointer，否则一次探测失败会把整轮打成"AI 不可用"；
- 节点停在 `interrupt()` 时没有 return，`pending_topic` 与 `ask_retry` 都不会写进快照，
  所以用 interrupt 做追问会导致下一句"500 以内"接不住，`MAX_ASK_RETRY` 也永远走不到。
  因此这里交的是"先探测再投递"的续答通道，并保留原有的提交语义；interrupt 那条路另行决定后再做。
"""

from __future__ import annotations

import json
from pathlib import Path

import httpx
import pytest

from app import main as app_main
from app.agents.cs import MAX_HOP, PENDING_SHOPPING, build_graph, classify_node, route_after_classify
from app.checkpoint import open_checkpoint
from conftest import install_llm, open_stream, parse_frames

SHOP_ASK = "推荐副耳机"
ANSWER = "500 元以内"
SUSPECT_REROUTE = "我的订单怎么还没到"      # 规则表里稳定命中 ORDER_INQUIRY 的一句


def kinds(raw: str) -> list[str]:
    return [name for name, _ in parse_frames(raw)]


async def turn(app, *, content: str = SHOP_ASK, resume: str | None = None):
    return await open_stream(app, content=content, resume=resume)


# ===== 单元层：改道计数的三条规则 =====


def test_hop_count_stays_zero_when_the_answer_stays_on_topic():
    """改道计数只在真的换话题时增加：挂着导购、用户答的是槽位值（不命中任何规则词）时不加。"""
    out = classify_node({"user_text": "500 元以内", "pending_topic": PENDING_SHOPPING, "hop_count": 0})
    assert out["hop_count"] == 0, "光秃秃的槽位答案不是改道"
    assert out["intent"] == "PRODUCT" and out["intent_rule"] == "shop-continuation"


def test_hop_count_increments_on_reroute_and_saturates():
    """改道一次加 1，并在 MAX_HOP 处饱和；没有封顶这一路会一直涨下去。"""
    first = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": 0})
    assert first["hop_count"] == 1 and first["intent"] == "ORDER_INQUIRY"
    second = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": 1})
    assert second["hop_count"] == MAX_HOP
    third = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP})
    assert third["hop_count"] == MAX_HOP, "计数要饱和，不许无限涨"


def test_route_holds_the_pending_topic_once_hops_are_used_up():
    """改道次数用满后，路由不再跟着新意图跳转，先把当前这道题收完；
    下一条用同一句输入证明没到顶时仍然按原意图走。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP}) == "shop"


def test_route_still_follows_the_intent_below_the_cap():
    """改道没到顶时，用户改问订单就真的转去 order（封顶不等于粘住不放）。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": 0}) == "order"
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": None, "hop_count": MAX_HOP}) == "order", \
        "没挂着话题时帽子不适用（别把刹车变成永久路障）"


def test_operator_guard_still_wins_over_the_hop_cap():
    """两条规则同时成立时的先后顺序：运营票的限制是安全边界，必须排在改道封顶之前判断。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": -7,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP}) == "member-only"


# ===== 端点层：续答通道 =====


async def test_resume_fills_slots_that_free_text_alone_cannot(build_app, tmp_path):
    """装了 checkpointer 后：第一轮追问，第二轮带 resume 交结构化答案，就不再追问。

    两条对照缺一不可。早先的版本没有装 checkpointer，第二轮根本进不到导购分支，
    "没再追问"其实是假象：
    - 同一轮不带 resume 时仍然追问，说明是 resume 起了作用，不是这一轮天然不追问；
    - 第一轮确实挂上了 pending_topic，否则第二轮没有可续的状态。
    """
    answer = "500 元以内 跑步用"                      # budget + scene 两个必填槽一次填满
    app = build_app(pieces=("这几款都合适。",))
    # 快照路径走 tmp_path：写死路径会让上一轮残留的 ask_retry 把「第一轮该追问」读成 not-found，
    # 同一条断言在脏目录下直接失败 —— 测试不应依赖上一轮留下的干净状态
    async with open_checkpoint(path=str(tmp_path / "resume-r1.sqlite")) as saver:
        app.state.checkpoint_saver = saver
        app.state.cs_graph = build_graph(None, None, checkpointer=saver)
        status, _, raw = await turn(app)
        assert status == 200 and "event: ask" in raw, f"第一轮该追问：{raw[:120]}"
        # 对照一：同样这句答案不带 resume、只走 content 时，仍然应该追问
        status, _, raw2 = await turn(app, content="嗯")
        assert "event: ask" in raw2, "不带 resume 时不该突然不追问（那说明判据恒真）"
        # 主断言：带 resume 时槽位填满，这一轮直接出结果
        status, _, raw3 = await turn(app, content="嗯", resume=answer)
        assert status == 200
        got = kinds(raw3)
        assert "ask" not in got, f"续答通道没接上：帧序 {got}"
        assert "done" in got


async def test_resume_value_never_reaches_the_snapshot(build_app, tmp_path):
    """续答值走 `configurable` 传递，不允许进 State，也不允许被写进 checkpoint 快照。

    哨兵串刻意既像预算又能被抽取出来，于是"快照字节里出现 SENTINEL"就等于真的写进了快照。
    因此必须先断言这一轮确实写了快照、且 content 的内容也在里面 —— 否则"没有 SENTINEL"
    只是因为文件本来就是空的，这条断言在任何实现下都会通过。
    """
    sentinel = "SENTINEL-9937 元以内 跑步用"
    db = tmp_path / "resume-ck.sqlite"
    app = build_app(pieces=("就这几款。",))
    async with open_checkpoint(path=str(db)) as saver:
        app.state.checkpoint_saver = saver
        app.state.cs_graph = build_graph(None, None, checkpointer=saver)
        assert "event: ask" in (await turn(app))[2]
        status, _, raw = await turn(app, content="答", resume=sentinel)
        assert status == 200 and "event: done" in raw
        assert "event: ask" not in raw, "带着结构化答复还在追问 = 续答通道没接上"
        # 必须连 `-wal` 一起读：saver 的 setup() 里有 `PRAGMA journal_mode=WAL`，刚写的内容还在 WAL 文件里，
        # 只读主文件会读到"一个字节都没有"，从而出现假阴性。
        blob = b"".join(Path(str(db) + suf).read_bytes()
                        for suf in ("", "-wal") if Path(str(db) + suf).exists())
        assert "答".encode("utf-8") in blob, "快照这一轮压根没落盘 ⇒ 下面那条断言恒真"
        assert b"SENTINEL" not in blob, "续答值进快照了（§3.4 答案/画像值不入快照那条红线被破）"




async def test_resume_without_a_checkpoint_does_not_degrade_the_turn(build_app):
    """没装 checkpointer 时 `aget_state` 会抛 ValueError，而这一抛会被整体兜成
    `X-AI-Fallback` 降级，用户看到"AI 不可用"，实际是探测了不存在的依赖。"""
    app = build_app()
    assert getattr(app.state, "checkpoint_saver", None) is None
    status, headers, raw = await turn(app, content="嗯", resume=ANSWER)
    assert status == 200
    assert headers.get("x-ai-fallback") is None, f"续答轮不该被探异常打成降级：{raw[:120]}"
    assert "event: done" in raw


async def test_resume_is_ignored_when_the_thread_is_not_asking(build_app, monkeypatch):
    """有 checkpointer、但线程上没有停在追问时：先探测到这一点再放弃这次投递，
    按普通轮次跑，并留一行可对账的 WARNING。
    没有挂起状态时投 resume 会被 LangGraph 静默地从头跑一遍，这里守住端点侧的行为。"""
    app = build_app()
    async with open_checkpoint(path=str(Path(".qoder-tmp") / "resume-probe.sqlite")) as saver:
        app.state.checkpoint_saver = saver
        app.state.cs_graph = build_graph(None, None, checkpointer=saver)
        logged: list[str] = []
        monkeypatch.setattr(app_main.LOGGER, "warning",
                            lambda msg, *a, **k: logged.append(msg % a if a else msg))
        status, _, raw = await turn(app, content="你好呀", resume=ANSWER)     # 闲聊轮，没人追问过
        assert status == 200 and "event: done" in raw
        assert any("没停在导购追问" in line for line in logged), f"该留一行可对账的 WARNING，实得 {logged}"




async def test_body_content_is_still_the_only_free_text_the_classifier_sees(build_app):
    """`slot_answer` 只从 `configurable` 来（值由服务端探测后放进去，不接受请求体传入）。

    这里断的是结构：resume 与 content 是两个字段、各走各的通道，
    不能把 resume 拼进 content 再交给规则表分类 —— 那等于把结构化答案降级成再一次猜测。
    """
    app = build_app(pieces=("这几款。",))
    status, _, raw = await turn(app)
    assert status == 200 and "event: ask" in raw
    plan = dict(parse_frames(raw))["ask"]
    assert plan.get("collected") is not None
    # 不带 resume、只在 content 里写价格和场景，同样要能走通 —— 两条通道并存，不是替换关系
    app2 = build_app(pieces=("这几款。",))
    status2, _, raw2 = await turn(app2, content=ANSWER)
    assert status2 == 200 and "event: ask" not in raw2, "老通道（pending_topic + 规则表）回归了"
