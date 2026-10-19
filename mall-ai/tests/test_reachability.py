"""可达性判据：治「写好了没人调」这一类病。

出处：2026-09-29 侧车 in-situ 轮现证 —— 批70 的自签票验签四件在主干上是死代码，
而当时 97 条判据**全绿**（假客户端只测被调到的函数，永远不会问"有人调它吗"）。
⇒ 这条判据不测行为，只测一件事：**从 `app.main` 出发，走 import 图能不能到每一个模块**。

🔴 白名单不是免罪金牌：它要求 `不可达集合 == 白名单键集合` **双向相等** ——
  - 多出一个没登记的死模块 ⇒ 红（新债当场露）；
  - 白名单里的模块被接上线了却没清账 ⇒ 也红（账不能烂在那儿）。
每个键都写清归属批，等于把"这批欠接线"这件事变成机器可读的台账。
"""

from __future__ import annotations

import ast
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent.parent / 'app'

# 未接线的模块 → (归属, 一句话原因)。删条目 = 该模块已接上或已删除，必须同步。
DEBT_ALLOWLIST: dict[str, tuple[str, str]] = {
# 🔴 2026-10-03 批132（乙）清账记录：`app.security.redact` **已接线** ⇒ 从表里删除。
#    路径 = `app.main` → `app.langfuse_report` → `security.redact.redact()`，用在 trace metadata 出门前
#    （判据⑥ 钉的就是这一格：表内凭据键不许顺着 trace 流出去）。
#    ⚠️ **只清了"可达"这一头，另一头仍欠**：那条债的原句是「日志打码——现在 main.py 直接 LOGGER」，
#    即**请求日志侧**至今没走 redact（`docs/security-review.md` 末段「把账号名与手机号纳入
#    @SensitiveField 那套」那笔账还在）。本表是 import 图的二值判定，表达不了"接了一半"⇒
#    删条目 ≠ 那格交付，别把它当"日志脱敏做完了"读。
# 🔴 2026-09-30 清账记录（批73 A3）：`app.state` 与 `app.checkpoint` **已接线** ⇒ 从表里删除。
#    `app.state` 经 `app/agents/cs.py` 的 `MallState` 接进主干；`app.checkpoint` 由 `main.lifespan`
#    用 `open_checkpoint()` 装配、再把 saver 交给 `build_graph(checkpointer=...)`。
#    ⚠️ 删的时候这条判据**当场红过一次**（"已接线却没清账"那一头，报的正是这两枚）—— 与批71 那次同形，
#    机制有效：接上了不清账一样红。
# 🔴 2026-09-29 19:1x 清账记录：批71 第四段把 `app.retrieval.*` 五枚（normalize/fusion/cache/embedding/es_hybrid）
#    经 `service.py` + `/retrieval/search` 接进主干 ⇒ 这五条债已从表里删除。
#    删之前这条判据**当场红过一次**（"接上了没清账也红"那一头），正是它证明机制有效。
# 🔴 2026-10-16 MO-M7c 清账记录（MallOps 线）：`app.db_ops` / `app.ops_rules` / `app.ops_events`
#    三枚**已接线** ⇒ 从表里删除。路径 = `app.main` →（MO-M7c 新增的一行 `include_router(ops_router)`）
#    `app.routes_ops`：主干 import `app.ops_events`（词表自证）；事件源真件懒 import `app.db_ops`
#    ⇒ 再带出 `app.ops_rules`（`db_ops` 顶部 `from app import ops_rules`）。
#    ⚠️ 本条判据**当场红过一次**（"已接线却没清账"那一头，报的正是这三枚）—— 与批71/批73 同形，机制有效。
#    上一轮登记（2026-10-15 MO-M3/M5）的原文已随清账删除。
# 🔴 2026-10-15 MO-M5a 登记（MallOps 线）：`app.ops_state` 是诊断图的状态与输出契约层，现只被
#    `tests/test_ops_diagnosis.py` 引用；诊断图在 M5 后续子批装配、M7 经 routes_ops 接线 ⇒ 登记为"欠接线"。
#    删除条件 = M7 接线之后（接线即删；接线没删/删早都会红，两头都有提醒）。
    'app.ops_state': ('批MO-M5', '诊断图状态与输出契约层：M5 后续子批装配、M7 routes_ops 接线后删'),
# 🔴 2026-10-15 MO-M5b 登记（MallOps 线）：工具层（同上欠接线；真接线在 M5c 图装配与 M5d 作业）。
    'app.tools.ops_tools': ('批MO-M5', '诊断只读工具层（按域分权）：M5c 图装配接线后删'),
# 🔴 2026-10-15 MO-M5c1 登记（MallOps 线）：五域调查员运行时——M5c2 图装配会引用它，但图模块自身
#    也只被 jobs/ 引用 ⇒ 到 M7 routes_ops 接线前整条链仍不在 app.main 的 import 图里 ⇒ 删除条件 = M7。
    'app.agents.ops_investigators': ('批MO-M5', '五域调查 Agent 运行时：M5c2 装配、M7 routes_ops 接线后删'),
# 🔴 2026-10-15 MO-M5c2 登记（MallOps 线）：诊断图装配（同上欠接线；真接线在 M5d 作业与 M7 routes_ops）。
    'app.agents.ops_diagnosis': ('批MO-M5', '诊断图装配（load→coordinate→Send→analyze→plan_draft）：M5d 装配、M7 接线后删'),
# 🔴 2026-10-15 MO-M5d1 登记（MallOps 线）：起草侧注册表读取——现只被 jobs/ops_diagnose 引用（M10 起草链，M7 接线后删）。
    'app.ops_actions': ('批MO-M5', '起草侧动作注册表读取（enabled 白名单）：M5e/M7 接入 app 图后删'),
# 🔴 2026-10-18 MO-M8-D3d 登记（MallOps 线 · M8 实验三）：**实验三专用**「单图工作流臂」
#    （口径 (甲)：确定性采集 + 单次分析）。🔴 与上面五条的**性质不同**：它不是"欠接线"，
#    而是**刻意不接线** —— 该臂只服务 PREREG §2 的拓扑对照实验，⛔ 不许接进 `app.main`
#    （接了就等于把实验臂变成产品第二条诊断路径）。删除条件 = 实验三结案后该臂不再需要（删文件即删本键）。
    'app.agents.ops_single_graph': ('批MO-M8-D3d', '实验三专用单图臂（口径甲）：刻意不接线，结案后随文件删'),
# 🔴 2026-10-19 MO-M12wf-3 登记（MallOps 线 · M12 工作流）：run/step 的**状态机纯逻辑层**。
#    现阶段只被 `tests/test_ops_workflow.py` 引用 —— 落库读写与编排循环（下一子批）才会接线；
#    删除条件 = 编排器接进 `jobs/` 或 `app.main` 之后（接线即删；删早/没删都会红）。
# 🔴 2026-10-19 MO-M12wf-6 更新（MallOps 线）：三枚的 CLI `jobs/ops_workflow`（create/tick/tick-all）**已建**，
#    但**判据图的根不含 `jobs/`**（与 `app.ops_actions` 当年同形：jobs 引用 ≠ 接线）⇒ 三枚维持登记，
#    删除条件改为 = `app.main`/`routes_ops` 一侧接入（HTTP 面或过程入口）之后。首跑已红一次
#    （wf-4 报「新增死代码 app.ops_workflow」）⇒ 机制有效。
    'app.ops_workflow': ('批MO-M12wf-3', '工作流状态机纯逻辑层：jobs CLI 已建、判据图根不含 jobs ⇒ 维持登记，routes 接线后删'),
    'app.ops_workflow_store': ('批MO-M12wf-4', '工作流落库层（列白名单 + 条件写）：routes 接线后删'),
    'app.ops_workflow_runner': ('批MO-M12wf-5', '编排循环（一步一计划 + 执行观察 + 收口）：routes 接线后删'),
}


def _module_graph() -> dict[str, set[str]]:
    mods: dict[str, set[str]] = {}
    for path in sorted(APP_DIR.rglob('*.py')):
        parts = path.relative_to(APP_DIR).with_suffix('').parts
        name = 'app.' + '.'.join(parts)
        edges: set[str] = set()
        for node in ast.walk(ast.parse(path.read_text(encoding='utf-8'))):
            if isinstance(node, ast.ImportFrom) and node.module and node.module.split('.')[0] == 'app':
                edges.add(node.module)
                edges.update(f'{node.module}.{a.name}' for a in node.names)   # from app.x import y（y 可能是子模块）
            elif isinstance(node, ast.Import):
                edges.update(a.name for a in node.names)
        mods[name] = edges
    return mods


def _reachable(mods: dict[str, set[str]], start: str = 'app.main') -> set[str]:
    seen: set[str] = set()
    stack = [start]
    while stack:
        cur = stack.pop()
        if cur in seen or cur not in mods:
            continue
        seen.add(cur)
        for edge in mods[cur]:
            # 逐步上溯补父包：`from app.security.auth import x` 会执行 `app.security` 这个包
            pieces = edge.split('.')
            for i in range(len(pieces), 1, -1):
                ancestor = '.'.join(pieces[:i])
                if ancestor in mods and ancestor not in seen:
                    stack.append(ancestor)
    return seen


def _debt(mods: dict[str, set[str]]) -> set[str]:
    """不可达集合，**扣掉包初始化文件**（`app/__init__.py` 这类在 import 子模块时必然被执行，算它可达）。"""
    reach = _reachable(mods)
    return {m for m in mods if m not in reach and not m.endswith('.__init__') and m != 'app.__init__'}


def test_positive_control_the_walker_actually_resolves_edges():
    """扫描器若恒回"全不可达"，后面那条相等断言会被白名单掩盖成假绿 ⇒ 先证明它能看见边。"""
    mods = _module_graph()
    reach = _reachable(mods)
    for must in ('app.main', 'app.ticket', 'app.security.ai_ticket', 'app.llm', 'app.config', 'app.frames'):
        assert must in reach, f'{must} 本该从 app.main 可达 ⇒ 扫描器或 import 图坏了'


def test_unreachable_modules_are_exactly_the_registered_debt():
    debt = _debt(_module_graph())
    assert debt == set(DEBT_ALLOWLIST), (
        f'新增死代码（未登记）：{sorted(debt - set(DEBT_ALLOWLIST))}；'
        f'已接线却没清账：{sorted(set(DEBT_ALLOWLIST) - debt)}')


def test_every_debt_entry_names_an_owner_batch():
    """白名单不许写"以后再说"——每条必须指到归属批，否则等于没登记。"""
    for module, (owner, reason) in DEBT_ALLOWLIST.items():
        assert owner.startswith('批'), (module, owner)
        assert len(reason) >= 8, (module, reason)


def test_checkpoint_and_state_stay_off_the_import_path_of_the_ticket_flow():
    """反向对照（防"顺手全局 import"把死代码变成活代码来糊这条判据）：
    票校验那条链上不该牵进 LangGraph 状态/快照。"""
    mods = _module_graph()
    for module in ('app.ticket', 'app.security.ai_ticket', 'app.security.auth'):
        assert not ({'app.state', 'app.checkpoint'} & mods[module]), module
