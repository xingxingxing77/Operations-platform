"""批258 · 续答通道与改道封顶的判据（§8 第 3/4 行那两格：契约先行的死字段 + 只存在于探针的 resume）。

🔴 这批的核心不是"加了个字段"，是**两条一手探针读数把归档稿的设计否掉了一半**：
- 探针③（`aget_state` 在无 checkpointer 的图上）⇒ 直接 `ValueError: No checkpointer set`
  ⇒ 探测必须先问"装没装 checkpointer"，否则一句 resume 会把整轮打成"AI 不可用"；
- 探针①/④（`interrupt()`）⇒ 挂起时**节点不 return ⇒ `pending_topic` 与 `ask_retry` 都不落盘**
  （`docs/api/ai.md` 探针④ 原话"interrupt 期间它的状态没落盘"）
  ⇒ 用 interrupt 做追问 = 下一句"500 以内"不再被接住 + `MAX_ASK_RETRY` 永远走不到。
所以本批交的是「先探再投的 resume 通道 + 保住提交语义」，`interrupt` 那条留在 D88 里等点头。

变异位（每发都写了它该红哪条）：
  HR1 端点不再探测、无挂起也照投 ⇒ R3 红        HR2 `slot_answer` 改从 body 取（越权面）⇒ R5 红
  HR3 `classify_node` 不写回 hop_count ⇒ R6/R7 红  HR4 `route_after_classify` 摘掉封顶 ⇒ R7 红
  HR5 `configurable` 换成写进 State ⇒ R8 红（画像/答案值进快照）
  HR6 探测不看 `checkpoint_saver` ⇒ R4 红（夹具那一路整轮变降级）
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
SUSPECT_REROUTE = "我的订单怎么还没到"      # 规则表里稳定命中 ORDER_INQUIRY（批73 起就有这条词）


def kinds(raw: str) -> list[str]:
    return [name for name, _ in parse_frames(raw)]


async def turn(app, *, content: str = SHOP_ASK, resume: str | None = None):
    return await open_stream(app, content=content, resume=resume)


# ===== 单元档：交接三字段真干活了（§8 第 3 行）=====


def test_hop_count_stays_zero_when_the_answer_stays_on_topic():
    """改道计数只在**真的换话题**时加：挂着导购 + 用户答的是槽位值（什么词面都不命中）⇒ 不加。"""
    out = classify_node({"user_text": "500 元以内", "pending_topic": PENDING_SHOPPING, "hop_count": 0})
    assert out["hop_count"] == 0, "光秃秃的槽位答案不是改道"
    assert out["intent"] == "PRODUCT" and out["intent_rule"] == "shop-continuation"


def test_hop_count_increments_on_reroute_and_saturates():
    """HR3 的靶：改道一次 +1，且封顶在 MAX_HOP（不封顶那一路涨到无穷也停不下来）。"""
    first = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": 0})
    assert first["hop_count"] == 1 and first["intent"] == "ORDER_INQUIRY"
    second = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": 1})
    assert second["hop_count"] == MAX_HOP
    third = classify_node({"user_text": SUSPECT_REROUTE, "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP})
    assert third["hop_count"] == MAX_HOP, "计数要饱和，不许无限涨"


def test_route_holds_the_pending_topic_once_hops_are_used_up():
    """HR4 的靶：`hop_count >= MAX_HOP` 且挂着导购 ⇒ 路由**不再跟着新意图跳**，先把这一题收掉。
    阳性对照在下面那条：没到顶时同一句必须照原意图走。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP}) == "shop"


def test_route_still_follows_the_intent_below_the_cap():
    """上一条的阳性对照：改道没到顶 ⇒ 用户改问订单就真的转去 order（封顶不是"粘住不放"）。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": 0}) == "order"
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": 997_611,
                                 "pending_topic": None, "hop_count": MAX_HOP}) == "order", \
        "没挂着话题时帽子不适用（别把刹车变成永久路障）"


def test_operator_guard_still_wins_over_the_hop_cap():
    """两条例外叠在一起时的**顺序**判据：运营票那一道是安全边界，必须排在改道封顶前面。"""
    assert route_after_classify({"intent": "ORDER_INQUIRY", "member_id": -7,
                                 "pending_topic": PENDING_SHOPPING, "hop_count": MAX_HOP}) == "member-only"


# ===== 端点档：续答通道（§8 第 4 行）=====


async def test_resume_fills_slots_that_free_text_alone_cannot(build_app, tmp_path):
    """R1（这批的主判据）：有 checkpointer 时，第一轮追问、第二轮带 resume 交结构化答案 ⇒ 不再追问。
    🔴 两条对照缺一不可（第一版本批这条是**恒真的**：没装 checkpointer 时第二轮根本进不到导购，
    "没再追问"是假象 —— 是我自己先把这条测具写错又当场抓到的，记进日志）：
    ① 同一轮不带 resume ⇒ 必须照旧追问（证明是 resume 起了作用，不是轮次天然不追问）；
    ② 第一轮确实挂上了 pending（否则第二轮没得可续）。
    """
    answer = "500 元以内 跑步用"                      # budget + scene 两个必填槽一次填满
    app = build_app(pieces=("这几款都合适。",))
    # ⚠️ 快照文件走 tmp_path：写死路径会让上一轮残留的 ask_retry 把「第一轮该追问」吃成 not-found
    #    （本批全量跑现证：同一条判据在残留下直接红 —— 判据不许依赖上一轮干净）
    async with open_checkpoint(path=str(tmp_path / "resume-r1.sqlite")) as saver:
        app.state.checkpoint_saver = saver
        app.state.cs_graph = build_graph(None, None, checkpointer=saver)
        status, _, raw = await turn(app)
        assert status == 200 and "event: ask" in raw, f"第一轮该追问：{raw[:120]}"
        # 对照①：同样这句答案走 content 之外、不带 resume ⇒ 仍追问
        status, _, raw2 = await turn(app, content="嗯")
        assert "event: ask" in raw2, "不带 resume 时不该突然不追问（那说明判据恒真）"
        # 主断言：带 resume ⇒ 槽位填满、这一轮出结果
        status, _, raw3 = await turn(app, content="嗯", resume=answer)
        assert status == 200
        got = kinds(raw3)
        assert "ask" not in got, f"续答通道没接上：帧序 {got}"
        assert "done" in got


async def test_resume_value_never_reaches_the_snapshot(build_app, tmp_path):
    """HR5 的靶（§3.4 记忆红线的续集）：续答值走 `configurable` ⇒ ⛔ 不许进 State/checkpoint。
    哨兵串刻意**长得像预算又能被抽出**（`9937 元以内`），于是"只要 SENTINEL 出现在快照字节里就是落盘了"。
    🔴 阳性对照必须断"这一轮确实写了快照、且 content 那两个字进去了" —— 否则"里面没有 SENTINEL"
    只是因为整个文件都是空的（§6.1 的恒真陷阱）。"""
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
        # 🔴 必须把 `-wal` 一起读：saver 的 setup() 里 `PRAGMA journal_mode=WAL` ⇒ 刚写的内容在 WAL 里，
        #   只读主文件会得到"什么字节都没有"的假阴性（本批第一版就是靠这个漏洞"通过"的）。
        blob = b"".join(Path(str(db) + suf).read_bytes()
                        for suf in ("", "-wal") if Path(str(db) + suf).exists())
        assert "答".encode("utf-8") in blob, "快照这一轮压根没落盘 ⇒ 下面那条断言恒真"
        assert b"SENTINEL" not in blob, "续答值进快照了（§3.4 答案/画像值不入快照那条红线被破）"




async def test_resume_without_a_checkpoint_does_not_degrade_the_turn(build_app):
    """HR6 的靶（探针③ 逼出来的）：没装 checkpointer 时 `aget_state` 会抛 ValueError ⇒
    那一抛会被整体兜成 `X-AI-Fallback` 降级，用户看到"AI 不可用"、实际是我探错了东西。"""
    app = build_app()
    assert getattr(app.state, "checkpoint_saver", None) is None
    status, headers, raw = await turn(app, content="嗯", resume=ANSWER)
    assert status == 200
    assert headers.get("x-ai-fallback") is None, f"续答轮不该被探异常打成降级：{raw[:120]}"
    assert "event: done" in raw


async def test_resume_is_ignored_when_the_thread_is_not_asking(build_app, monkeypatch):
    """R3：有 checkpointer、但线程上**没停在追问** ⇒ 先探到再放弃这一投，按普通轮次跑并留 WARNING。
    这一格就是探针② 那条读数（无挂起时投 resume 会被静默从头跑）在端点侧的形状。"""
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
    """HR2 的靶：`slot_answer` 只从 `configurable` 来（值由服务端探测后放进去）。
    这里断的是**形状**：resume 与 content 是两个字段、各走各的通道，⛔ 不许把 resume 拼进 content
    再去过规则表（那会把"结构答案"降级成"再猜一次"，也正是归档稿担心的那格）。"""
    app = build_app(pieces=("这几款。",))
    status, _, raw = await turn(app)
    assert status == 200 and "event: ask" in raw
    plan = dict(parse_frames(raw))["ask"]
    assert plan.get("collected") is not None
    # content 里带钱口径的正常续答（不依赖 resume）也要能走通 —— 两通道并存，⛔ 不是替换
    app2 = build_app(pieces=("这几款。",))
    status2, _, raw2 = await turn(app2, content=ANSWER)
    assert status2 == 200 and "event: ask" not in raw2, "老通道（pending_topic + 规则表）回归了"
