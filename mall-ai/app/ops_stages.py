# -*- coding: utf-8 -*-
"""L1b 业务阶段注册表与时间线推导。

为什么注册表在代码里而不是数据库里：阶段定义是**判定口径**（前置、必需证据、超时、终态语义），
它要跟推导代码一起走评审；数据库存的是"发生了什么"（`ops_trade_fact`），两件事不要混。
表里的 `stage_code` / `stage_version` 与本文件逐字对应；改本文件必须同时升 `STAGE_REGISTRY_VERSION`。

三条硬口径（来自 `plan1/补课线/L1-交易链路监控.md` §4/§5）：
1. 普通与秒杀两条流都要有覆盖；同一阶段用 `flow_kind` 区分，⛔ 另造一套秒杀专用阶段名。
2. 阶段耗时缺端回 `None`，倒挂标 `clock_anomaly=True` 并同样回 `None` —— ⛔ 补零、⛔ 输出负耗时。
3. 「没有这条事实」不能直接读成失败：未适用于本单的阶段（如没用券）应由事实里的
   `state=not_applicable` 表达；什么都没记才是 `unknown`（缺证），两者在 `StageCoverage` 里分开。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from typing import Iterable, Mapping, Sequence

STAGE_REGISTRY_VERSION = "v1"

FLOW_BOTH = "both"
FLOW_NORMAL = "normal"
FLOW_SECKILL = "seckill"
FLOW_KINDS = (FLOW_NORMAL, FLOW_SECKILL)

STATE_SUCCEEDED = "succeeded"
STATE_FAILED = "failed"
STATE_REJECTED = "rejected"
STATE_UNKNOWN = "unknown"
STATE_NOT_APPLICABLE = "not_applicable"
STATES = (STATE_SUCCEEDED, STATE_FAILED, STATE_REJECTED, STATE_UNKNOWN, STATE_NOT_APPLICABLE)


@dataclass(frozen=True)
class StageSpec:
    """一个注册阶段（字段与 L1 卡 §4 的注册项一一对应）。"""

    stage_code: str
    version: str
    flow_kind: str
    object_type: str
    predecessors: tuple[str, ...]
    fact_sources: tuple[str, ...]
    required_evidence: tuple[str, ...]
    timeout_rule: str
    terminal_semantics: str

    def applies_to(self, flow_kind: str) -> bool:
        return self.flow_kind == FLOW_BOTH or self.flow_kind == flow_kind


def _stage(code: str, flow: str, object_type: str, predecessors: Sequence[str],
           sources: Sequence[str], evidence: Sequence[str], timeout: str, terminal: str) -> StageSpec:
    return StageSpec(stage_code=code, version=STAGE_REGISTRY_VERSION, flow_kind=flow,
                     object_type=object_type, predecessors=tuple(predecessors),
                     fact_sources=tuple(sources), required_evidence=tuple(evidence),
                     timeout_rule=timeout, terminal_semantics=terminal)


#: 阶段注册表（顺序即主链顺序；分支阶段用 predecessors 表达，不靠数组顺序推断）
STAGE_REGISTRY: tuple[StageSpec, ...] = (
    _stage("submit", FLOW_BOTH, "order", (), ("order-submit", "seckill-grab"),
           ("order_id|object_ref", "金额明细", "SKU 数量", "订单创建提交"),
           "入口请求超时由各入口自定；本阶段不设业务超时",
           "落单成功=succeeded；入口拒绝=rejected；无总单但保留申请 ref=pre_order"),
    _stage("stock_reserve", FLOW_BOTH, "order", ("submit",),
           ("order-submit", "seckill-grab"),
           ("SKU/库存操作 ref", "前后状态", "操作结果"),
           "秒杀 Redis 键 TTL 见场次配置；DB 锁定随订单状态释放",
           "预占成功=succeeded；回滚/rejected 必须显式记录；跨资源不宣称原子提交"),
    _stage("coupon_hold", FLOW_BOTH, "order", ("submit",),
           ("order-submit",),
           ("券 ref", "券使用状态前后值"),
           "随订单取消/支付核销收敛",
           "未用券=not_applicable（⛔ 留空）"),
    _stage("payment_request", FLOW_BOTH, "payment_attempt", ("submit",),
           ("pay-request",),
           ("商户请求号", "渠道环境", "金额", "请求/响应摘要"),
           "渠道请求超时为外部边界，本方只记发生与结果",
           "请求成功≠支付成功"),
    _stage("payment_callback", FLOW_BOTH, "payment_attempt", ("payment_request",),
           ("pay-callback",),
           ("回调 ref", "验签结果", "渠道交易号脱敏值"),
           "通道重发决定最终到达次数",
           "到达=succeeded；验签/核对失败=rejected（与到达分开记）"),
    _stage("payment_posted", FLOW_BOTH, "order", ("payment_callback",),
           ("alipay-notify", "pay-query", "dev-ops", "ops-repair"),
           ("支付流水", "订单 0→1 条件更新", "库存实扣"),
           "以订单状态条件更新的那一发为准",
           "仅 0→1 成功的那次=succeeded；重复回调不产生第二条 succeeded"),
    _stage("message_publish", FLOW_BOTH, "message", ("submit", "payment_posted", "cancel", "after_sale"),
           ("producer",),
           ("message_id", "交换机/路由键", "发送返回结果"),
           "延迟消息 TTL 见队列配置",
           "send 返回=publish_confirm(unknown，未开 publisher confirm)；不可路由=publish_return"),
    _stage("message_consume", FLOW_BOTH, "message", ("message_publish",),
           ("consumer",),
           ("delivery_attempt_id", "处理提交/回滚", "ack 观察"),
           "容器重试上限 3 次，随后进死信",
           "handler 返回=succeeded；异常=failed 并交容器重试；ack_sent 不宣称 broker 已持久确认"),
    _stage("ship", FLOW_BOTH, "order", ("payment_posted",),
           ("admin-ship",),
           ("发货提交", "物流公司", "物流单号摘要"),
           "外部物流内部不可见，只证本方提交与回执边界",
           "后台发货提交=succeeded；物流内部状态不由本阶段推断"),
    _stage("receive", FLOW_BOTH, "order", ("ship",),
           ("member-receive",),
           ("收货确认 CAS 结果", "确认来源"),
           "自动收货天数见 oms_order_setting.auto_confirm_day",
           "CAS 成功=succeeded；并发落空=rejected"),
    _stage("cancel", FLOW_BOTH, "order", ("submit",),
           ("member-cancel", "order-timeout", "cancel-mq", "seckill-cancel-mq"),
           ("取消 ref", "关闭决定", "订单状态前后值"),
           "订单超时阈值见 oms_order_setting.normal_order_overtime",
           "CAS 0→4 成功=succeeded；落空=rejected（不静默）"),
    _stage("release", FLOW_BOTH, "order", ("cancel",),
           ("member-cancel", "order-timeout", "cancel-mq", "seckill-cancel-mq"),
           ("库存锁定释放", "优惠券解锁", "积分返还"),
           "随 cancel 同事务/同流程完成",
           "每类资源单独证明；重复取消不得二次释放"),
    _stage("after_sale", FLOW_BOTH, "return_apply", ("receive",),
           ("return-apply",),
           ("return/refund ref", "受理状态"),
           "售后处理时限见后台配置（检测规则 D1/D2）",
           "受理=succeeded；⛔ 受理≠退款完成"),
    _stage("refund_request", FLOW_BOTH, "return_apply", ("after_sale",),
           ("return-apply",),
           ("退款申请金额", "退款通道请求号"),
           "通道查询超时为外部边界",
           "申请已受理=succeeded；仅退款与退货退款由 payload 区分"),
    _stage("refund_posted", FLOW_BOTH, "return_apply", ("refund_request",),
           ("refund-channel", "ops-repair"),
           ("渠道回执", "本方入账状态", "金额核对"),
           "以本方入账成功为准",
           "入账成功=succeeded；渠道成功但本方未入账=unknown，⛔ 混为一谈"),
    _stage("stock_return", FLOW_BOTH, "return_apply", ("refund_posted",),
           ("refund-channel", "admin-return"),
           ("库存回补 ref", "政策版本", "回补/不回补决定"),
           "随售后政策执行",
           "回补/不回补/不适用显式区分；支付与库存不得互相代证"),
    _stage("reconcile", FLOW_BOTH, "order", ("payment_posted", "cancel", "refund_posted"),
           ("detector", "reconcile"),
           ("对账快照", "差异", "规则版本"),
           "对账从 eligible_at 起 300 秒（阈值与宽限不计入检测延迟）",
           "观察发现≠原始业务成功事件；保留事实发生与发现双时间"),
    _stage("repair_evidence", FLOW_BOTH, "order", ("reconcile",),
           ("detector", "ops-repair"),
           ("补证据来源", "补偿结果"),
           "可恢复补偿队列，按 evidence_key 幂等",
           "补证成功=succeeded；无法确认=unknown"),
)

STAGE_BY_CODE: dict[str, StageSpec] = {spec.stage_code: spec for spec in STAGE_REGISTRY}


class StageRegistryError(ValueError):
    """注册表自检失败（重复编码、未知前置、成环、两种流都无覆盖）。"""


def validate_registry(registry: Sequence[StageSpec] = STAGE_REGISTRY) -> None:
    """启动期自检：编码唯一、前置存在、无环、两条流都有阶段、必需证据非空。"""
    codes = [spec.stage_code for spec in registry]
    if len(codes) != len(set(codes)):
        raise StageRegistryError("阶段编码重复")
    by_code = {spec.stage_code: spec for spec in registry}
    for spec in registry:
        if not spec.required_evidence:
            raise StageRegistryError(f"{spec.stage_code} 没有必需证据")
        if spec.flow_kind not in (FLOW_BOTH, *FLOW_KINDS):
            raise StageRegistryError(f"{spec.stage_code} 的 flow_kind 非法：{spec.flow_kind}")
        for predecessor in spec.predecessors:
            if predecessor not in by_code:
                raise StageRegistryError(f"{spec.stage_code} 的前置 {predecessor} 未注册")
    for flow in FLOW_KINDS:
        if not any(spec.applies_to(flow) for spec in registry):
            raise StageRegistryError(f"{flow} 没有任何适用阶段")
    # 拓扑自检：反复剥离入度为 0 的节点，剥不完 = 有环
    remaining = {spec.stage_code: set(spec.predecessors) for spec in registry}
    while remaining:
        ready = [code for code, preds in remaining.items() if not preds]
        if not ready:
            raise StageRegistryError(f"阶段前置成环：{sorted(remaining)}")
        for code in ready:
            del remaining[code]
        for preds in remaining.values():
            preds.difference_update(ready)


def stages_for(flow_kind: str) -> tuple[StageSpec, ...]:
    if flow_kind not in FLOW_KINDS:
        raise ValueError(f"未知 flow_kind：{flow_kind}（只有 {FLOW_KINDS}）")
    return tuple(spec for spec in STAGE_REGISTRY if spec.applies_to(flow_kind))


@dataclass(frozen=True)
class StageCoverage:
    """一个阶段在本单上的覆盖读数。"""

    stage_code: str
    state: str
    present: bool
    missing_evidence: tuple[str, ...] = ()
    clock_anomaly: bool = False
    duration_seconds: float | None = None

    @property
    def unknown(self) -> bool:
        return self.state == STATE_UNKNOWN


@dataclass
class Timeline:
    flow_kind: str
    stages: list[StageCoverage] = field(default_factory=list)

    @property
    def missing_stages(self) -> list[str]:
        return [s.stage_code for s in self.stages if s.unknown]

    @property
    def anomalies(self) -> list[str]:
        return [s.stage_code for s in self.stages if s.clock_anomaly]


def _parse_time(value) -> datetime | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        return value
    text = str(value).strip()
    if not text:
        return None
    # 兼容 MySQL DATETIME(3)、ISO8601（Z 结尾）与空格分隔
    normalized = text.replace("Z", "+00:00")
    try:
        return datetime.fromisoformat(normalized)
    except ValueError:
        for fmt in ("%Y-%m-%d %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S"):
            try:
                return datetime.strptime(text, fmt)
            except ValueError:
                continue
    return None


def _stage_fact(facts: Iterable[Mapping], stage_code: str) -> Mapping | None:
    """同一阶段有多条事实时：优先 succeeded，其次最近一条；not_applicable 也保留。"""
    candidates = [f for f in facts if f.get("stage_code") == stage_code]
    if not candidates:
        return None
    succeeded = [f for f in candidates if f.get("state") == STATE_SUCCEEDED]
    pool = succeeded or candidates
    return max(pool, key=lambda f: (_parse_time(f.get("occurred_at")) or _parse_time(f.get("observed_at"))
                                    or datetime.min, str(f.get("source_event_id", ""))))


def _source_order(fact: Mapping) -> tuple:
    """来源顺序：先 observed_at（事实被记录的顺序），再 source_event_id。

    ⛔ 用 occurred_at 排序会让"时钟倒挂"在排序阶段就被抹平 —— 那正是要显式标出来的异常。
    observed_at 缺失时退回 occurred_at（老数据），仍保留稳定次序。
    """
    observed = _parse_time(fact.get("observed_at"))
    occurred = _parse_time(fact.get("occurred_at"))
    key = observed or occurred
    return (key is None, key or datetime.min, str(fact.get("source_event_id", "")))


def derive_timeline(facts: Sequence[Mapping], flow_kind: str = FLOW_NORMAL) -> Timeline:
    """把事实行折成阶段视图：缺端/倒挂的耗时回 None，缺证阶段标 unknown。

    `facts` 的字段与 `/ops/observability/orders/{id}/timeline` 返回的 stages 同形
    （stage_code / state / occurred_at / observed_at / source_event_id / trace_id）。
    """
    applicable = stages_for(flow_kind)
    picked: list[tuple[StageSpec, Mapping]] = []
    for spec in applicable:
        fact = _stage_fact(facts, spec.stage_code)
        if fact is not None:
            picked.append((spec, fact))
    # 稳定排序：按事实被记录的顺序（observed_at）排；⛔ 按 occurred_at 排会抹掉倒挂
    picked.sort(key=lambda pair: _source_order(pair[1]))

    views: list[StageCoverage] = []
    for index, (spec, fact) in enumerate(picked):
        current = _parse_time(fact.get("occurred_at"))
        next_time = None
        if index + 1 < len(picked):
            next_time = _parse_time(picked[index + 1][1].get("occurred_at"))
        duration = None
        anomaly = False
        if current is not None and next_time is not None:
            if next_time < current:
                anomaly = True
            else:
                duration = (next_time - current).total_seconds()
        state = str(fact.get("state") or STATE_UNKNOWN)
        missing = () if state in (STATE_SUCCEEDED, STATE_REJECTED, STATE_NOT_APPLICABLE,
                                  STATE_FAILED) else tuple(spec.required_evidence)
        views.append(StageCoverage(stage_code=spec.stage_code, state=state, present=True,
                                   missing_evidence=missing, clock_anomaly=anomaly,
                                   duration_seconds=duration))

    present_codes = {view.stage_code for view in views}
    for spec in applicable:
        if spec.stage_code not in present_codes:
            views.append(StageCoverage(stage_code=spec.stage_code, state=STATE_UNKNOWN,
                                       present=False, missing_evidence=tuple(spec.required_evidence)))
    # 按注册表顺序输出，前端不需要再排
    order = {spec.stage_code: i for i, spec in enumerate(applicable)}
    views.sort(key=lambda view: order[view.stage_code])
    return Timeline(flow_kind=flow_kind, stages=views)


validate_registry()
