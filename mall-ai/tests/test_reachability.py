"""可达性检查：防止"代码写好了却没人接线"这一类腐化。

背景：曾有几枚票据校验模块并入主干后没有任何生产代码导入它们，而当时全部测试照常通过——
只直接调用函数的用例永远不会问"生产里有人用它吗"。所以本文件不测行为，只测一件事：
从 `app.main` 出发，沿 import 图能否到达 app/ 下的每一个模块。

白名单不是免罪金牌：它要求"不可达模块集合"与"白名单键集合"双向严格相等——
- 多出一枚未登记的死模块即失败，新欠账当场暴露；
- 白名单里的模块已接上线却没删条目也失败，账不许烂在那里。
每个键都写清归属与原因，把"欠接线"变成机器可读的声明。
"""

from __future__ import annotations

import ast
from pathlib import Path

APP_DIR = Path(__file__).resolve().parent.parent / 'app'

# 未接线的模块 → (归属, 一句话原因)。删条目 = 该模块已接上或已删除，必须同步。
DEBT_ALLOWLIST: dict[str, tuple[str, str]] = {
# 已接线记录（2026-10-03）：`app.security.redact` 已接进主干 ⇒ 条目从表里删除。
#    路径 = `app.main` → `app.langfuse_report` → `security.redact.redact()`，在 trace metadata
#    发出前打码，防止表内凭据键顺着 trace 流出去。
#    注意只完成了"可达"这一半：请求日志侧至今没走 redact，账号名与手机号的 @SensitiveField
#    脱敏仍未落地。本表是 import 图上的二值判定，表达不了"接了一半"，删条目不等于日志脱敏做完了。
# 已接线记录（2026-09-30）：`app.state` 与 `app.checkpoint` 已接进主干 ⇒ 条目从表里删除。
#    `app.state` 经 `app/agents/cs.py` 的 `MallState` 接入主干；`app.checkpoint` 由 `main.lifespan`
#    用 `open_checkpoint()` 装配、再把 saver 交给 `build_graph(checkpointer=...)`。
# 已接线记录（2026-09-29）：`app.retrieval.*` 五枚模块（normalize/fusion/cache/embedding/es_hybrid）
#    经 `service.py` 与 `/retrieval/search` 接进主干 ⇒ 对应欠账条目已从表里删除。
# 已接线记录（2026-10-16，MallOps 线）：`app.db_ops` / `app.ops_rules` / `app.ops_events`
#    三枚已接进主干 ⇒ 条目从表里删除。路径 = `app.main` →（新增的一行 `include_router(ops_router)`）
#    `app.routes_ops`：路由模块 import `app.ops_events`；事件源真件懒 import `app.db_ops`，
#    再由 `db_ops` 顶部的 `from app import ops_rules` 带出 `app.ops_rules`。
# 登记（2026-10-15，MallOps 线）：`app.ops_state` 是诊断图的状态与输出契约层，目前只被
#    `tests/test_ops_diagnosis.py` 引用；诊断图的装配与 HTTP 接线排在后续阶段 ⇒ 登记为"欠接线"。
#    删除条件 = 接线完成之后（接上没删、或提前删除，这条检查都会失败）。
    'app.ops_state': ('批MO-M5', '诊断图状态与输出契约层：M5 后续子批装配、M7 routes_ops 接线后删'),
# 登记（2026-10-15，MallOps 线）：诊断只读工具层（按域分权），同样欠接线；接线随图装配与作业完成。
    'app.tools.ops_tools': ('批MO-M5', '诊断只读工具层（按域分权）：M5c 图装配接线后删'),
# 登记（2026-12-11，A-P4）：数据通路登记表由 `app.tools.ops_tools` 在模块顶部引用；
#    工具层本身仍是欠接线（上一行），所以本模块随它一起等待接线，不单独接进 app.main。
    'app.data_paths': ('批A-P4', '数据通路登记表：随 app.tools.ops_tools 欠接线，工具层接线后一并删'),
# 登记（2026-10-15，MallOps 线）：五域调查员运行时——图装配会引用它，但图模块自身目前也只被
#    jobs/ 引用，因此在 routes_ops 接线之前，整条链都不在 app.main 的 import 图里。删除条件 = 接线完成。
    'app.agents.ops_investigators': ('批MO-M5', '五域调查 Agent 运行时：M5c2 装配、M7 routes_ops 接线后删'),
# 登记（2026-10-15，MallOps 线）：诊断图装配（load→coordinate→Send→analyze→plan_draft），
#    同上欠接线；随作业装配与 routes_ops 接线一起进入 import 图。
    'app.agents.ops_diagnosis': ('批MO-M5', '诊断图装配（load→coordinate→Send→analyze→plan_draft）：M5d 装配、M7 接线后删'),
# 登记（2026-12-30，AG-P3）：通用调查员有界循环与确定性校验节点——只由诊断图（上面这枚）引用，
#    随诊断接线一起进图；接线完成后与 ops_diagnosis 一并删。
    'app.agents.ops_task_loop': ('批AG-P3', '通用调查员有界循环：只由 ops_investigators/ops_diagnosis 引用，随诊断接线后删'),
    'app.agents.ops_verify': ('批AG-P3', '确定性校验节点：只由 ops_diagnosis 引用，随诊断接线后删'),
# 登记（2026-11-02，MallOps P3）：按域证据采集计划由诊断图/单图臂共用；
#    它只经上面两枚诊断模块被引用，因此随诊断接线一起进图。
    'app.ops_evidence_plan': ('批MO-M5', '按域证据采集计划（单图臂/多 Agent 补采共用）：随诊断图接线后删'),
# 登记（2026-11-02，MallOps P2）：系统提示词正文外置到这个模块，由诊断图/调查员加载；
#    同样随诊断接线进图（不是独立能力）。
    'app.prompts.ops': ('批MO-M5', '系统提示词资源加载器：随诊断图接线后删'),
# 登记（2026-11-20，P2-2）：计划定稿前的确定性校验只被诊断图引用；诊断图本身仍是欠接线
#    （只由 jobs/ 装配），因此本模块随它一起等待接线，接线完成后两键同时删。
    'app.ops_plan_validator': ('批P2-2', '诊断计划终局校验：只由诊断图引用，随诊断图接线后删'),
# 登记（2026-10-18，MallOps 线）：实验专用的「单图工作流臂」（确定性采集 + 单次分析）。
#    与上面几条性质不同：它不是"欠接线"，而是刻意不接线——该臂只服务离线的诊断拓扑对照实验，
#    不许导入 `app.main`，否则实验臂会变成产品的第二条诊断路径。
#    删除条件 = 实验结案后该臂不再需要（删文件即删本键）。
    'app.agents.ops_single_graph': ('批MO-M8-D3d', '实验三专用单图臂（口径甲）：刻意不接线，结案后随文件删'),
# 登记（2026-10-24，补课线 L1f）：中间件只读观察器由离线作业 `jobs/ops_observe.py` 消费；
#    采集不应挂在 HTTP 服务进程里（否则任何请求都能触发外部只读探测），因此**刻意**不进 app.main 图。
#    删除条件 = 采集若改为服务内定时任务（届时应由 main/lifespan 装配）。
    'app.ops_observe': ('批L1f', '中间件只读观察器：刻意只由离线作业消费，不进 HTTP 进程'),
# 登记（2026-10-24，补课线 L4c）：独立健康巡检与心跳判定由 `jobs/ops_health.py` 与三个作业消费；
#    HTTP 进程不自己巡检自己（否则"服务死了没人报警"）。删除条件 = 改由外部部署监控装配进 main。
    'app.ops_health': ('批L4c', '独立健康巡检：只由离线巡检/作业消费，不进 HTTP 进程'),
# 登记（2026-11-21，P3-2）：告警发件箱存储只由离线分发器 `jobs/ops_alert_dispatcher.py` 消费；
#    分发属执行面（webhook 出站 + 退避记账），不挂 HTTP 进程（否则任何请求都能触发外发）。
#    删除条件 = 分发改由服务内定时任务装配进 main（届时与 ops_observe 同一批处理）。
    'app.ops_alert_outbox': ('批P3-2', '告警发件箱存储：刻意只由离线分发器消费，不进 HTTP 进程'),
# 登记（2026-11-23，P5-1）：trace span 派生纯函数层当前只被离线派生作业 `jobs/ops_trace_build.py`
#    与测试消费（派生属计算面，不挂 HTTP 进程）；P5-2 waterfall API 接进 routes_ops 后删本键。
    'app.ops_trace': ('批P5-1', 'trace span 派生纯函数：离线派生作业消费，waterfall API 接线后删'),
# 已接线记录（2026-12-18，MallOps 质量账本只读接口）：`app.ops_quality` 已由
#    `app.routes_ops` 的 `GET /ops/quality/ledger` 消费 ⇒ 条目从表里删除（离线 CLI 照旧复用同一聚合模块）。
# 登记（2026-12-09，C-P3）：指标窗口计算由离线检测作业 `jobs/ops_detect.py` 消费；
#    它读快照并产生事件，属于检测执行面，不挂 HTTP 进程。
    'app.ops_metric_rules': ('批C-P3', '指标窗口差分与守卫：随检测作业消费，不进 HTTP 进程'),
# 登记（2026-10-24，补课线 L2b）：进程内共享模型调用并发闸由 `jobs/ops_diagnose.py` 与
#    `jobs/ops_worker.py` 消费；并发闸属于诊断执行面，不挂在 HTTP 服务进程里。
#    删除条件 = 若服务进程内也要跑诊断（届时应由 main/lifespan 装配同一枚闸）。
    'app.ops_concurrency': ('批L2b', '进程内共享模型调用并发闸：只由诊断作业/worker 消费，不进 HTTP 进程'),
# 已接线记录（2026-10-19，MallOps 线 · 工作流 HTTP 三个接口）：四枚模块已接进主干 ⇒ 条目从表里删除。
#    路径 = `app.main` → `app.routes_ops` → 新增的三个工作流接口：
#    路由的场景校验 `from app import ops_workflow` 带出 `app.ops_workflow`；
#    场景门 `_DbWorkflowGateway` 的 create/tick 分别 import `app.ops_workflow_store` 与
#    `app.ops_workflow_runner`（DSN/口令缺失即报错不静默，读写走 ops_reader/ops_writer）。
#    第四枚 `app.ops_actions` 是连带接入（不是路由直接 import）：runner 顶部
#    `from app import db_ops, ops_actions` 读注册表契约，它随 runner 一起进图，
#    其原有的欠接线登记条件就此满足——不能因为"不是本处直接接的"就把它留在表里
#    （留着会触发"已接线却没删条目"那一头的失败）。
#    注意只清了"可达"这一头：工作流接口的测试（tests/test_ops_workflow_routes.py）与
#    契约定义（docs/api/ops-api.yaml 的三个 path）是另行交付的，别把本表当"交付清单"读。
# 登记（2026-11-08，剔除对话链）：`app.problem_ledger` 的唯一生产写入方是对话链
#    （main.chat_stream 的 7 个 record 点），链剔除后暂无生产消费方。账本按决策保留：
#    它是"AI 侧问题留档"的通用设施，接回（新能力挂 record）或删除后同步删本键。
    'app.problem_ledger': ('批剔除对话链', '问题账本：唯一写入方（对话链）已剔除，设施保留待接回或删除'),
# 登记（2026-11-08，剔除对话链）：`app.security.redact` 原经 main→langfuse_report 可达；
#    langfuse 上报随链剔除后，唯一 import 方只剩 problem_ledger（同上暂离 import 图）。
#    脱敏逻辑仍被单元测试与审计要求消费，随 problem_ledger 一并保留。
    'app.security.redact': ('批剔除对话链', '出站载荷脱敏：随 problem_ledger 暂离 import 图，保留待接回'),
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
    """先证明扫描器真的能解析出边：若它恒回"全不可达"，白名单会把随后的相等断言掩盖成假通过。"""
    mods = _module_graph()
    reach = _reachable(mods)
    for must in ('app.main', 'app.ticket', 'app.security.ai_ticket', 'app.llm', 'app.config', 'app.insight'):
        assert must in reach, f'{must} 本该从 app.main 可达 ⇒ 扫描器或 import 图坏了'


def test_unreachable_modules_are_exactly_the_registered_debt():
    debt = _debt(_module_graph())
    assert debt == set(DEBT_ALLOWLIST), (
        f'新增死代码（未登记）：{sorted(debt - set(DEBT_ALLOWLIST))}；'
        f'已接线却没清账：{sorted(set(DEBT_ALLOWLIST) - debt)}')


def test_every_debt_entry_names_an_owner_batch():
    """白名单不许写"以后再说"：每条必须给出归属（断言要求以"批"开头的归属串）和至少一句话的原因，
    否则等于没登记。"""
    for module, (owner, reason) in DEBT_ALLOWLIST.items():
        assert owner.startswith('批'), (module, owner)
        assert len(reason) >= 8, (module, reason)


def test_checkpoint_and_state_stay_off_the_import_path_of_the_ticket_flow():
    """反向约束（防止有人"顺手全局 import"把死代码变成可达、绕过这条检查）：
    票据校验那条链上不该牵进 LangGraph 状态/快照模块。"""
    mods = _module_graph()
    for module in ('app.ticket', 'app.security.ai_ticket', 'app.security.auth'):
        assert not ({'app.state', 'app.checkpoint'} & mods[module]), module
