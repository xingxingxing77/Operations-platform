# -*- coding: utf-8 -*-
"""MallOps 巡检规则注册表：五个业务域、二十四条检测规则（E2 为 alias 同源规则，另计）。

每条规则自带四件东西：只读 SQL（或显式来源）、归并指纹规则、判定档位、impl_ref。
没有 impl_ref（出处说明）的规则不许登记进表——`test_ops_detect.py` 会检查这一点。

来源分五档（`source` 字段）：
- `sql`：SQL 跑在 `ops_reader` 有读权限的表上，直接执行取数；
- `http`：复用现成的只读对账接口，不重写一套异常检测 SQL（例如 C1 走 `/internal/stock/anomalies`）；
- `metric`：读取 `ops_observation_snapshot` 的 admin 指标快照并执行窗口差分；
- `needs_grant`：检测所需表当前不在 `ops_reader` 的授权清单里，只登记、暂不执行；
  扩大数据库读权限需要另行审批。当前无规则使用此档：D3（`sms_coupon_history`）与
  D5（`ums_member`）的扩授权 G-98 / G-99+G-100 已落，二者均为 `sql`；C4 的
  `sms_flash_promotion_product_relation` 走 `http` 对账口，不需要表级授权；
- `alias`：检测面与另一条规则同源（例如 E2"取消消息未消费"实际由 A6 的超时扫描兜底，故挂到 A6）。

扩大检测范围不等于扩大执行权限：`repairable` 是规则级可行性标注；真正的起草门是
场景正白名单（`ops_scenarios.planner_action_refs`）∩ 动作注册表 `enabled` 且非只读。
"""

from __future__ import annotations

import json
from dataclasses import dataclass

#: 单条规则单次扫描的行数上限（可用配置键 `mall.ops.detect.batch` 覆盖）
DEFAULT_BATCH = 200

#: 活动指纹集合：ESCALATED(5) 也算活动 ⇒ 处于升级中的同指纹事件只归并、不新建
ACTIVE_STATUSES = (1, 2, 3, 5)


@dataclass(frozen=True)
class Rule:
    rule_id: str            # A1 / A2 / … 规则编号
    domain: str             # A 订单 / B 支付 / C 库存 / D 售后 / E 消息
    incident_type: str      # ops_incident.type 取值
    severity: int           # 1 Critical / 2 High / 3 Medium / 4 Low
    object_name: str        # 指纹第三段：受影响对象的表名
    key_field: str          # 指纹第二段取哪一列（受影响对象主键）
    source: str             # sql / http / metric / alias / needs_grant
    sql: str | None         # 只读 SELECT；source=sql 时必填，用 pymysql 命名占位符
    params: tuple[str, ...]  # SQL 用到的参名（与占位符逐一对应）
    title_tpl: str          # 事件标题模板（{列名} 从查询结果行里取）
    tier: str               # REUSABLE / NEEDS-GUARD / NEEDS-API / READ-ONLY：修复动作的可行性档位
    risk_level: int         # 0-3，数值越大风险越高
    repairable: bool        # False 表示该规则没有可执行的修复口；检测扩域不带出执行权限
    impl_ref: str           # 出处说明（仓库内代码 file:line 或档位判定依据）
    alias_of: str | None = None   # source=alias 时指向实际承载检测的那条规则
    verdict: str = "detect"       # detect / unknown_only：没有权威事实依据时不写"已修复"
    cursor_field: str = "id"      # keyset 分页的稳定唯一键（连表查询用限定名，如 h.id）
    #: True = 可变状态规则：扫完一轮后游标回到 0 重新覆盖（⛔ 单向 id 游标会把「后来才
    #: 满足时间阈值」的老对象永久跳过，2026-10-26 A1 真机现证）。
    rescan: bool = False
    owner: str = "mall-ai"  # 负责人（P4-4 覆盖闸要求非空）：默认 mall-ai 自研自维；换负责方必须在这条 Rule
    # 的构造处显式写明，不许靠改默认值顺手带翻全部规则。
    #: 信号来源：sql/http/metric/log/trace。None = 沿用 `source` 的旧行为（sql/http 两档），
    #: 因此 20 条存量规则一条都不用改（C-P1）。
    source_kind: str | None = None
    #: 指标/日志/链路检测器的时间窗口（秒）；None = 不适用/未声明（C-P1 只登记字段，不消费）
    window_seconds: int | None = None
    #: 指标/日志/链路检测器的阈值；None = 不适用/未声明（C-P1 只登记字段，不消费）
    threshold: float | None = None
    #: 为什么这条规则必须直连数据库而不是走 Java 只读接口（A-P4）；source=sql 必填，
    #: 非 SQL 来源保持 None。登记与审计口径见 docs/backend/ops-data-paths.md。
    data_path_reason: str | None = None


RULES: tuple[Rule, ...] = (
    Rule(
        rule_id="A1", domain="A", incident_type="PAY_ORDER_MISMATCH", severity=2,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, member_id, pay_amount, total_amount, pay_type, create_time"
            " FROM oms_order"
            " WHERE status = 0 AND delete_status = 0 AND pay_type > 0"
            "   AND create_time < NOW() - INTERVAL %(grace)s MINUTE"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("grace", "batch"),
        title_tpl="支付迟到：订单 {order_sn} 通道已成功但本地仍待支付",
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref="Plan1/02 §1.2-A1 + Plan1/08 A-1（PortalPaymentDao.xml:14-22 入账闸门）",
        rescan=True,
        data_path_reason=(
            "本地支付批次扫描要按时间窗找已付却未入账的候选集，Java 查单口只按订单号查单点，没有批量窗口扫描能力"
        ),
    ),
    Rule(
        rule_id="A2", domain="A", incident_type="PAID_ORDER_CLOSED", severity=2,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, status, payment_time, pay_amount FROM oms_order"
            " WHERE status IN (4, 5) AND delete_status = 0 AND payment_time IS NOT NULL"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="已付款却被关：订单 {order_sn}（status={status}）存在支付事实",
        tier="NEEDS-API", risk_level=2, repairable=False,
        impl_ref="Plan1/08 A-2（后台关单只许 status=0：OmsOrderServiceImpl.java:114,126；现仓无撤销关闭+退款写口）",
        rescan=True,
        data_path_reason=(
            "已付款却被关单要按状态组合全表找矛盾行，Java 侧只有单订单时间线且需 admin 登录态"
        ),
    ),
    Rule(
        rule_id="A4", domain="A", incident_type="RECEIVE_STATE_CONFLICT", severity=3,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, status, confirm_status, receive_time FROM oms_order"
            " WHERE status = 3 AND delete_status = 0"
            "   AND (confirm_status IS NULL OR confirm_status <> 1 OR receive_time IS NULL)"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="收货状态矛盾：订单 {order_sn} 已完成但收货确认缺失",
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref="Plan1/08 A-4 + MO-A4（2026-10-19）：reconcile_receive_status 已 enabled，"
                 "portal CAS 写口在位；P1-3 起进场景正白名单（执行仍须审批/独立复核）",
        data_path_reason=(
            "收货状态冲突要按时间窗扫全部订单比对状态列，Java 没有内部批量扫描接口"
        ),
    ),
    Rule(
        rule_id="A5", domain="A", incident_type="SOFT_DELETED_ACTIVE_ORDER", severity=2,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, status, delete_status FROM oms_order"
            " WHERE delete_status = 1 AND (status IS NULL OR status NOT IN (3, 4))"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="进行中单被软删：订单 {order_sn}（status={status}）",
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref="Plan1/08 A-5 + MO-WRAP-W2（2026-10-20）：restore_order_visibility 已 enabled"
                 "（反向门 + CAS）；P1-3 起进场景正白名单",
        data_path_reason=(
            "软删除但仍活跃的订单要全表排查 delete_status 与 status 组合，Java 无对应内部扫描接口"
        ),
    ),
    Rule(
        rule_id="A6", domain="A", incident_type="TIMEOUT_UNPAID_NOT_CANCELLED", severity=3,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, status, pay_type, order_type, create_time FROM oms_order"
            " WHERE status = 0 AND delete_status = 0 AND IFNULL(order_type, 0) = 0"
            "   AND create_time < NOW() - INTERVAL %(timeout)s MINUTE"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("timeout", "batch"),
        title_tpl="超时未付单未被关：订单 {order_sn}（超时任务应已收尾）",
        tier="REUSABLE", risk_level=1, repairable=True,
        impl_ref="Plan1/08 A-3（cancelTimeOutOrder OmsPortalOrderServiceImpl.java:415-442；触发口 dev-only 待 M11 转正）",
        data_path_reason=(
            "超时未支付未关单要按创建时间窗批扫，Java 只有单订单查询，不提供时间窗扫描"
        ),
    ),
    Rule(
        rule_id="B3", domain="B", incident_type="REFUND_NOT_INITIATED", severity=2,
        object_name="oms_order_return_apply", key_field="id", source="sql",
        sql=(
            "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no FROM oms_order_return_apply"
            " WHERE status = 1 AND refund_status IS NULL AND refund_trade_no IS NULL"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="退货已受理但退款未发起：售后单 {id}（order_sn={order_sn}）",
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref="Plan1/08 B-3（AlipayRefundServiceImpl.java:64-124 编排齐；🔴 通道未验 alipay.refund.enabled=false）",
        data_path_reason=(
            "退款未发起要按时间窗扫全部售后申请，Java 没有内部批量售后扫描接口"
        ),
    ),
    Rule(
        rule_id="B4", domain="B", incident_type="REFUND_STATUS_UNKNOWN", severity=3,
        object_name="oms_order_return_apply", key_field="id", source="sql",
        sql=(
            "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no, create_time"
            " FROM oms_order_return_apply"
            " WHERE refund_status = 0 AND create_time < NOW() - INTERVAL %(unknown_hours)s HOUR"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("unknown_hours", "batch"),
        title_tpl="退款结果未知挂账：售后单 {id}（refund_status=0 超窗）",
        tier="REUSABLE", risk_level=2, repairable=True, verdict="unknown_only",
        impl_ref="Plan1/08 B-4 + MO-R9（2026-10-28）：reconcile_refund_status 已 enabled"
                 "（通道查询 TRUE→1/FALSE→2，查不到保持 unknown）；P1-3 起进场景正白名单，"
                 "但 unknown 仍是合法终态，⛔ 不猜成功",
        data_path_reason=(
            "退款状态未知要扫全部处理中的售后单，Java 没有内部批量售后扫描接口"
        ),
    ),
    Rule(
        rule_id="B6", domain="B", incident_type="REFUND_DONE_STILL_PROCESSING", severity=3,
        object_name="oms_order_return_apply", key_field="id", source="sql",
        sql=(
            "SELECT id, order_id, order_sn, status, refund_status, handle_time"
            " FROM oms_order_return_apply"
            " WHERE refund_status = 1 AND status = 1 AND handle_time IS NULL"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="退款已到账仍挂处理中：售后单 {order_sn}（refund_status=1，status={status}）",
        tier="READ-ONLY", risk_level=0, repairable=False, verdict="detect",
        impl_ref="M8 子批 A（2026-10-18 用户令「按推荐做」）· 01 §5 场景 C 实况 = markRefundSuccessOnce"
                 " 只 SET refund_status（PortalPaymentDao.xml:41-46），apply.status/handle_time 无推进者；"
                 " 收口走 close_refund_request（08 B-5，L3 审批链）⇒ 检测只读、⛔ 本格不挂执行权",
        data_path_reason=(
            "退款成功仍挂处理中要按状态组合全表扫矛盾行，Java 只有单订单售后子集"
        ),
    ),
    Rule(
        rule_id="C1", domain="C", incident_type="STOCK_LOCK_LEDGER_MISMATCH", severity=2,
        object_name="pms_sku_stock", key_field="skuId", source="http",
        sql=None, params=(),
        title_tpl="账面已坏：SKU {skuCode}（stock={stock} lock_stock={lockStock}）",
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref=(
            "Plan1/08 C-1（只读复用 /internal/stock/anomalies，StockReconcileController.java:43；"
            "D104-1 写半 /internal/ops/reconcile/stock-lock-ledger 已启用；sku 98/102 硬跳过）"
        ),
    ),
    Rule(
        rule_id="C2", domain="C", incident_type="SECKILL_STOCK_MISMATCH", severity=3,
        object_name="sms_flash_promotion_product_relation", key_field="seckillGoodsId", source="http",
        sql=None, params=(),
        title_tpl="秒杀库存不一致：关联 {seckillGoodsId}（{reason}）",
        tier="REUSABLE", risk_level=1, repairable=True,
        impl_ref="Plan1/08 C-2 + MO-M2d：检测面 = admin 只读对账口 GET /internal/seckill/stock/mismatches"
                 "（InternalSeckillStockController；Redis↔DB 两侧比对无法用 SQL 表达，照 C-1 的 http 形制）",
    ),
    Rule(
        rule_id="C4", domain="C", incident_type="LOW_STOCK", severity=4,
        object_name="pms_sku_stock", key_field="id", source="sql",
        sql=(
            "SELECT id, sku_code, product_id, stock, lock_stock FROM pms_sku_stock"
            " WHERE stock <= %(threshold)s"
            " ORDER BY stock ASC, id LIMIT %(batch)s"
        ),
        params=("threshold", "batch"),
        title_tpl="可售库存过低：SKU {sku_code}（stock={stock}）",
        tier="READ-ONLY", risk_level=0, repairable=False,
        impl_ref="Plan1/08 C-4（low_stock 列无告警逻辑 ⇒ 阈值走 mall.ops.detect.low-stock-threshold）",
        data_path_reason=(
            "低库存要按配置阈值扫全部 SKU，Java 库存异常口只返回负库存，不返回阈值以下全集"
        ),
    ),
    Rule(
        rule_id="D1", domain="D", incident_type="RETURN_HANDLE_OVERDUE", severity=3,
        object_name="oms_order_return_apply", key_field="id", source="sql",
        sql=(
            "SELECT id, order_id, order_sn, status, create_time FROM oms_order_return_apply"
            " WHERE status = 0 AND create_time < NOW() - INTERVAL %(overdue_days)s DAY"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("overdue_days", "batch"),
        title_tpl="退货待处理超期：售后单 {id}（挂起超 {overdue_days} 天）",
        rescan=True,
        tier="REUSABLE", risk_level=2, repairable=True,
        impl_ref="Plan1/08 D-1 + MO-WRAP-W3（2026-10-20）：handle_return_apply 已 enabled"
                 "（事务 + status=0/金额门 + handle_man=ops:<execId>）；P1-3 起进场景正白名单",
        data_path_reason=(
            "售后退款超期要按申请时间窗批扫，Java 只有单订单时间线且需 admin 登录态"
        ),
    ),
    Rule(
        rule_id="D3", domain="D", incident_type="COUPON_NOT_RETURNED", severity=3,
        object_name="sms_coupon_history", key_field="id", source="sql",
        sql=(
            "SELECT h.id, h.member_id, h.coupon_id, h.order_id, h.order_sn"
            " FROM sms_coupon_history h JOIN oms_order o ON o.id = h.order_id"
            " WHERE h.use_status = 1 AND o.status = 4"
            " ORDER BY h.id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="券未回退：核销记录 {id}（order_sn={order_sn}）",
        cursor_field="h.id",
        tier="REUSABLE", risk_level=1, repairable=True,
        impl_ref="Plan1/08 D-3 + MO-M2d 扩授权 G-98：取消链（会员/超时）都应回退券 ⇒"
                 " 已核销（use_status=1）而订单已关闭（status=4）= 回退被漏；归还口 return_coupon_by_order 已启用",
        data_path_reason=(
            "券未回退要券历史与订单状态跨表对账，Java 没有内部等价联表判定接口"
        ),
    ),
    Rule(
        rule_id="D5", domain="D", incident_type="POINTS_LEDGER_MISSING", severity=3,
        object_name="ums_member", key_field="id", source="sql",
        sql=(
            "SELECT m.id, m.username, m.integration FROM ums_member m"
            " WHERE IFNULL(m.integration, 0) <> 0"
            "   AND NOT EXISTS (SELECT 1 FROM ums_integration_change_history h WHERE h.member_id = m.id)"
            " ORDER BY m.id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="积分有值无明细：会员 {id}（integration={integration}）",
        cursor_field="m.id",
        tier="READ-ONLY", risk_level=3, repairable=False,
        impl_ref="Plan1/08 D-5 + 决策 8.51 + MO-M2d 扩授权 G-99/G-100：明细账零写入者 ⇒"
                 " 有积分值而无任何明细行 = 账不可追溯（每会员一枚指纹归并；READ-ONLY，⛔ 不自动改分）",
        data_path_reason=(
            "积分流水缺失要会员余额与积分明细跨表 NOT EXISTS 对账，Java 没有等价跨表接口"
        ),
    ),
    Rule(
        rule_id="D6", domain="D", incident_type="RETURN_REFUND_MISMATCH", severity=2,
        object_name="oms_order_return_apply", key_field="id", source="sql",
        sql=(
            "SELECT id, order_id, order_sn, status, refund_status, refund_trade_no, handle_time"
            " FROM oms_order_return_apply"
            " WHERE status = 2 AND refund_status IS NULL AND refund_trade_no IS NULL"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="售后已完成但退款事实缺失：售后单 {id}（order_sn={order_sn}）",
        tier="READ-ONLY", risk_level=0, repairable=False,
        impl_ref="Plan1/08 D-6（只读并列展示，unknown 不美化）",
        data_path_reason=(
            "售后退款金额不一致要批量扫售后单状态，Java 只有单订单时间线，不能承担批量判定"
        ),
    ),
    Rule(
        rule_id="E1", domain="E", incident_type="ES_SYNC_FAIL_PENDING", severity=4,
        object_name="pms_es_sync_fail_log", key_field="product_id", source="sql",
        sql=(
            "SELECT id, product_id, fail_reason, attempted_action, attempts, last_error, status, create_time"
            " FROM pms_es_sync_fail_log WHERE status = 'PENDING'"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("batch",),
        title_tpl="ES 同步失败账未收：商品 {product_id}（attempts={attempts}）",
        tier="REUSABLE", risk_level=1, repairable=True,
        impl_ref="Plan1/08 E-1（InternalProductIndexSyncController.java:52 → replayPending）",
        data_path_reason=(
            "ES 同步失败账要按 PENDING 批量扫描；Java 列表口已存在，本轮按 A-P4 裁决只登记不改执行路径"
        ),
    ),
    Rule(
        rule_id="E2", domain="E", incident_type="CANCEL_MESSAGE_NOT_CONSUMED", severity=3,
        object_name="oms_order", key_field="id", source="alias",
        sql=None, params=(),
        title_tpl="取消消息未消费：订单 {order_sn}（A-3 扫描兜底）",
        tier="REUSABLE", risk_level=1, repairable=True, alias_of="A6",
        impl_ref="Plan1/08 E-2（DLQ 无消费者，RabbitMqConfig.java:70,152 ⇒ 检测面 = A-3 扫描兜底）",
    ),
    Rule(
        rule_id="A7", domain="A", incident_type="ORDER_IDEMPOTENCY_SUSPECT", severity=3,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT o2.id, o2.order_sn, o2.member_id, o2.pay_amount, o2.create_time,"
            " o1.id AS dup_of_id, o1.order_sn AS dup_of_sn,"
            " TIMESTAMPDIFF(SECOND, o1.create_time, o2.create_time) AS gap_seconds"
            " FROM oms_order o1"
            " JOIN oms_order o2 ON o2.member_id = o1.member_id AND o2.pay_amount = o1.pay_amount"
            "   AND o2.id > o1.id"
            " WHERE o1.delete_status = 0 AND o2.delete_status = 0 AND o2.pay_type > 0"
            "   AND TIMESTAMPDIFF(SECOND, o1.create_time, o2.create_time) BETWEEN 0 AND %(dup_window)s"
            "   AND EXISTS (SELECT 1 FROM oms_order_item x JOIN oms_order_item y"
            "        ON y.order_id = o2.id AND y.product_id = x.product_id WHERE x.order_id = o1.id)"
            " ORDER BY o2.id LIMIT %(batch)s"
        ),
        params=("dup_window", "batch"),
        title_tpl="下单幂等疑点：订单 {order_sn} 与 {dup_of_sn} 在 {gap_seconds}s 内同会员同商品重复下单",
        tier="NEEDS-GUARD", risk_level=1, repairable=False,
        impl_ref="P4-1 + docs/api/member-order.md §8.2（OrderSubmitIdempotentGuard SETNX TTL 120s："
                 "守卫有效期内同会员同商品再出新一单 = 守卫失效面）+ Plan1/08 A-6",
        cursor_field="o2.id", rescan=True,
        data_path_reason=(
            "下单幂等疑似重复要订单表自连接并关联商品明细跨表对账，Java 没有等价聚合接口"
        ),
    ),
    Rule(
        rule_id="A8", domain="A", incident_type="UNSHIPPED_OVER_SLA", severity=3,
        object_name="oms_order", key_field="id", source="sql",
        sql=(
            "SELECT id, order_sn, member_id, create_time"
            " FROM oms_order"
            " WHERE status = 1 AND delete_status = 0"
            "   AND create_time < NOW() - INTERVAL %(sla_days)s DAY"
            " ORDER BY id LIMIT %(batch)s"
        ),
        params=("sla_days", "batch"),
        title_tpl="发货超期：订单 {order_sn} 已付款停在第 1 状态（待发货）超过发货 SLA（{create_time} 下单）",
        tier="NEEDS-API", risk_level=1, repairable=False,
        impl_ref="Plan1/08 A-6（flag_stale_unshipped 只读 → urge_merchant_delivery 的通知面无订单通知实现，缺通道）",
        rescan=True,
        data_path_reason=(
            "发货超期要按付款时间窗扫全部待发货订单，Java 只有单订单时间线且需 admin 登录态"
        ),
    ),
    Rule(
        rule_id="E3", domain="E", incident_type="DLQ_BACKLOG", severity=3,
        object_name="rabbitmq_queue", key_field="queue", source="http",
        sql=None, params=(),
        title_tpl="死信积压：队列 {queue} 积压 {messages} 条（刻意无消费者，A-3 兜底之外的第二只眼）",
        tier="READ-ONLY", risk_level=1, repairable=False,
        impl_ref="P4-1 + mall-portal RabbitMqConfig（mall.order.cancel.failed / mall.seckill.cancel.failed"
                 " 刻意无消费者，Plan1/08 C-3/E-2）⇒ 经 RabbitMQ 管理口只读探积压，修复面 = 人工消费",
    ),
    Rule(
        rule_id="M1", domain="E", incident_type="HTTP_5XX_RATE_HIGH", severity=2,
        object_name="service", key_field="object_id", source="metric",
        sql=None, params=(),
        title_tpl="HTTP 5xx 率超阈值：{server_error_rate:.4f} > {threshold:.4f}"
                  "（窗口 {window_seconds}s，{server_errors_delta}/{total_delta}）",
        tier="READ-ONLY", risk_level=1, repairable=False,
        impl_ref="方案/检测面与告警治理/00-方案总览.md §7 C-P3；"
                 "jobs/ops_detect.py 按快照 object_id 读取两次同对象快照",
        source_kind="metric", window_seconds=120, threshold=0.05,
    ),
    Rule(
        rule_id="M2", domain="E", incident_type="HTTP_P99_HIGH", severity=2,
        object_name="service", key_field="object_id", source="metric",
        sql=None, params=(),
        title_tpl="HTTP 窗口 p99 超阈值：{window_p99_ms:.1f}ms > {threshold_ms:.1f}ms"
                  "（N={histogram_samples_delta}，rank={target_rank}）",
        tier="READ-ONLY", risk_level=1, repairable=False,
        impl_ref="方案/检测面与告警治理/00-方案总览.md §7 C-P3；"
                 "同一 object_id 两次快照的有限桶累计差分，不使用快照 p95/p99",
        source_kind="metric", window_seconds=120, threshold=1000.0,
    ),
    Rule(
        rule_id="M3", domain="E", incident_type="DATASOURCE_POOL_EXHAUSTED", severity=2,
        object_name="service", key_field="object_id", source="metric",
        sql=None, params=(),
        title_tpl="数据库连接池耗尽：active={active} max={max} waiting={waiting}"
                  " utilization={pool_utilization:.4f}",
        tier="READ-ONLY", risk_level=1, repairable=False,
        impl_ref="方案/检测面与告警治理/00-方案总览.md §7 C-P3；"
                 "取最新 admin 快照的 datasource 瞬时值",
        source_kind="metric", window_seconds=120, threshold=0.9,
    ),
    Rule(
        rule_id="M4", domain="E", incident_type="REDIS_MEMORY_HIGH", severity=2,
        object_name="service", key_field="object_id", source="metric",
        sql=None, params=(),
        title_tpl="Redis 内存占用超阈值：{redis_memory_utilization:.4f} > {threshold:.4f}"
                  "（used_memory={used_memory} maxmemory={maxmemory} 字节）",
        tier="READ-ONLY", risk_level=1, repairable=False,
        impl_ref="方案/Redis缓存防护/00-方案总览.md 第 5 节末 R-P8；"
                 "取最新 admin 快照的 redis 瞬时值（used_memory/maxmemory 字节）",
        source_kind="metric", window_seconds=120, threshold=0.7,
    ),
)

RULES_BY_ID: dict[str, Rule] = {r.rule_id: r for r in RULES}

#: 检测信号的五种来源。sql/http/metric 已有执行器；log/trace 留待后续批次。
SOURCE_KINDS = ("sql", "http", "metric", "log", "trace")
#: 本轮真正有执行器的来源；其余一律报 `unsupported`，⛔ 不计成功。
EXECUTABLE_SOURCE_KINDS = ("sql", "http", "metric")


def source_kind_of(rule: Rule) -> str:
    """有效信号来源：显式 `source_kind` 优先；未声明时按旧 `source` 推断（http→http，其余→sql）。"""
    if rule.source_kind:
        return rule.source_kind
    return "http" if rule.source == "http" else "sql"

#: 这些事件的检测行主键是售后单 id（不是订单 id）：诊断的 apply_id 参数由此映射。
_APPLY_ID_INCIDENT_TYPES = frozenset({
    "REFUND_NOT_INITIATED", "REFUND_STATUS_UNKNOWN", "REFUND_DONE_STILL_PROCESSING",
    "RETURN_HANDLE_OVERDUE", "RETURN_REFUND_MISMATCH",
})
#: 这些事件的检测行主键是 SKU id（C1/C4 的受影响对象是库存行）。
_SKU_ID_INCIDENT_TYPES = frozenset({"STOCK_LOCK_LEDGER_MISMATCH", "LOW_STOCK"})
#: 这些事件的检测行带订单 id（券历史/售后单）。
_ORDER_ID_INCIDENT_TYPES = frozenset({"COUPON_NOT_RETURNED"}) | _APPLY_ID_INCIDENT_TYPES


def _positive_int(value) -> int | None:
    if isinstance(value, str) and value.strip().isdigit():
        value = int(value.strip())
    if isinstance(value, int) and not isinstance(value, bool) and value > 0:
        return value
    return None


def incident_object_hints(incident_type: str | None, payloads) -> dict:
    """从 detector 证据快照里映射出诊断要用的对象 id（seckill_goods_id / apply_id / sku_id）。

    生产 incident 表只有 order_id/order_sn 两列；C2 的秒杀关联 id、售后单的 apply_id、
    C1/C4 的 sku id 都只在证据快照的 `row` 里。缺这张映射，调查员拿不到参数，
    只能把“读不到”记成 missing。纯函数，DB 读取由调用方负责（便于单测）。
    """
    hints: dict = {}
    if not incident_type:
        return hints
    for payload in payloads or ():
        if isinstance(payload, bytes):
            try:
                payload = payload.decode("utf-8")
            except UnicodeDecodeError:
                continue
        if isinstance(payload, str):
            try:
                payload = json.loads(payload)
            except (ValueError, TypeError):
                continue
        if not isinstance(payload, dict):
            continue
        row = payload.get("row")
        if not isinstance(row, dict):
            continue
        if incident_type == "SECKILL_STOCK_MISMATCH":
            sid = _positive_int(row.get("seckillGoodsId")
                                or row.get("seckill_goods_id") or row.get("id"))
            if sid:
                hints["seckill_goods_id"] = sid
        if incident_type in _SKU_ID_INCIDENT_TYPES:
            sku = _positive_int(row.get("id"))
            if sku:
                hints["sku_id"] = sku
        if incident_type in _APPLY_ID_INCIDENT_TYPES:
            apply_id = _positive_int(row.get("id"))
            if apply_id:
                hints["apply_id"] = apply_id
        if incident_type in _ORDER_ID_INCIDENT_TYPES:
            order_id = _positive_int(row.get("order_id"))
            if order_id:
                hints["order_id"] = order_id
            order_sn = row.get("order_sn")
            if isinstance(order_sn, str) and order_sn.strip():
                hints["order_sn"] = order_sn.strip()
    return hints


def fingerprint(rule: Rule, row: dict) -> str:
    """归并指纹 = `{rule_id}:{受影响对象主键}:{对象表名}`。

    第二段取主键列（`key_field`）；metric 规则的快照必须提供真实 `object_id`，
    证据引用同时写成 `service:{object_id}`，不同对象因此不会归并到同一事件。
    """
    key = row.get(rule.key_field)
    return f"{rule.rule_id}:{key}:{rule.object_name}"
