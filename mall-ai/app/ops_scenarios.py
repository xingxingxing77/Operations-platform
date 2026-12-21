# -*- coding: utf-8 -*-
"""L3 事件类型 → 场景 → 必派域/假设 的版本化注册表。

为什么要有这一层：检测器落库的是 `ops_incident.type`（例如 `PAY_ORDER_MISMATCH`），
而诊断图此前只认识一个写死的「场景 A + H1~H5」。于是：
- 支付关闭、库存偏差、售后纠纷等事件都被塞进 A 场景的五条假设里；
- 未知类型没有显式出口，模型会拿"类型前缀相近"的场景凑假设；
- 评测替身与生产提示词各有一份假设，版本漂移无人能查。

本模块把「类型 → 场景 → 必派域 / 允许扩派域 / 假设 / 必需证据 / 禁动作 / 场景正白名单」做成**同一份代码注册表**，
生产提示词、派单校验、评测与读面都从这里取；`registry_version` + 摘要绑定到 start 时的 run。

三条硬口径（`plan1/补课线/L3-意图识别与场景注册表.md` §4~§6）：
1. 未知类型返回显式 `unknown` 与原因，⛔ 回退到 A 场景，⛔ 拿标题/前缀猜场景。
2. 别名只能指向同一规范场景（E2 → A6），保留来源别名，⛔ 登记成第二个冲突场景。
3. 必派域 = 注册表给出的最小集；模型只能在「必派 ∪ 允许扩派」内派单；未知场景不派模型调查任务。
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from typing import Iterable, Mapping

SCHEMA_VERSION = "v1"
REGISTRY_VERSION = "2026-12-15.1"

ALL_DOMAINS: tuple[str, ...] = ("A", "B", "C", "D", "E")
DOMAIN_NAMES: dict[str, str] = {
    "A": "订单", "B": "支付", "C": "库存", "D": "售后", "E": "消息",
}

RESOLVED = "resolved"
UNKNOWN = "unknown"
CONFLICT = "conflict"
REGISTRY_UNAVAILABLE = "registry_unavailable"

REVIEW_APPROVED = "approved"
REVIEW_DRAFT = "draft"


@dataclass(frozen=True)
class EvidenceRequirement:
    """一条必需证据（不是"建议查一下"，缺失要写进 missing_evidence）。"""

    kind: str
    source: str
    query_window: str
    correlation_keys: tuple[str, ...]
    freshness: str
    required_for: tuple[str, ...]
    absence_policy: str


@dataclass(frozen=True)
class HypothesisSpec:
    """一条可解释假设；ID 稳定，不等于根因类别，也不等于确诊结果。"""

    hypothesis_id: str
    domain: str
    statement: str
    supporting_evidence: tuple[str, ...]
    refuting_evidence: tuple[str, ...]
    required_evidence: tuple[str, ...]
    applicable_conditions: tuple[str, ...]
    confounders: tuple[str, ...]
    source_refs: tuple[str, ...]


_AUTO_RULE_OPS = ("lt", "le", "gt", "ge", "eq", "ne")


@dataclass(frozen=True)
class AutoEvidenceRule:
    """一条证据驱动的确定性补判规则。

    - `state="supported"`（默认）：只补 unknown，不覆盖模型已给的 supported/refuted；
    - `state="refuted"`：命中时把 unknown/supported 改成 refuted（确定性反证），
      用于“通道明确返回未付款/交易刚创建 ⇒ 回调丢失不成立”这类可一票否决的事实。

    语义：证据账行 payload.data/facts（字典或字典列表）里存在条目，其 `fact_key` 的值
    与 `value` 按 `op` 比较成立 ⇒ 把该证据 id 绑进对应证据列表并写 `why`。
    数值用 `_AUTO_RULE_OPS` 全集；字符串只允许 `eq`/`ne`（枚举事实）。算子是封闭小集合，
    ⛔ 数据里放代码/eval——新场景复用算子集即可，零图码改动；确需新算子才动引擎。
    """

    hypothesis_id: str
    fact_key: str
    op: str
    value: float | str
    why: str
    #: 交叉比对（可选）：与另一条证据里的 other_fact_key 做 |a-b| op value；
    #: 只用于同一场景需要两条证据相减的确定性判断（如支付金额 vs 通道金额）。
    other_fact_key: str | None = None
    #: supported（补 unknown）| refuted（确定性反证；可覆盖 unknown/supported）
    state: str = "supported"
    #: supported 规则命中时是否连 refuted 一起翻成 supported（默认 False = 尊重模型的反面裁决）。
    #: 只配在「判别事实一票确立」的场景主假设上（如 PAID_ORDER_CLOSED 的 status=4）：
    #: 2026-11-09 云端真模型现证，模型会拿「事件缺失」当 refuted 理由把主假设翻掉，而判别事实
    #: 已直接在场——事实一票确立时反面裁决不获保留。⛔ 滥用会杀掉模型有理有据的反驳。
    override_refuted: bool = False
    #: 可选：incident.title 必须包含其中任一子串才生效（给“重复回调/幂等”这类标题可辨的故障用）
    incident_title_contains: tuple[str, ...] = ()


@dataclass(frozen=True)
class ForceUnknownRule:
    """场景级无条件存疑规则：命中的假设终态一律拉回 unknown（supported/refuted 都覆盖）。

    与 `strict_hypotheses` 的区别：strict 只在「缺注册表必需证据种类」时把 supported 降级，
    有证据引用的 supported 不动；本规则是**场景口径的终态裁决**——该场景声明"这些假设的
    读数在本案无权威性（缺权威通道/是伴生读数/属并存解释），无论模型引了什么证据，
    诊断终态都必须存疑"。来源是评测判据 allow_unknown 的对称语义：题库把这些假设留作
    存疑，生产装置在场景注册表里声明同一条口径（单一真值源，⛔ 两处各写一份）。

    - `incident_title_contains` 可选：标题含其中任一子串才生效。同一场景 spec 下两个
      故障族共用假设集但 allow 口径不同时用它区分（如 A6 超时族 vs E2 取消消息族）。
    - 执行顺序：在 auto_rules 与证据闸降级**之后**（终态优先级最高），只改 state 与 why，
      ⛔ 不增删假设、不动其它假设的证据引用。
    """

    hypothesis_id: str
    why: str
    incident_title_contains: tuple[str, ...] = ()


@dataclass(frozen=True)
class ScenarioSpec:
    """一个规范场景。`emitted_types` 是检测器真实会写进 `ops_incident.type` 的字面量。"""

    scenario_id: str
    emitted_types: tuple[str, ...]
    rule_refs: tuple[str, ...]
    aliases: tuple[str, ...]
    required_domains: tuple[str, ...]
    allowed_expansion_domains: tuple[str, ...]
    hypothesis_ids: tuple[str, ...]
    evidence_requirements: tuple[EvidenceRequirement, ...]
    planning_constraints: tuple[str, ...]
    forbidden_action_refs: tuple[str, ...]
    unknown_policy: str
    business_evidence_refs: tuple[str, ...]
    review_status: str = REVIEW_APPROVED
    schema_version: str = SCHEMA_VERSION
    registry_version: str = REGISTRY_VERSION
    guidance: str = ""   # 场景级判定指引（进分析师提示词；空串 = 无指引）
    auto_rules: tuple[AutoEvidenceRule, ...] = ()   # 证据补判规则（确定性，非模型裁决）
    force_unknown_rules: tuple[ForceUnknownRule, ...] = ()   # 场景口径的无条件存疑（终态裁决，见类注释）
    #: 必须拿到注册表 required_evidence 全部种类才允许 supported 的假设（缺证据降 unknown）；
    #: 只给“结论本身要求某条外部读数”的假设用（如 H1 要求通道查单成功），⛔ 不要全场景一刀切。
    strict_hypotheses: tuple[str, ...] = ()
    #: 支持的假设 → 确定性修复动作（只在场景所有样本都期望同一动作、且动作 enabled 时填）
    repair_action_by_hypothesis: tuple[tuple[str, str], ...] = ()
    #: 带标题条件的动作映射：(假设 id, 动作, 标题必须包含的任一子串)
    title_gated_repair_actions: tuple[tuple[str, str, tuple[str, ...]], ...] = ()
    #: 场景正白名单：分析师/规划师只能从这里选动作（与全局 enabled 白名单取交集，再减禁动作）。
    #: 空 = 本场景只诊断、不自动起草修复；修复走人工建计划口（P1-1）。
    planner_action_refs: tuple[str, ...] = ()


@dataclass(frozen=True)
class ScenarioResolution:
    """一次类型解析的结果：四种 status 互相不可合并。"""

    raw_type: str | None
    canonical_type: str | None
    scenario_id: str | None
    registry_version: str
    status: str
    reason: str
    matched_rule_refs: tuple[str, ...] = ()
    required_domains: tuple[str, ...] = ()
    allowed_expansion_domains: tuple[str, ...] = ()
    hypothesis_ids: tuple[str, ...] = ()
    needs_human: bool = False

    @property
    def resolved(self) -> bool:
        return self.status == RESOLVED


# ---------------------------------------------------------------------------
# 假设目录（跨场景共享；同一 ID 只有一条陈述）
# ---------------------------------------------------------------------------

def _hyp(hid: str, domain: str, statement: str, support: Iterable[str],
         refute: Iterable[str], required: Iterable[str], conditions: Iterable[str],
         confounders: Iterable[str], refs: Iterable[str]) -> HypothesisSpec:
    return HypothesisSpec(hypothesis_id=hid, domain=domain, statement=statement,
                          supporting_evidence=tuple(support), refuting_evidence=tuple(refute),
                          required_evidence=tuple(required), applicable_conditions=tuple(conditions),
                          confounders=tuple(confounders), source_refs=tuple(refs))


HYPOTHESES: tuple[HypothesisSpec, ...] = (
    _hyp("H1", "E", "支付宝回调未送达（通知丢失）：通道已成功、本地无任何支付痕迹。",
         ("通道查单 SUCCESS + 本地仍待支付且无支付痕迹",), ("本地已有 pay.callback.received 事实",),
         ("payment_facts", "trade_events", "active_pay_query"), ("订单待付款且已超支付窗口",),
         ("通道延迟到账",), ("原动作矩阵 08 A-1",)),
    _hyp("H2", "E", "回调到达但被验签/字段核对拒绝。",
         ("trade_events 有 pay.callback.rejected（stage=sign/verdict）",), ("回调事实为 received 且已入账",),
         ("trade_events", "ops_message_attempt"), ("存在回调记录",),
         ("通知重放导致末条为拒绝",), ("原动作矩阵 08 A-1", "原接口契约 04 §A5")),
    _hyp("H3", "A", "回调处理事务回滚（库存守卫等异常）。",
         ("订单仍待付 + 库存锁定仍在 + 有失败尝试证据",), ("订单已支付且库存实扣完成",),
         ("stock_snapshot", "payment_facts"), ("曾进入入账流程",),
         ("人工改过库存",), ("OmsPortalOrderServiceImpl.deductSkuStockForPayment",)),
    _hyp("H4", "B", "金额不一致被拒更新。",
         ("通道查单金额 ≠ 订单应付金额",), ("通道金额与订单金额逐分相等",),
         ("payment_facts", "active_pay_query"), ("通道有成功回执",),
         ("币种/精度差异",), ("AlipayServiceImpl.query",)),
    _hyp("H5", "A", "订单状态被并发流程覆盖/回拨。",
         ("operate_history 出现异常状态轨迹",), ("操作历史与本单状态一致",),
         ("order_history",), ("同一订单有并发取消/支付",),
         ("后台人工操作",), ("原动作矩阵 08 A-2/A-4/A-5",)),
    _hyp("H6", "C", "库存锁定账与订单不一致。",
         ("lock_stock 与在途订单占用不相等",), ("锁定账与订单占用逐 SKU 相等",),
         ("stock_snapshot", "order_stock_items"), ("订单曾锁库存",),
         ("人工盘库",), ("原动作矩阵 08 C-1",)),
    _hyp("H7", "C", "可售库存偏低（阈值告警，不是坏账）。",
         ("stock <= 阈值",), ("可售量充足",),
         ("stock_snapshot",), ("SKU 在上架状态",),
         ("大促临时低库存",), ("原动作矩阵 08 C-4",)),
    _hyp("H9", "D", "退款金额与退货商品不匹配。",
         ("退款金额 ≠ 退货项应退金额",), ("逐项相等",),
         ("return_apply_state", "order_stock_items"), ("存在退货退款",),
         ("运费/优惠分摊口径",), ("原动作矩阵 08 D-6",)),
    _hyp("H10", "D", "退货审核处理超时（停留在待处理/退货中）。",
         ("售后单停留处理中超过时限",), ("已处理/关闭",),
         ("return_apply_state",), ("存在退货申请",),
         ("节假日顺延",), ("原动作矩阵 08 D-1",)),
    _hyp("H11", "A", "超时未付订单未被关闭（取消任务/延迟消息未生效）。",
         ("超时订单集合长期不减 + 无取消尝试证据",), ("每单都有 cancel/rollback 尝试证据",),
         ("message_attempt", "order_history"), ("订单超过取消阈值",),
         ("调度器停摆",), ("原动作矩阵 08 A-3/A-6",)),
    _hyp("H12", "D", "取消/退款后优惠券未归还。",
         ("券仍占用在原订单上",), ("券已按订单归还",),
         ("order_history", "coupon_state"), ("订单曾用券",),
         ("券已过期",), ("原动作矩阵 08 D-3",)),
    _hyp("H13", "C", "秒杀 Redis 余量与 DB 目标不一致。",
         ("Redis 余量缺失或 ≠ DB 目标余量",), ("两侧余量相等",),
         ("redis_stock_mismatch",), ("场次进行中",),
         ("键过期",), ("原动作矩阵 08 C-2",)),
    _hyp("H14", "A", "已付款订单被关闭。",
         ("payment_time 非空 + status 关闭",), ("状态与支付事实一致",),
         ("order_snapshot", "order_history"), ("存在支付事实",),
         ("历史数据迁移",), ("原动作矩阵 08 A-2",)),
    _hyp("H15", "A", "收货状态矛盾（已完成但收货确认缺失）。",
         ("status=3 且 confirm_status≠1/receive_time 为空",), ("收货确认完整",),
         ("order_snapshot", "order_history"), ("订单已完成",),
         ("整行覆盖导致字段丢失",), ("原动作矩阵 08 A-4",)),
    _hyp("H16", "A", "进行中订单被软删。",
         ("delete_status=1 且 status 非终态",), ("软删只作用于终态订单",),
         ("order_snapshot", "order_history"), ("订单被软删",),
         ("历史数据迁移",), ("原动作矩阵 08 A-5",)),
    _hyp("H17", "B", "退款请求未发起（售后已受理但无通道请求）。",
         ("售后单已受理 + 无退款请求号/通道回执",), ("存在退款请求与通道回执",),
         ("return_apply_state", "refund_state"), ("售后申请状态为处理中",),
         ("通道请求在途",), ("原动作矩阵 08 B-1",)),
    _hyp("H18", "B", "退款状态未知（通道不可用或回执缺失）。",
         ("退款请求存在但查不到最终状态",), ("通道明确返回退款成功/失败",),
         ("refund_state", "active_pay_query"), ("退款已发起",),
         ("通道超时",), ("原动作矩阵 08 B-2",)),
    _hyp("H19", "B", "退款已到账但本地状态未推进。",
         ("渠道 refund_status=1 + 售后单仍处理中",), ("本地退款状态已与渠道一致",),
         ("refund_state", "return_apply_state"), ("退款成功回执可查",),
         ("渠道异步回执延迟",), ("PortalPaymentDao.xml",)),
    _hyp("H20", "D", "退货物流/收货环节超时（与 H10 的审核超时分开）。",
         ("退货单已寄回但长时间未确认收货",), ("退货物流已签收并完成",),
         ("return_apply_state",), ("存在退货物流信息",),
         ("物流内部不可见",), ("原动作矩阵 08 D-1",)),
    _hyp("H21", "D", "积分变更流水缺失。",
         ("会员积分变动无对应流水",), ("流水与余额一致",),
         ("points_snapshot", "points_history"), ("订单/售后涉及积分",),
         ("历史数据未补流水",), ("原动作矩阵 08 D-5",)),
    _hyp("H22", "E", "ES 同步失败积压。",
         ("pms_es_sync_fail_log 有 PENDING 积压",), ("无待重放失败项",),
         ("es_sync_fail_list",), ("商品索引曾同步失败",),
         ("重放正在进行",), ("原动作矩阵 08 E-1",)),
    _hyp("H23", "E", "取消消息未消费（消息在队列/死信中）。",
         ("订单超时未关 + 取消队列积压或无消费者",), ("取消消息已被消费且订单已关",),
         ("message_attempt", "rabbitmq_queue"), ("曾投递超时取消消息",),
         ("消费者重启窗口",), ("原动作矩阵 08 E-2",)),
    _hyp("H24", "A", "下单幂等守卫失效：同会员同一商品在幂等 TTL 窗口内出现第二笔实付订单（重复提交未被 SETNX 拦住）。",
         ("同会员同商品在 120s 窗口内出现第二笔实付订单",), ("两单商品不同或下单间隔超窗（合法复购）",),
         ("order_snapshot", "order_history"), ("查不到第二笔订单",),
         ("家人共用账号的重复购买",), ("docs/api/member-order.md §8.2", "P4-1")),
    _hyp("H25", "A", "发货超期：已付款订单长期停在待发货（status=1）超过发货 SLA，商家履约延迟或漏发。",
         ("status=1 且 create_time 超过发货 SLA",), ("已有发货/物流推进事实",),
         # 只要求 order_snapshot：A 域没有 order_timeline 工具（声明了就永远取不到 ⇒ strict 假设被降级）
         ("order_snapshot",), ("订单状态早已推进（已发货/已完成）",),
         ("预售/定制单的长履约周期",), ("原动作矩阵 08 A-6",)),
    _hyp("H26", "E", "死信积压：取消/秒杀消息重试耗尽进死信队列且刻意无消费者，兜底扫描窗口外的订单可能长期不闭环。",
         ("死信队列 messages>0",), ("死信队列深度为 0",),
         ("rabbitmq_queue",), ("管理口读不到队列统计",),
         ("消息批量重放期间的瞬时深度",), ("原动作矩阵 08 C-3/E-2",)),
    _hyp("H27", "E", "HTTP 5xx 率在最近完整快照窗口内超过阈值。",
         ("window 5xx 率 > 阈值",), ("window 5xx 率 <= 阈值",),
         ("metric_snapshot",), ("同一 admin 进程、两次快照均新鲜且计数单调",),
         ("低流量导致分母过小", "快照重启或计数回退"), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",)),
    _hyp("H28", "E", "HTTP 窗口 p99 超过阈值。",
         ("有限桶差分计算的 p99 > 阈值",), ("有限桶差分计算的 p99 <= 阈值",),
         ("metric_snapshot",), ("同一 admin 进程、两次快照均新鲜、桶完整且样本数非零",),
         ("请求数过少", "部分 timer 未进入 SLO 桶"), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",)),
    _hyp("H29", "E", "数据库连接池已耗尽或出现等待线程。",
         ("最新快照 active/max 达到阈值或 waiting>0",), ("连接池仍有空闲且无等待线程",),
         ("metric_snapshot",), ("最新 admin 快照不超过 120 秒",),
         ("瞬时流量尖峰", "连接池统计缺失或类型不支持"), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",)),
    _hyp("H30", "E", "Redis 内存使用量占实例上限的比例超过阈值。",
         ("最新快照 used_memory/maxmemory > 0.7",), ("used_memory/maxmemory <= 0.7",),
         ("metric_snapshot",), ("最新 admin 快照不超过 120 秒且 redis 字段完整",),
         ("其他项目无 TTL 键占满实例内存", "瞬时写入尖峰"),
         ("方案/Redis缓存防护/00-方案总览.md 第 5 节末 R-P8",)),
)

HYPOTHESIS_BY_ID: dict[str, HypothesisSpec] = {h.hypothesis_id: h for h in HYPOTHESES}


# ---------------------------------------------------------------------------
# 场景注册表
# ---------------------------------------------------------------------------

def _ev(kind: str, source: str, keys: Iterable[str], *, window: str = "event_window",
        freshness: str = "<=60s", required_for: Iterable[str] = (), absence: str = "unknown") -> EvidenceRequirement:
    return EvidenceRequirement(kind=kind, source=source, query_window=window,
                               correlation_keys=tuple(keys), freshness=freshness,
                               required_for=tuple(required_for), absence_policy=absence)


def _scenario(sid: str, types: Iterable[str], rules: Iterable[str], aliases: Iterable[str],
              required: Iterable[str], expansion: Iterable[str], hyps: Iterable[str],
              evidence: Iterable[EvidenceRequirement], constraints: Iterable[str],
              forbidden: Iterable[str], business_refs: Iterable[str], *,
              guidance: str = "", auto_rules: Iterable[AutoEvidenceRule] = (),
              strict_hypotheses: Iterable[str] = (),
              force_unknown: Iterable[ForceUnknownRule] = (),
              repair_actions: Iterable[tuple[str, str]] = (),
              title_repair_actions: Iterable[tuple[str, str, Iterable[str]]] = (),
              planner_actions: Iterable[str] = ()) -> ScenarioSpec:
    return ScenarioSpec(
        scenario_id=sid, emitted_types=tuple(types), rule_refs=tuple(rules), aliases=tuple(aliases),
        required_domains=tuple(required), allowed_expansion_domains=tuple(expansion),
        hypothesis_ids=tuple(hyps), evidence_requirements=tuple(evidence),
        planning_constraints=tuple(constraints), forbidden_action_refs=tuple(forbidden),
        unknown_policy="manual_classification",
        business_evidence_refs=tuple(business_refs),
        guidance=guidance, auto_rules=tuple(auto_rules),
        strict_hypotheses=tuple(strict_hypotheses),
        force_unknown_rules=tuple(force_unknown),
        repair_action_by_hypothesis=tuple(repair_actions),
        title_gated_repair_actions=tuple(
            (hid, action, tuple(titles)) for hid, action, titles in title_repair_actions),
        planner_action_refs=tuple(planner_actions))


HIGH_RISK_ACTIONS = ("execute_approved_refund", "close_refund_request", "handle_return_apply",
                    "reconcile_stock_lock_ledger")

#: D1 售后超期场景的正白名单含 handle_return_apply；禁动作里只保留其余三枚高风险动作。
_HIGH_RISK_ACTIONS_WITHOUT_RETURN = ("execute_approved_refund", "close_refund_request",
                                     "reconcile_stock_lock_ledger")

#: H1（回调丢失）的确定性反证：通道明确返回未付款/交易刚创建 ⇒ “通道成功但本地无痕迹”不成立。
#: 支付类与超时未关类场景共用同一组事实语义（两者都含 H1），⛔ 在两个场景各写一份副本。
_H1_UNPAID_REFUTE_RULES = (
    AutoEvidenceRule(hypothesis_id="H1", fact_key="trade_status", op="eq",
                     value="WAIT_BUYER_PAY",
                     why="通道返回等待买家付款（未付款，不存在回调丢失）",
                     state="refuted"),
    AutoEvidenceRule(hypothesis_id="H1", fact_key="trade_status", op="eq",
                     value="TRADE_CREATED",
                     why="交易刚创建未付款（不存在回调丢失）",
                     state="refuted"),
    AutoEvidenceRule(hypothesis_id="H1", fact_key="trade_status", op="eq",
                     value="created",
                     why="交易刚创建未付款（不存在回调丢失）",
                     state="refuted"),
)

#: H3（回调处理事务回滚）的确定性反证：通道明确未付款 ⇒ 不存在“已成功回调再回滚”。
_H3_UNPAID_REFUTE_RULES = (
    AutoEvidenceRule(hypothesis_id="H3", fact_key="trade_status", op="eq",
                     value="WAIT_BUYER_PAY",
                     why="通道未付款（没有可回滚的成功回调）", state="refuted"),
    AutoEvidenceRule(hypothesis_id="H3", fact_key="trade_status", op="eq",
                     value="TRADE_CREATED",
                     why="交易刚创建未付款（没有可回滚的成功回调）", state="refuted"),
    AutoEvidenceRule(hypothesis_id="H3", fact_key="trade_status", op="eq",
                     value="created",
                     why="交易刚创建未付款（没有可回滚的成功回调）", state="refuted"),
)

SCENARIOS: tuple[ScenarioSpec, ...] = (
    _scenario("payment_not_posted", ("PAY_ORDER_MISMATCH",), ("A1",), (),
              ("A", "B", "E"), ("C", "D"), ("H1", "H2", "H3", "H4", "H5"),
              (_ev("payment_facts", "oms_order", ("order_id",), required_for=("H4", "H1")),
               _ev("trade_events", "ops_trade_event", ("order_id", "order_sn"), required_for=("H1", "H2")),
               _ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H5",))),
              ("只读核验通道与本地事实；入账写动作必须走审批",),
              ("close_paid_order",), ("原动作矩阵 08 A-1",),
              guidance=("支付诊断判定指引：先看 active_pay_query 的 trade_status。"
                        "WAIT_BUYER_PAY/TRADE_CREATED/created = 买家尚未付款或交易刚创建 ⇒ H1（回调丢失）"
                        "必须 refuted，不能 supported；通道查单失败/不可用 ⇒ H1 只能 unknown，"
                        "不得把“本地无支付痕迹”读成回调丢失；只有通道查单成功且 trade_status=TRADE_SUCCESS、"
                        "本地仍待支付/无 payment_time 时 H1 才能 supported。"),
              auto_rules=(
                  *_H1_UNPAID_REFUTE_RULES,
                  *_H3_UNPAID_REFUTE_RULES,
                  AutoEvidenceRule(hypothesis_id="H1", fact_key="trade_status", op="eq",
                                   value="TRADE_SUCCESS",
                                   why="回调丢失/重复回调：通道已成功但本地未入账 ⇒ H1",
                                   incident_title_contains=("回调丢失", "回调重复", "幂等")),
                  AutoEvidenceRule(hypothesis_id="H3", fact_key="trade_status", op="eq",
                                   value="TRADE_SUCCESS",
                                   why="事务回滚：通道已成功但本地入账失败 ⇒ H3",
                                   incident_title_contains=("事务回滚",)),
              ),
              # H2（回调验签被拒）在本场景无权威读数：本地事件流为空 ≠ 证明"到达但被拒"
              #（2026-11-09 云端真模型 25 案现证：正常延迟/通道不可用案模型把 H2 refuted，
              # allow_unknown 口径要求存疑）⇒ 场景口径终态存疑；正常延迟与金额案同族受益。
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H2",
                  why="本地事件流缺失不能证明「到达但被拒」（场景口径：无权威读数，存疑）"),),
              strict_hypotheses=("H1",),
              title_repair_actions=(
                  ("H1", "reconcile_order_payment", ("回调丢失", "回调重复", "幂等")),
                  ("H3", "reconcile_order_payment", ("事务回滚",)),
              ),
              planner_actions=("reconcile_order_payment",)),
    _scenario("payment_amount_mismatch", ("PAY_AMOUNT_MISMATCH",), ("A1",), (),
              ("A", "B", "E"), ("C", "D"), ("H4", "H2", "H1", "H3", "H5"),
              (_ev("payment_facts", "oms_order", ("order_id",), required_for=("H4",)),
               _ev("active_pay_query", "channel", ("order_sn",), freshness="<=30s", required_for=("H4",))),
              ("金额不一致不得以「取一侧为准」草率修复；先解释差异来源",),
              HIGH_RISK_ACTIONS, ("AlipayServiceImpl.query",),
              guidance=("金额场景判定指引：B 域 payment_facts 的 pay_amount/total_amount 与 "
                        "active_pay_query.amount 不一致时，H4（支付金额与订单金额不一致）必须 supported，"
                        "并把两条证据都写进 supporting_evidence_ids；H1（回调未送达）只能作并存解释，"
                        "⛔ 不得在金额不一致时把 H1 判成唯一 supported/root；金额差未解释清楚前 "
                        "recommended_action 保持 null。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H4", fact_key="pay_amount",
                                           op="ge", value=0.005,
                                           why="pay_amount 与通道 amount 不一致（确定性比对）",
                                           other_fact_key="amount"),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H2",
                  why="本地事件流缺失不能证明「到达但被拒」（场景口径：存疑）"),)),
    _scenario("paid_order_closed", ("PAID_ORDER_CLOSED",), ("A2",), (),
              ("A",), ("B", "E"), ("H14", "H3", "H5"),
              (_ev("payment_facts", "oms_order", ("order_id",), required_for=("H9",)),
               _ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H5",))),
              ("关闭原因必须可解释；撤销关闭 + 退款写口未验收前禁止执行",),
              ("close_paid_order", "execute_approved_refund"), ("原动作矩阵 08 A-2",),
              guidance=("已付款订单被关闭判定指引：order_snapshot.status=4（已关闭）且 payment_facts "
                        "带 payment_time（已付款）时，H14（已付款订单被关闭）必须 supported 并同时引用"
                        "这两条证据；⛔ 不要把「本地无关闭事件」读成 H14 的反证——事件缺失不是反证。"
                        "H3（事务回滚）只有在通道已成功且本地入账失败的证据对出现时才可裁决。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H14", fact_key="status", op="eq",
                                           value=4,
                                           why="订单状态=已关闭（已付款订单被关闭，确定性规则）",
                                           override_refuted=True),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H3",
                  why="无「通道已成功+本地回滚」证据对，H3 存疑（场景口径）"),)),
    _scenario("receive_state_conflict", ("RECEIVE_STATE_CONFLICT",), ("A4",), (),
              ("A",), ("B", "E"), ("H15", "H3"),
              (_ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H15",)),
               _ev("order_snapshot", "oms_order", ("order_id",), required_for=("H15",))),
              ("收货状态只能经 CAS 修正；禁止整行覆盖",),
              (), ("原动作矩阵 08 A-4",),
              guidance=("收货状态冲突判定指引：order_snapshot.status=3（已完成）而 confirm_status=0/"
                        "receive_time 为空时，H15（收货状态矛盾）必须 supported 并引用该证据 id；"
                        "⛔ 不要把「收货确认缺失」读成订单正常。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H15", fact_key="confirm_status", op="eq",
                                           value=0,
                                           why="订单已完成但收货确认缺失（状态矛盾，确定性规则）",
                                           override_refuted=True),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H3",
                  why="无「通道已成功+本地回滚」证据对，H3 存疑（场景口径）"),),
              repair_actions=(("H15", "reconcile_receive_status"),),
              planner_actions=("reconcile_receive_status",)),
    _scenario("soft_deleted_active_order", ("SOFT_DELETED_ACTIVE_ORDER",), ("A5",), (),
              ("A",), ("B", "E"), ("H16", "H3"),
              (_ev("order_snapshot", "oms_order", ("order_id",), required_for=("H9",)),
               _ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H5",))),
              ("恢复可见性必须先证明订单仍有效",),
              (), ("原动作矩阵 08 A-5",),
              guidance=("软删活跃单判定指引：order_snapshot.delete_status=1 且订单非终态时，"
                        "H16（进行中订单被软删）必须 supported 并引用该证据 id。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H16", fact_key="delete_status", op="eq",
                                           value=1,
                                           why="进行中订单带软删标记（确定性规则）",
                                           override_refuted=True),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H3",
                  why="无「通道已成功+本地回滚」证据对，H3 存疑（场景口径）"),),
              repair_actions=(("H16", "restore_order_visibility"),),
              planner_actions=("restore_order_visibility",)),
    _scenario("timeout_cancel_missing", ("TIMEOUT_UNPAID_NOT_CANCELLED",), ("A6", "E2"),
              ("CANCEL_MESSAGE_NOT_CONSUMED",), ("A", "E"), ("B", "C"), ("H11", "H23", "H1", "H3"),
              (_ev("message_attempt", "ops_message_attempt", ("order_id",), required_for=("H18", "H19")),
               _ev("rabbitmq_queue", "rabbitmq", ("queue",), freshness="<=60s", required_for=("H18",)),
               _ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H5",))),
              ("扫描动作有批次上限；逐单 CAS，禁止一次批量无条件关单",),
              (), ("原动作矩阵 08 A-3/A-6", "原动作矩阵 08 E-2"),
              guidance=("取消消息未消费判定指引：rabbitmq_queue.consumers=0 且 messages_ready>0 时，"
                        "H23（取消消息未消费）必须 supported 并引用该队列证据；此时订单未关闭（H11）只是症状，"
                        "保持 unknown。⛔ 不要把「看不到消费记录」读成没投递。"),
              auto_rules=(
                  *_H1_UNPAID_REFUTE_RULES,
                  *_H3_UNPAID_REFUTE_RULES,
                  AutoEvidenceRule(hypothesis_id="H11", fact_key="status", op="eq", value=0,
                                   why="订单仍为未支付（超时未关，确定性规则）",
                                   incident_title_contains=("超时未付",)),
                  AutoEvidenceRule(hypothesis_id="H11", fact_key="order_status", op="eq", value=0,
                                   why="订单仍为未支付（超时未关，确定性规则）",
                                   incident_title_contains=("超时未付",)),
                  AutoEvidenceRule(hypothesis_id="H23", fact_key="consumers", op="eq", value=0,
                                   why="取消队列无消费者（取消消息未消费，确定性规则）",
                                   incident_title_contains=("取消消息",),
                                   override_refuted=True),
              ),
              # H3：本场景 B 域非必派（通道读数非权威），即便扩派拿到读数也按场景口径存疑；
              # H1 仅对「取消消息无人消费」族强制存疑（超时族 H1 可经证据裁决，⛔ 全族强制会杀主判据）。
              force_unknown=(
                  ForceUnknownRule(hypothesis_id="H3",
                                   why="通道读数在本场景无权威性（场景口径：存疑）"),
                  ForceUnknownRule(hypothesis_id="H1",
                                   why="取消消息族与回调无关，H1 存疑（场景口径）",
                                   incident_title_contains=("取消消息",)),
                  ForceUnknownRule(hypothesis_id="H11",
                                   why="取消消息族：订单未关闭只是症状，根因在队列（场景口径）",
                                   incident_title_contains=("取消消息",)),
              ),
              # H1 需要通道查单读数；没有 B 域证据时不得把本地“无支付痕迹”读成回调丢失
              strict_hypotheses=("H1",),
              repair_actions=(("H11", "run_timeout_cancel_sweep"),),
              planner_actions=("run_timeout_cancel_sweep",)),
    _scenario("refund_not_initiated", ("REFUND_NOT_INITIATED",), ("B3",), (),
              ("B", "D"), ("A", "E"), ("H17", "H18"),
              (_ev("return_apply_state", "oms_order_return_apply", ("apply_id",), required_for=("H6",)),
               _ev("refund_state", "oms_order_return_apply", ("apply_id",), required_for=("H6",))),
              ("退款写动作必须在审批后执行，金额取退货项",),
              HIGH_RISK_ACTIONS, ("原动作矩阵 08 B-1",),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H17", fact_key="refund_status", op="eq",
                                           value=0,
                                           why="售后单 refund_status=0（退款未发起，确定性规则）"),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H18",
                  why="退款状态无权威回执读数（场景口径：存疑）"),)),
    _scenario("refund_status_unknown", ("REFUND_STATUS_UNKNOWN",), ("B4",), (),
              ("B", "D"), ("A", "E"), ("H18", "H17"),
              (_ev("refund_state", "oms_order_return_apply", ("apply_id",), required_for=("H7",)),
               _ev("active_pay_query", "channel", ("order_sn",), freshness="<=30s", required_for=("H7",))),
              ("通道不可用时保持 unknown，不得推定成功",),
              HIGH_RISK_ACTIONS, ("原动作矩阵 08 B-2",),
              # 通道不可用/回执缺失时，H17/H18 都缺权威读数 ⇒ 只能 unknown（评测 NONE 口径）。
              # strict 只兜"缺必需证据种类"；云端真模型引了本地证据仍强推结论（2026-11-09 现证
              # b-refund-unknown-06），⇒ 场景口径用 force_unknown 终态裁决（两条都收）。
              strict_hypotheses=("H17", "H18"),
              force_unknown=(
                  ForceUnknownRule(hypothesis_id="H17",
                                   why="通道不可用/回执缺失，退款是否发起无权威读数（场景口径：存疑）"),
                  ForceUnknownRule(hypothesis_id="H18",
                                   why="退款状态无权威回执读数（场景口径：存疑）"),
              ),
              planner_actions=("reconcile_refund_status",)),
    _scenario("refund_done_still_processing", ("REFUND_DONE_STILL_PROCESSING",), ("B6",), (),
              ("B", "D"), ("A", "E"), ("H19", "H18"),
              (_ev("refund_state", "oms_order_return_apply", ("apply_id",), required_for=("H8",)),
               _ev("return_apply_state", "oms_order_return_apply", ("apply_id",), required_for=("H8",))),
              ("本地状态推进必须校验渠道回执与金额",),
              ("close_refund_request",), ("PortalPaymentDao.xml",),
              guidance=("退款完成但本地仍处理中判定指引：refund_state.refund_trade_no 非空（渠道退款单号在场）"
                        "且 refund_status 仍为处理中(1)时，H19（退款已完成但本地状态未推进）必须 supported "
                        "并引用该证据；⛔ 不要因为「没看到状态推进」就判成没退过款（H17/H18）。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H19", fact_key="refund_trade_no", op="ne",
                                           value="",
                                           why="渠道退款单号在场（退款事实已成立），本地状态仍处理中（确定性规则）",
                                           override_refuted=True),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H18",
                  why="退款回执读数在本案无权威性（场景口径：存疑）"),)),
    _scenario("stock_lock_mismatch", ("STOCK_LOCK_LEDGER_MISMATCH",), ("C1",), (),
              ("C",), ("A", "B"), ("H6", "H7"),
              (_ev("stock_snapshot", "pms_sku_stock", ("sku_id",), required_for=("H10",)),
               _ev("order_stock_items", "oms_order_item", ("order_id",), required_for=("H10",))),
              ("sku 98/102 硬跳过；修复只能走受控 reconciler",),
              ("reconcile_stock_lock_ledger",), ("原动作矩阵 08 C-1",),
              guidance=("库存场景判定指引：stock_snapshot.lock_stock 为负，或与 order_stock_items 的订单数量不一致时，"
                        "H6（库存锁定账不一致）必须标 supported 并引用该证据 id；"
                        "H7 只在可售库存低于阈值时成立，⛔ 不要因为缺阈值证据把 H6 降为 unknown。"
                        "本格是只读检测格：诊断只判根因，⛔ 不要产 recommended_action/修复计划"
                        "（修复由人工经审批链发起，不在诊断里自动起草）。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H6", fact_key="lock_stock",
                                           op="lt", value=0, why="lock_stock<0（证据直接满足 H6）"),)),
    _scenario("seckill_stock_mismatch", ("SECKILL_STOCK_MISMATCH",), ("C2",), (),
              ("C",), ("A", "B"), ("H13", "H6"),
              (_ev("redis_stock_mismatch", "redis", ("seckill_goods_id",), required_for=("H11",)),
               _ev("stock_snapshot", "pms_sku_stock", ("sku_id",), required_for=("H10",))),
              ("Redis 与实际库存不可跨资源原子提交；以对账收敛",),
              ("reconcile_stock_lock_ledger",), ("原动作矩阵 08 C-2",),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H13", fact_key="redis_stock", op="ge",
                                           value=0.5, why="Redis 计数与 DB 不一致（确定性比对）",
                                           other_fact_key="db_stock"),),
              # H6 是 stock_lock_mismatch 场景的主假设，但本案（秒杀）里它是伴生读数——
              # 确定性规则只落 H13，H6 终态存疑（⛔ 别让两条根因同时 supported）。
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H6",
                  why="秒杀案的账实差是伴生读数，主根因是 Redis 计数（场景口径：H6 存疑）"),),
              repair_actions=(("H13", "reconcile_seckill_stock"),),
              planner_actions=("reconcile_seckill_stock",)),
    _scenario("low_stock", ("LOW_STOCK",), ("C4",), (),
              ("C",), ("A", "B"), ("H7", "H6"),
              (_ev("stock_snapshot", "pms_sku_stock", ("sku_id",), required_for=("H12",)),),
              ("低库存是告警不是故障；不得自动改库存",),
              ("reconcile_stock_lock_ledger",), ("原动作矩阵 08 C-4",),
              guidance=("低库存场景判定指引：stock_snapshot.stock=0 时 H7（可售库存偏低）必须 supported "
                        "并引用该证据 id；H6（库存锁定账不一致）只在 lock_stock 为负且与订单不一致时 supported。"
                        "本格是只读告警格：⛔ 不要产 recommended_action/修复计划"
                        "（尤其禁 reconcile_stock_lock_ledger）。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H7", fact_key="stock", op="eq", value=0,
                                           why="stock=0（低库存确定性规则）"),),
              # H6 同秒杀案：本案主根因是低库存告警，lock_stock 的伴生读数不足以立第二根因
              #（2026-11-09 云端真模型 25 案现证 c-low-stock-05 把 H6 也推成 supported）。
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H6",
                  why="低库存案的账实差是伴生读数，主根因是可售库存告警（场景口径：H6 存疑）"),)),
    _scenario("return_handle_overdue", ("RETURN_HANDLE_OVERDUE",), ("D1",), (),
              ("D",), ("A", "B"), ("H20", "H10", "H9"),
              (_ev("return_apply_state", "oms_order_return_apply", ("apply_id",), required_for=("H13",)),),
              ("处理动作必须走售后审批链",),
              _HIGH_RISK_ACTIONS_WITHOUT_RETURN, ("原动作矩阵 08 D-1",),
              guidance=("售后处理超期判定指引：return_apply_state.status=2（已审核）且 refund_status=0"
                        "（后续环节未推进）时，H20（审核后的处理环节停滞）必须 supported 并引用该证据；"
                        "status=2 同时反证 H10（H10 是「停留在待处理」，与已审核互斥）。"
                        "⛔ 不要把「无物流签收数据」读成证据不足而全部存疑。"),
              auto_rules=(
                  AutoEvidenceRule(hypothesis_id="H20", fact_key="status", op="eq", value=2,
                                   why="售后单已审核但退款未推进（处理环节停滞，确定性规则）",
                                   override_refuted=True),
                  AutoEvidenceRule(hypothesis_id="H10", fact_key="status", op="eq", value=2,
                                   why="售后单已审核（非待处理停留，确定性反证）",
                                   state="refuted"),
              ),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H9",
                  why="本案无金额比对读数，H9 存疑（场景口径）"),),
              repair_actions=(("H20", "handle_return_apply"),),
              planner_actions=("handle_return_apply",)),
    _scenario("coupon_not_returned", ("COUPON_NOT_RETURNED",), ("D3",), (),
              ("D",), ("A", "B"), ("H12", "H9"),
              (_ev("order_history", "oms_order_operate_history", ("order_id",), required_for=("H14",)),
               _ev("coupon_state", "sms_coupon_history", ("order_id",), required_for=("H14",))),
              ("退券按订单归还，不按会员首张券猜",),
              ("execute_approved_refund",), ("原动作矩阵 08 D-3",),
              guidance=("退券场景判定指引：coupon_state 返回 use_status=1（券仍为已使用）且订单已取消/关闭时，"
                        "H12（券未回退）必须 supported 并引用该证据 id；⛔ 不要因为券记录仍在就判“已回退”。"
                        "H9 只在退款金额与退货商品对不上时 supported。"
                        "本场景对账动作是 return_coupon_by_order；⛔ 不要选 execute_approved_refund。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H12", fact_key="use_status", op="eq", value=1,
                                           why="券仍为已使用状态（未回退，确定性规则）"),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H9",
                  why="本案无退款金额比对读数，H9 存疑（场景口径）"),),
              repair_actions=(("H12", "return_coupon_by_order"),),
              planner_actions=("return_coupon_by_order",)),
    _scenario("points_ledger_missing", ("POINTS_LEDGER_MISSING",), ("D5",), (),
              ("D",), ("A", "B"), ("H21", "H12"),
              (_ev("points_snapshot", "ums_member", ("member_id",), required_for=("H15",)),
               _ev("points_history", "ums_integration_change_history", ("member_id",), required_for=("H15",))),
              ("积分账只读；自动改分保持禁用",),
              ("reconcile_member_integration",), ("原动作矩阵 08 D-5",),
              # 明细账为空时无法区分"确实没有变更"与"读不到该表"；H21 只能 unknown。
              # strict 只兜缺证据；云端真模型引本地证据强推结论时用 force 收终态（2026-11-09 现证口径）。
              strict_hypotheses=("H21",),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H21",
                  why="积分流水无权威读数（场景口径：存疑）"),)),
    _scenario("return_refund_mismatch", ("RETURN_REFUND_MISMATCH",), ("D6",), (),
              ("B", "D"), ("A", "E"), ("H9", "H10"),
              (_ev("return_apply_state", "oms_order_return_apply", ("apply_id",), required_for=("H16",)),
               _ev("order_stock_items", "oms_order_item", ("order_id",), required_for=("H16",))),
              ("金额差异必须解释到分摊口径；禁止两侧取大/取小",),
              HIGH_RISK_ACTIONS, ("原动作矩阵 08 D-6",),
              guidance=("退款金额不匹配判定指引：return_apply_state.return_amount 与订单实付"
                        "（payment_facts.pay_amount）差超过阈值时，H9（退款金额与订单实付不匹配）"
                        "必须 supported 并同时引用两条证据；⛔ 不要两侧取大/取小草率解释。"
                        "H10（审核超时）在本案无权威读数，保持存疑。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H9", fact_key="return_amount",
                                           op="gt", value=0.005,
                                           why="退款金额与订单实付不一致（确定性交叉比对）",
                                           other_fact_key="pay_amount",
                                           override_refuted=True),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H10",
                  why="本案审核环节读数不完整，H10 存疑（场景口径）"),)),
    _scenario("es_sync_failure", ("ES_SYNC_FAIL_PENDING",), ("E1",), (),
              ("E",), ("A",), ("H22", "H2"),
              (_ev("es_sync_fail_list", "pms_es_sync_fail_log", ("product_id",), required_for=("H17",)),),
              ("重放动作有批次上限与幂等键",),
              (), ("原动作矩阵 08 E-1",),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H22", fact_key="status", op="eq",
                                           value="PENDING",
                                           why="失败账存在 PENDING 行（ES 同步积压，确定性规则）"),),
              force_unknown=(ForceUnknownRule(
                  hypothesis_id="H2",
                  why="本地回调事件流缺失不能证明「到达但被拒」（场景口径：存疑）"),),
              planner_actions=("replay_es_sync_failure",)),
    _scenario("order_idempotency_suspect", ("ORDER_IDEMPOTENCY_SUSPECT",), ("A7",), (),
              ("A",), ("B",), ("H24",),
              (_ev("order_snapshot", "oms_order", ("order_id",), required_for=("H24",)),
               _ev("order_history", "oms_order", ("order_id",), required_for=("H24",))),
              ("幂等疑点是守卫失效面的只读告警；无修复口，⛔ 不产修复动作",),
              ("reconcile_order_payment",), ("docs/api/member-order.md §8.2", "P4-1"),
              guidance=("幂等疑点判定指引：order_snapshot + order_history 证实两单同会员同商品且"
                        "下单间隔 ≤ 幂等 TTL（120s）⇒ H24 必须 supported 并引用两条证据；"
                        "两单商品不同或间隔超窗 ⇒ 合法复购，H24 只能 unknown/refuted。"
                        "本格只读告警：⛔ 不要产 recommended_action（守卫面修复归 Java 侧）。"),
              strict_hypotheses=("H24",)),
    _scenario("unshipped_over_sla", ("UNSHIPPED_OVER_SLA",), ("A8",), (),
              ("A",), (), ("H25",),
              # 只声明 order_snapshot：A 域工具面没有 order_timeline（它不在 A 白名单），
              # 声明了取不到的证据 = required_for 永远落空（2026-10-26 券场景同类现证）。
              (_ev("order_snapshot", "oms_order", ("order_id",), required_for=("H25",)),),
              ("发货超期是履约告警；通知面无通道（NEEDS-API），⛔ 不产修复动作",),
              ("reconcile_order_payment",), ("原动作矩阵 08 A-6",),
              guidance=("发货超期判定指引：order_snapshot 证实 status=1（待发货）且下单时间超发货 SLA"
                        "⇒ H25 必须 supported 并引用该证据；快照显示状态已推进（已发货/已完成）"
                        "⇒ H25 refuted。只读告警：⛔ 不要产 recommended_action。"),
              strict_hypotheses=("H25",)),
    _scenario("dlq_backlog", ("DLQ_BACKLOG",), ("E3",), (),
              ("E",), (), ("H26",),
              (_ev("rabbitmq_queue", "rabbitmq", ("queue",), required_for=("H26",)),),
              ("死信积压是设计内兜底告警（消费面刻意缺席），⛔ 不产修复动作",),
              (), ("原动作矩阵 08 C-3/E-2",),
              guidance=("死信积压判定指引：rabbitmq_queue 统计证实死信队列深度 >0 ⇒ H26 必须 supported "
                        "并引用该证据；深度 0 ⇒ refuted/unknown。积压本身是设计内状态"
                        "（无消费者是刻意的，A-3 兜底之外的第二只眼）：⛔ 不要产 recommended_action，"
                        "修复面 = 人工消费决策。"),
              strict_hypotheses=("H26",)),
    _scenario("http_5xx_rate_high", ("HTTP_5XX_RATE_HIGH",), ("M1",), (),
              ("E",), (), ("H27",),
              (_ev("metric_snapshot", "ops_observation_snapshot",
                   ("object_id", "process_started_at"), window="<=120s",
                   freshness="<=120s", required_for=("H27",)),),
              ("只读指标告警；N=Δ(total)，N<20 为低流量证据不足，N=0 为零请求，"
               "N>=20 才进入 5xx 阈值判断",),
              (), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",),
              guidance=("HTTP 5xx 场景判定指引：metric_snapshot 必须带同一 process_started_at、"
                        "非负的 total/server_errors 差分和 window_seconds<=120；"
                        "N=Δ(total) 小于 20 时返回 low_traffic，N=0 时返回 zero_requests，"
                        "两者都保持 unknown；N>=20 且 server_error_rate > 0.05 时 H27 supported。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H27", fact_key="server_error_rate",
                                           op="gt", value=0.05,
                                           why="窗口 5xx 率超过 5%（确定性规则）"),),
              strict_hypotheses=("H27",)),
    _scenario("http_p99_high", ("HTTP_P99_HIGH",), ("M2",), (),
              ("E",), (), ("H28",),
              (_ev("metric_snapshot", "ops_observation_snapshot",
                   ("object_id", "process_started_at"), window="<=120s",
                   freshness="<=120s", required_for=("H28",)),),
              ("只读指标告警；N=Δ(histogram_samples)，N<20 为低流量证据不足，"
               "N=0 为零请求，N>=20 才计算窗口 p99",),
              (), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",),
              guidance=("HTTP p99 场景判定指引：只有同一进程、两次快照均新鲜、无 "
                        "http.percentile_partial、N=histogram_samples 增量>=20，且有限桶增量"
                        "非负时才计算 p99；N<20 返回 low_traffic，N=0 返回 zero_requests，"
                        "两者都保持 unknown；window_p99_ms > 1000 时 H28 supported。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H28", fact_key="window_p99_ms",
                                           op="gt", value=1000.0,
                                           why="窗口 p99 超过 1000ms（确定性规则）"),),
              strict_hypotheses=("H28",)),
    _scenario("datasource_pool_exhausted", ("DATASOURCE_POOL_EXHAUSTED",), ("M3",), (),
              ("E",), (), ("H29",),
              (_ev("metric_snapshot", "ops_observation_snapshot", ("object_id",),
                   window="latest", freshness="<=120s", required_for=("H29",)),),
              ("只读指标告警；连接池读数取最新瞬时值，不做差分，也不受 N=20 样本门槛影响",),
              (), ("方案/检测面与告警治理/00-方案总览.md §7 C-P3",),
              guidance=("连接池场景判定指引：metric_snapshot 的 datasource.completeness="
                        "complete，且 pool_utilization >= 0.9 或 pool_waiting > 0 时 "
                        "H29 supported；快照超过 120 秒或数据源字段缺失时保持 unknown。"),
              auto_rules=(
                  AutoEvidenceRule(hypothesis_id="H29", fact_key="pool_utilization",
                                   op="ge", value=0.9,
                                   why="连接池使用率达到 90%（确定性规则）"),
                  AutoEvidenceRule(hypothesis_id="H29", fact_key="pool_waiting",
                                   op="gt", value=0,
                                   why="存在等待连接线程（确定性规则）"),
              ),
              strict_hypotheses=("H29",)),
    _scenario("redis_memory_high", ("REDIS_MEMORY_HIGH",), ("M4",), (),
              ("E",), (), ("H30",),
              (_ev("metric_snapshot", "ops_observation_snapshot", ("object_id",),
                   window="latest", freshness="<=120s", required_for=("H30",)),),
              ("只读指标告警；Redis 内存读数取最新瞬时值，不做差分",),
              (), ("方案/Redis缓存防护/00-方案总览.md 第 5 节末 R-P8",),
              guidance=("Redis 内存场景判定指引：metric_snapshot 的 redis.completeness="
                        "complete，且 redis_memory_utilization > 0.7 时 H30 supported；"
                        "快照超过 120 秒、maxmemory 未设置或 redis 字段缺失时保持 unknown。"),
              auto_rules=(AutoEvidenceRule(hypothesis_id="H30",
                                           fact_key="redis_memory_utilization",
                                           op="gt", value=0.7,
                                           why="Redis 内存使用占比超过 70%（确定性规则）"),),
              strict_hypotheses=("H30",)),
)

SCENARIO_BY_ID: dict[str, ScenarioSpec] = {s.scenario_id: s for s in SCENARIOS}
_TYPE_INDEX: dict[str, list[ScenarioSpec]] = {}
for _s in SCENARIOS:
    for _t in _s.emitted_types:
        _TYPE_INDEX.setdefault(_t, []).append(_s)

#: 历史/别名类型 → 规范类型（E2 是 A6 的别名；保留来源，⛔ 另立冲突场景）
LEGACY_TYPE_ALIASES: dict[str, str] = {
    "CANCEL_MESSAGE_NOT_CONSUMED": "TIMEOUT_UNPAID_NOT_CANCELLED",
}

#: 未知场景的冻结通用只读取证清单：只收集事实，不派模型调查、不产动作
UNKNOWN_EVIDENCE_REQUIREMENTS: tuple[EvidenceRequirement, ...] = (
    _ev("order_snapshot", "oms_order", ("order_id", "order_sn")),
    _ev("payment_facts", "oms_order", ("order_id",)),
    _ev("trade_events", "ops_trade_event", ("order_id", "order_sn")),
    _ev("message_attempt", "ops_message_attempt", ("order_id",)),
)


class ScenarioRegistryError(ValueError):
    """注册表自检失败（类型冲突、别名指向不存在、假设引用缺失、必派域非法）。"""


def validate_registry(registry: Iterable[ScenarioSpec] = SCENARIOS) -> None:
    scenarios = list(registry)
    ids = [s.scenario_id for s in scenarios]
    if len(ids) != len(set(ids)):
        raise ScenarioRegistryError("场景 ID 重复")
    seen_types: dict[str, str] = {}
    for s in scenarios:
        if not s.emitted_types:
            raise ScenarioRegistryError(f"{s.scenario_id} 没有 emitted_type")
        if not s.required_domains:
            raise ScenarioRegistryError(f"{s.scenario_id} 必派域为空")
        for d in (*s.required_domains, *s.allowed_expansion_domains):
            if d not in ALL_DOMAINS:
                raise ScenarioRegistryError(f"{s.scenario_id} 域非法：{d}")
        overlap = set(s.required_domains) & set(s.allowed_expansion_domains)
        if overlap:
            raise ScenarioRegistryError(f"{s.scenario_id} 必派与扩派重叠：{sorted(overlap)}")
        if not s.hypothesis_ids:
            raise ScenarioRegistryError(f"{s.scenario_id} 没有假设")
        if len(s.hypothesis_ids) != len(set(s.hypothesis_ids)):
            raise ScenarioRegistryError(f"{s.scenario_id} 假设 ID 重复")
        for hid in s.hypothesis_ids:
            if hid not in HYPOTHESIS_BY_ID:
                raise ScenarioRegistryError(f"{s.scenario_id} 引用未注册假设：{hid}")
        for hid in s.strict_hypotheses:
            if hid not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} strict_hypotheses 引用非本场景假设：{hid}")
        for hid, _action, titles in s.title_gated_repair_actions:
            if hid not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} title_gated_repair_actions 引用非本场景假设：{hid}")
            if not titles or not all(isinstance(t, str) and t for t in titles):
                raise ScenarioRegistryError(
                    f"{s.scenario_id} title_gated_repair_actions 标题条件为空")
        if len(s.planner_action_refs) != len(set(s.planner_action_refs)):
            raise ScenarioRegistryError(f"{s.scenario_id} 正白名单动作重复")
        for action in s.planner_action_refs:
            if not action:
                raise ScenarioRegistryError(f"{s.scenario_id} 正白名单动作名为空")
            if action in s.forbidden_action_refs:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} 正白名单动作 {action} 同时被列为禁动作")
        for r in s.auto_rules:   # 补判规则在导入期即校验（fail-loud，⛔ 坏规则等到运行期才炸）
            if r.op not in _AUTO_RULE_OPS:
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则算子非法：{r.op}")
            if not r.fact_key:
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则缺 fact_key")
            if r.state not in ("supported", "refuted"):
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则 state 非法：{r.state}")
            if isinstance(r.value, str):
                if r.op not in ("eq", "ne"):
                    raise ScenarioRegistryError(
                        f"{s.scenario_id} 字符串事实只允许 eq/ne：{r.op}")
                if r.other_fact_key:
                    raise ScenarioRegistryError(
                        f"{s.scenario_id} 字符串事实不支持交叉比对")
            elif not isinstance(r.value, (int, float)) or isinstance(r.value, bool):
                raise ScenarioRegistryError(f"{s.scenario_id} 补判规则 value 必须是数值或字符串")
            if r.hypothesis_id not in s.hypothesis_ids:
                raise ScenarioRegistryError(
                    f"{s.scenario_id} 补判规则绑定非本场景假设：{r.hypothesis_id}")
        for t in s.emitted_types:
            if t in seen_types:
                raise ScenarioRegistryError(f"类型 {t} 同时映射到 {seen_types[t]} 与 {s.scenario_id}")
            seen_types[t] = s.scenario_id
    for alias, canonical in LEGACY_TYPE_ALIASES.items():
        if alias in seen_types:
            raise ScenarioRegistryError(f"别名 {alias} 不应再登记为 emitted_type")
        if canonical not in seen_types:
            raise ScenarioRegistryError(f"别名 {alias} 指向未注册类型 {canonical}")


def _registry_digest(scenarios: Iterable[ScenarioSpec] = SCENARIOS) -> str:
    payload = [
        {
            "scenario_id": s.scenario_id, "types": s.emitted_types, "aliases": s.aliases,
            "required": s.required_domains, "expansion": s.allowed_expansion_domains,
            "hypotheses": s.hypothesis_ids,
            "evidence": [e.kind for e in s.evidence_requirements],
            "planner_actions": s.planner_action_refs,
        }
        for s in sorted(scenarios, key=lambda x: x.scenario_id)
    ]
    raw = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def registry_digest(scenarios: Iterable[ScenarioSpec] = SCENARIOS) -> str:
    """注册表摘要（读面/run 绑版用）；改任何类型/必派域/假设都会变。"""
    return _registry_digest(scenarios)


def registry_summary() -> dict:
    """读面/启动日志用的稳定摘要（无正文、无凭据）。"""
    return {
        "schema_version": SCHEMA_VERSION,
        "registry_version": REGISTRY_VERSION,
        "digest": _registry_digest(),
        "scenario_count": len(SCENARIOS),
        "emitted_type_count": len(_TYPE_INDEX),
        "alias_count": len(LEGACY_TYPE_ALIASES),
        "hypothesis_count": len(HYPOTHESES),
        "planner_action_scenario_count": sum(1 for s in SCENARIOS if s.planner_action_refs),
    }


def get_scenario(scenario_id: str) -> ScenarioSpec | None:
    return SCENARIO_BY_ID.get(scenario_id)


def hypotheses_for(scenario_id: str) -> tuple[HypothesisSpec, ...]:
    scenario = SCENARIO_BY_ID.get(scenario_id)
    if scenario is None:
        return ()
    return tuple(HYPOTHESIS_BY_ID[h] for h in scenario.hypothesis_ids)


def resolve_scenario(raw_type: str | None, *, registry: Iterable[ScenarioSpec] | None = None,
                     failure: str | None = None) -> ScenarioResolution:
    """精确类型解析：返回 resolved / unknown / conflict / registry_unavailable 四种之一。"""
    if failure is not None:
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=REGISTRY_UNAVAILABLE,
                                  reason=failure, needs_human=True)
    if raw_type is None or not str(raw_type).strip():
        return ScenarioResolution(raw_type=raw_type, canonical_type=None, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=UNKNOWN,
                                  reason="empty_type", needs_human=True)
    raw = str(raw_type).strip()
    index: Mapping[str, list[ScenarioSpec]]
    if registry is None:
        index = _TYPE_INDEX
    else:
        built: dict[str, list[ScenarioSpec]] = {}
        for s in registry:
            for t in s.emitted_types:
                built.setdefault(t, []).append(s)
        index = built
    matches = index.get(raw, [])
    if len(matches) > 1:
        return ScenarioResolution(raw_type=raw, canonical_type=raw, scenario_id=None,
                                  registry_version=REGISTRY_VERSION, status=CONFLICT,
                                  reason="multiple_scenarios", needs_human=True)
    if len(matches) == 1:
        s = matches[0]
        return ScenarioResolution(raw_type=raw, canonical_type=raw, scenario_id=s.scenario_id,
                                  registry_version=REGISTRY_VERSION, status=RESOLVED,
                                  reason="exact_type", matched_rule_refs=s.rule_refs,
                                  required_domains=s.required_domains,
                                  allowed_expansion_domains=s.allowed_expansion_domains,
                                  hypothesis_ids=s.hypothesis_ids)
    canonical = LEGACY_TYPE_ALIASES.get(raw)
    if canonical is not None:
        s = SCENARIO_BY_ID.get(index.get(canonical, [None])[0].scenario_id) if index.get(canonical) else None
        if s is not None:
            return ScenarioResolution(raw_type=raw, canonical_type=canonical, scenario_id=s.scenario_id,
                                      registry_version=REGISTRY_VERSION, status=RESOLVED,
                                      reason="legacy_alias", matched_rule_refs=tuple(sorted(set(s.rule_refs))),
                                      required_domains=s.required_domains,
                                      allowed_expansion_domains=s.allowed_expansion_domains,
                                      hypothesis_ids=s.hypothesis_ids)
    return ScenarioResolution(raw_type=raw, canonical_type=None, scenario_id=None,
                              registry_version=REGISTRY_VERSION, status=UNKNOWN,
                              reason="unregistered_type", needs_human=True)


def allowed_domains(resolution: ScenarioResolution) -> frozenset[str]:
    """派单允许域 = 必派 ∪ 允许扩派；未知/冲突场景为空集（⛔ 派模型任务）。"""
    if not resolution.resolved:
        return frozenset()
    return frozenset((*resolution.required_domains, *resolution.allowed_expansion_domains))


validate_registry()
