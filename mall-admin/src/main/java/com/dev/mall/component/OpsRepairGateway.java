package com.dev.mall.component;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.feign.PortalOpsClient;
import com.dev.mall.ops.ActionRegistry;
import com.dev.mall.dto.OmsUpdateStatusParam;
import com.dev.mall.dto.PortalRefundResult;
import com.dev.mall.service.OmsOrderReturnApplyService;
import com.dev.mall.service.OmsOrderService;
import com.dev.mall.service.ProductIndexSyncService;
import com.dev.mall.service.SeckillStockAdminService;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * MallOps 修复执行网关（卡 M7；02 §3.4 执行时序 / §3.5 崩溃超时恢复协议 / 03 §4.1 状态转移表 / §4.3 状态字典）。
 *
 * <p>本件是**编排**：审批已完成后，把「计划转执行态 + 创建并冻结执行记录 + 调 portal + 独立验证 + 计划/事件终态回写」
 * 串成一条链，全程写 {@code ops_repair_execution} 与 {@code ops_audit_event}。⛔ 本件不自己判 {@code RESOLVED}
 * ——终态只由 {@link OpsRepairVerifier} 的读数派生（卡 M7「本卡禁做」）。
 *
 * <p>🔴 五条硬纪律的落法：
 * <ul>
 *   <li><b>短事务</b>：执行态迁移 + 执行记录冻结 + attempt 审计在**一个短事务**里提交（{@code autoCommit=false}，
 *       ⛔ 不用 Spring {@code @Transactional}——Feign 不在事务内）；提交后才发起 Feign，⛔ 不持执行行锁等外部调用。</li>
 *   <li><b>摘要单一事实源</b>：命令摘要只调 {@code ops_compute_command_digest(plan_id)} 重算比对（与审批同一枚），
 *       ⛔ Java 另写一套规范化（v1.13 十轮⑩）。因此 {@code params_digest} 冻结的就是这一枚读数，
 *       {@code params_snapshot} 冻结的是计划行里 {@code params} 的**原字节文本**（MySQL 规范 JSON 存储，字段序稳定）。
 *       ⇒ 🟠 与任务书里「Java 侧固定字段序 JSON」的口径不同：改成 Java 侧拼 JSON 就等于开第二套规范化，
 *       那正是「审批 A 执行 B」的口子，故按「摘要同源」优先。</li>
 *   <li><b>计划状态只走两枚过程</b>：批准走 {@code ops_approve_plan}（不在本件），其余迁移一律
 *       {@code ops_plan_transition}（{@code ops_writer_admin} 对 plan 无 UPDATE，⛔ 想直写也写不动）。</li>
 *   <li><b>审计身份两轨</b>：执行链的服务轨固定 {@code svc:gateway} / {@code svc:recovery-worker}，细节写 {@code detail}；
 *       发起该次执行的登录人写进 {@code detail.operator}，⛔ 后台动作不冒充登录用户名（03 §3.6 v1.16）。</li>
 *   <li><b>审计幂等键文法</b>：执行链一律 {@code exec:{execution_id}:{phase}:{fence}}，
 *       {@code phase ∈ attempt | success | failure | recovery | pending}（03 §3.6 v1.16 + 🔴 R6 登记 {@code pending}：
 *       「仍在 RECOVERING 等异步动作排空」这一类既不是终局 failure 也不是领取 recovery，原写法 {@code async} 在文法外）。
 *       ⛔ 不新增第六种写法。</li>
 *   <li><b>fencing</b>：所有执行状态更新都是条件更新（{@code WHERE id=? AND status=? AND fence=?}）；
 *       恢复先**成功领取**（条件更新 + {@code fence+1} + {@code recovery_owner}）才允许下结论，⛔ 未收回授权前只能保持
 *       {@code RECOVERING}（读超时 ≠ 远端操作已终止）。</li>
 * </ul>
 *
 * <p>🟠 <b>缺配置起不来是刻意的 fail-loud</b>：{@code mall.ops.repair.precheck-secret} 用**不带默认值**的
 * {@code @Value}——本仓 yml 里没有这一键（真值只在 Nacos/环境变量），缺了会直接启动失败。
 * ⛔ 不许硬编码密钥、⛔ 不许在代码里塞一个弱默认值。同理本类整枚门控
 * {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭时本件不注册 ⇒ 也就不会去要这个密钥。
 *
 * <p>⚠️ 连带影响（留给下一棒 M7b-2b）：既有的三枚 admin IT（{@code ActionRegistryIT}/{@code OpsDiagnosisIT}/
 * {@code OpsTraceTimelineIT}）把 {@code mall.ops.enabled} 打开 ⇒ 它们现在还必须显式提供
 * {@code mall.ops.repair.precheck-secret}，否则上下文起不来（默认门禁不含 IT，故不影响 `mvn -o test`）。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairGateway implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsRepairGateway.class);

    /** 审计身份：服务轨（03 §3.6 v1.16）——⛔ 不冒充登录用户名。 */
    public static final String SVC_GATEWAY = "svc:gateway";
    public static final String SVC_VERIFIER = "svc:verifier";
    public static final String SVC_RECOVERY_WORKER = "svc:recovery-worker";

    /** 计划状态码（03 §4.3）。 */
    public static final int PLAN_READY = 1;
    public static final int PLAN_PRECHECKED = 2;
    public static final int PLAN_APPROVED = 4;
    public static final int PLAN_EXECUTING = 5;
    public static final int PLAN_VERIFYING = 6;
    public static final int PLAN_RESOLVED = 7;
    public static final int PLAN_FAILED = 8;
    public static final int PLAN_ESCALATED = 9;
    public static final int PLAN_STALE = 10;

    /** 执行状态码（03 §4.3）。 */
    public static final int EXEC_EXECUTING = 1;
    public static final int EXEC_VERIFYING = 2;
    public static final int EXEC_RECOVERING = 3;
    public static final int EXEC_VERIFIED = 4;
    public static final int EXEC_FAILED = 5;
    public static final int EXEC_ESCALATED = 6;

    private static final int INCIDENT_IN_PROGRESS = 2;
    private static final int INCIDENT_WAITING_REPAIR = 3;
    private static final int INCIDENT_RESOLVED = 4;
    private static final int INCIDENT_ESCALATED = 5;

    /** 结果信封 code（本仓统一失败体 = HTTP 200 + body code；423 = L3 具名句柄）。 */
    public static final long CODE_ACCEPTED = 202L;
    public static final long CODE_NOT_FOUND = 404L;
    public static final long CODE_CONFLICT = 409L;
    public static final long CODE_RISK_FORBIDDEN = 423L;
    public static final long CODE_SERVER_ERROR = 500L;

    private final DataSource dataSource;
    private final OpsRepairVerifier verifier;
    private final PortalOpsClient portalOpsClient;
    /** 动作注册表（唯一真源）：执行侧**独立**复核「动作已注册且已启用」（与 precheck 那半正交）。 */
    private final ActionRegistry actionRegistry;
    /** 秒杀余量重推动作（C-2）的执行口：本动作的写口就在 mall-admin 内（⛔ 不经 portal / ⛔ 不发 HTTP）。 */
    private final SeckillStockAdminService seckillStockAdminService;
    /** ES 失败账重放动作（E-1）的执行口：同在 mall-admin 内（`InternalProductIndexSyncController` 是 admin 自己的 internal 口）。 */
    private final ProductIndexSyncService productIndexSyncService;
    /** 🔴 MO-WRAP-R1：A-5「恢复被误软删的进行中单」的执行件 —— 同在 admin 内，⛔ 不经 portal、⛔ 不发 HTTP。 */
    private final OmsOrderService omsOrderService;
    /** 🔴 MO-WRAP-W3：D-1「处理退货申请（确认退货 0→1）」的执行件 —— 同在 admin 内（11-2 写口），⛔ 不经 portal。 */
    private final OmsOrderReturnApplyService returnApplyService;

    /**
     * 🔴 网关**已落端点**的动作 → 执行器 路由表（MO-M10d 把隐式写死显式化；**本批泛化为分派**）。
     *
     * <p>此前路由是**隐式**的：{@code :362} 无条件调 {@code portalOpsClient.reconcileOrderPayment} ⇒ 多启用一个动作
     * 就会被**误送到支付端点**。现改为「动作 → 执行器」显式分派，未登记执行器的动作一律 fail-closed
     * （②-1 守卫 ⇒ {@code 409 OPS_ACTION_NO_EXECUTOR}，零副作用）。
     * 🟠 偏离：路由表暂落在**代码**里（逐个动作随 §B2 端点落定后补），⛔ 不改 FROZEN 的 {@code Plan1/04}。
     */
    private static final String ACTION_RECONCILE_ORDER_PAYMENT = "reconcile_order_payment";
    private static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";
    /** C-2（`reconcile_seckill_stock`）：目标主键在计划 params 里叫 `relation_id`，执行口收 `seckillGoodsId`。 */
    private static final String ACTION_RECONCILE_SECKILL_STOCK = "reconcile_seckill_stock";
    /** E-1（`replay_es_sync_failure`）：失败账重放（params 只有 `limit`）。 */
    private static final String ACTION_REPLAY_ES_SYNC_FAILURE = "replay_es_sync_failure";
    /**
     * A-3（`run_timeout_cancel_sweep`）：本动作**没有单目标**（批量扫描超时未付单）⇒ 计划 params 只有
     * `batch_limit`，`order_id`/`relation_id` 都抽不到（`execution.order_id` 落 NULL 是预期，⟦⛔ 报错⟧）。
     */
    private static final String ACTION_RUN_TIMEOUT_CANCEL_SWEEP = "run_timeout_cancel_sweep";
    /**
     * C-1（{@code reconcile_stock_lock_ledger}，MO-M11-6b / D104-1）：锁定账修复。目标主键在计划 params 里叫
     * {@code sku_id}（= {@code pms_sku_stock.id）}，同样冻结进 {@code ops_repair_execution.order_id} 那一列
     * （列名沿用，语义 = 目标对象主键，与 C-2 的 {@code relation_id} 同族）。
     */
    /**
     * G-1（{@code close_paid_order}，MO-M12a-1/M12a-2）：已支付订单**收口**（M12 工作流 S5）。
     * 执行口在 portal 的订单收口控制器（⛔ 不是 §B2 原有那两口）。
     */
    private static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";

    private static final String ACTION_RECONCILE_STOCK_LOCK_LEDGER = "reconcile_stock_lock_ledger";

    private static final String ACTION_RECONCILE_ORDER_STOCK_DELTA = "reconcile_order_stock_delta";

    private static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    /** 🔴 MO-WRAP-R1：券配额对账回写（D-4）。此前**没有**网关执行器 ⇒ 翻 enabled 会落 `OPS_ACTION_NO_EXECUTOR`。 */
    private static final String ACTION_RECONCILE_COUPON_QUOTA = "reconcile_coupon_quota";
    /** 🔴 MO-WRAP-R1：A-5 恢复可见性。此前全仓 main 零命中（只有业务方法，没有受控口）。 */
    private static final String ACTION_RESTORE_ORDER_VISIBILITY = "restore_order_visibility";
    /** 🔴 MO-WRAP-W3：D-1 处理退货申请（确认退货 0→1，params: apply_id / return_amount / company_address_id）。 */
    private static final String ACTION_HANDLE_RETURN_APPLY = "handle_return_apply";
    /** 🔴 MO-WRAP-W4：B-4 退款结果对账（params: apply_id；执行口在 portal，读通道权威读数回填）。 */
    private static final String ACTION_RECONCILE_REFUND_STATUS = "reconcile_refund_status";
    /**
     * 🔴 MO-WRAP-W5（D-1 本地桩形状档）：B-3 执行已批准的退款。执行链 = 本模块
     * {@code OmsOrderReturnApplyService#refund} → Feign → portal `/internal/returnApply/{id}/refund`
     * （状态门/物流单号门/金额门/幂等号 bindRefundTrade 全在 portal 侧）。
     * 🔴 enabled 保持 false（REFUND_CHANNEL_UNVERIFIED）：本执行器只服务**本地桩形状档**，
     * 真通道凭据配齐前不许翻档。业务门拒绝（Asserts.fail ⇒ 异常）是**明确拒绝**，⛔ 不许落 RECOVERING。
     */
    private static final String ACTION_EXECUTE_APPROVED_REFUND = "execute_approved_refund";

    /**
     * 🔴 **异步动作**集合：这些动作的**执行口只入队就返回**，库侧终态由**别的线程**稍后落
     * （`replay_es_sync_failure` = `replayPending` 入队 → `es-index-sync` 线程刷成功才销账）。
     * ⇒ 网关对它们把「读不到权威终态（INCONCLUSIVE）」**不落终态**，改走**带租约的非终态 RECOVERING**，
     * 由既有恢复扫描轮询收口（见 {@link #settle} 与 {@link #recoverOne}）。
     *
     * <p>🟠 偏离（记账）：这份名单暂落在**代码**里 —— 与执行器路由表同一族（`Plan1/08` 的「12 格」是计划线
     * FROZEN 措辞，⛔ 不给注册表私自加第 13 格）。⛔ 不改 `Plan1/04 §F`（该节未规定异步动作的收口语义）。
     */
    private static final Set<String> ASYNC_ACTIONS = Set.of(ACTION_REPLAY_ES_SYNC_FAILURE);

    /** 异步动作被恢复扫描重领的**上限**（每次重领 fence+1）⇒ 超过即按「超窗仍不可确认」转终态 ESCALATED，⛔ 不无限轮询。 */
    private static final int MAX_ASYNC_RECOVERY_ATTEMPTS = 5;

    /**
     * 🔴 R4（B-11）：**批量动作**的执行口独立超时（30s 连接 / 120s 读取）。
     * 客户端默认 5s/5s 是给单对象动作的量级；批量扫描的时长与批大小成正比，套默认值会把
     * 「批次没跑完」误判成响应丢失 ⇒ 恢复扫描再扫同一批（重复处理）。仍是有界值。
     */
    static final feign.Request.Options BATCH_CALL_OPTIONS =
            new feign.Request.Options(30, TimeUnit.SECONDS, 120, TimeUnit.SECONDS, true);

    /**
     * 单个动作的执行器：把**已注册且已启用**的动作落到它自己的执行口，返回契约信封
     * {@code {code,message,data}}（成败一律读 {@code code}，⛔ 不看 HTTP 状态码）。
     *
     * <p>抛异常 = 结果未知（超时/IO/无信封响应）⇒ 网关按「响应丢失」转 {@code RECOVERING}；
     * 抛 {@link PortalOpsClient.ContractRejectionException} = 远端**明确拒绝** ⇒ 走 {@code body.code} 分支收口。
     */
    @FunctionalInterface
    interface ActionExecutor {
        Map<String, Object> invoke(long planId, long executionId, String serviceKey, Map<String, Object> plan)
                throws Exception;
    }

    private final Map<String, ActionExecutor> executors;
    private final int staleMinutes;
    private final int recoveryLeaseSeconds;
    /** 🔴 R6（B-15）：调度**实际生效**的扫描间隔（秒，已套 30s 下限）；启动日志与建调度器读同一枚。 */
    private final long recoveryScanIntervalSeconds;
    private final long precheckTtlMillis;
    private final String precheckSecret;
    private final String workerId;

    private final ScheduledExecutorService recoveryTimer;

    @Autowired
    public OpsRepairGateway(DataSource dataSource,
                            OpsRepairVerifier verifier,
                            PortalOpsClient portalOpsClient,
                            ActionRegistry actionRegistry,
                            SeckillStockAdminService seckillStockAdminService,
                            ProductIndexSyncService productIndexSyncService,
                            OmsOrderService omsOrderService,
                            OmsOrderReturnApplyService returnApplyService,
                            @Value("${mall.ops.repair.stale-minutes:30}") int staleMinutes,
                            @Value("${mall.ops.repair.recovery-lease-seconds:90}") int recoveryLeaseSeconds,
                            @Value("${mall.ops.repair.recovery-scan-seconds:300}") long recoveryScanSeconds,
                            @Value("${mall.ops.repair.precheck-ttl-seconds:300}") long precheckTtlSeconds,
                            @Value("${mall.ops.repair.precheck-secret}") String precheckSecret) {
        this.dataSource = dataSource;
        this.verifier = verifier;
        this.portalOpsClient = portalOpsClient;
        this.actionRegistry = actionRegistry;
        this.seckillStockAdminService = seckillStockAdminService;
        this.productIndexSyncService = productIndexSyncService;
        this.omsOrderService = omsOrderService;
        this.returnApplyService = returnApplyService;
        this.executors = buildExecutors();
        this.staleMinutes = staleMinutes;
        this.recoveryLeaseSeconds = recoveryLeaseSeconds;
        this.recoveryScanIntervalSeconds = Math.max(30L, recoveryScanSeconds);
        this.precheckTtlMillis = precheckTtlSeconds * 1000L;
        this.precheckSecret = precheckSecret;
        this.workerId = SVC_RECOVERY_WORKER + "@" + ProcessHandle.current().pid();
        final ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "ops-recovery-scan");
            t.setDaemon(true);
            return t;
        };
        this.recoveryTimer = Executors.newSingleThreadScheduledExecutor(factory);
        // 「启动 + 每 N 分钟」用**一套**机制：单线程调度器，首次 delay=0（启动即扫），其后固定间隔。
        this.recoveryTimer.scheduleWithFixedDelay(this::scanSafely, 0L,
                recoveryScanIntervalSeconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        recoveryTimer.shutdownNow();
    }

    /**
     * 建「动作 → 执行器」分派表（唯一登记处；⛔ 别在 {@code execute} 里再写 if/else 分支）。
     *
     * <p>请求体一律**只放入口身份线索**（`plan_id/execution_id/plan_version/expect_fence/order_id/…`），
     * 真正的执行依据由远端授权过程从冻结字段取（04 §B2 v1.9/v1.10）。🔴 `plan_version` 与 `expect_fence`
     * **必须带上**：远端 `ops_lock_execution_auth` 的五项核对用 `<>` 比较，参数缺省（NULL）会让
     * `version`/`fence` 两条核对退化成 NULL ⇒ CONCAT_WS 跳过后**静默判 AUTH_OK**（本批现场发现并补上）。
     */
    private Map<String, ActionExecutor> buildExecutors() {
        Map<String, ActionExecutor> map = new LinkedHashMap<>();
        map.put(ACTION_RECONCILE_ORDER_PAYMENT, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("plan_id", planId);
            request.put("execution_id", executionId);
            request.put("plan_version", number(plan.get("version")).intValue());
            request.put("expect_fence", 0);
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            request.put("expect_amount", str(plan.get("amount_raw")));
            return portalOpsClient.reconcileOrderPayment(serviceKey, request);
        });
        // 🔴 G-1 `close_paid_order`：⛔ 只送 `order_id` + `expect_status` 两项（portal 侧请求体只声明这两个键；
        //    本口不需要 execution 授权绑定 —— 它不是 §B2 那条带 ops_lock_execution_auth 的受控执行口）。
        map.put(ACTION_CLOSE_PAID_ORDER, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            // 🔴 `JSON_UNQUOTE(JSON_EXTRACT(...))` 出来的是**字符串** ⇒ ⛔ 用 `number()`（它做 (Number) 强转，
            //    对 String 会抛 ClassCastException ⇒ 网关会把明确拒绝误记成 REMOTE_UNKNOWN；IT 首跑即踩到）
            Long expectStatus = parseLong(plan.get("expect_status_raw"));
            request.put("expect_status", expectStatus == null ? null : expectStatus.intValue());
            return portalOpsClient.closePaidOrder(serviceKey, request);
        });
        map.put(ACTION_RETURN_COUPON_BY_ORDER, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("plan_id", planId);
            request.put("execution_id", executionId);
            request.put("plan_version", number(plan.get("version")).intValue());
            request.put("expect_fence", 0);
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            return portalOpsClient.returnCouponByOrder(serviceKey, request);
        });
        // 🔴 C-2 `reconcile_seckill_stock`：执行口就在本模块（`SeckillStockAdminServiceImpl#reconcile`），
        //    ⛔ 不经 portal、⛔ 不发 HTTP ⇒ 直接把本地结果包成契约信封 {code,outcome_code,message}，
        //    与远端动作同一条「成败一律读 code」的收口路径。业务拒绝（ApiException）= 明确失败（409 信封），
        //    ⛔ 不让它落进「响应丢失 ⇒ RECOVERING」那条分支。
        map.put(ACTION_RECONCILE_SECKILL_STOCK, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            try {
                // 键名对齐：计划 params 的 `relation_id` == admin 执行口的 `seckillGoodsId`（🟠 同名不同称，见注册表 impl_ref）
                seckillStockAdminService.reconcile(parseLong(plan.get("relation_id_raw")), SVC_GATEWAY);
                envelope.put("code", 200L);
                envelope.put("outcome_code", "RECONCILED");
                envelope.put("message", "秒杀余量已按 DB 应然值重推（Redis↔DB 由验证器独立重读）");
            } catch (ApiException e) {
                envelope.put("code", CODE_CONFLICT);
                envelope.put("outcome_code", "CANDIDATE_REJECTED");
                envelope.put("message", e.getMessage());
            }
            return envelope;
        });
        // 🔴 E-1 `replay_es_sync_failure`（**异步动作**）：执行口同样在 mall-admin 内（admin 自己的 internal 口）。
        //    `replayPending` 只**入队**、不落任何库侧终态 ⇒ 本执行器只报「已受理」；库侧终态由 `es-index-sync`
        //    线程稍后落，网关按 ASYNC_ACTIONS 走「非终态 + 租约轮询」收口（见 execute ⑬ 与 recoverOne）。
        map.put(ACTION_REPLAY_ES_SYNC_FAILURE, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            Long limit = parseLong(plan.get("limit_raw"));
            var replay = productIndexSyncService.replayPending(limit == null ? 0 : limit.intValue());
            envelope.put("code", 200L);
            envelope.put("outcome_code", "REPLAY_ACCEPTED");
            envelope.put("message", "失败账重放已受理：取到 " + replay.pendingProducts() + " 个欠账商品、入队 "
                    + replay.enqueued() + " 个（终态由异步刷单落账，网关轮询收口）");
            return envelope;
        });
        // 🔴 A-3 `run_timeout_cancel_sweep`（卡 M11 第五件）：执行口在 portal（`InternalOpsOrderMaintenanceController`，
        //    MO-M11 工单 11-5 已转正的受控口）⇒ 走 Feign。冻结的 `batch_limit` 从计划 params 读出下发（有界扫描），
        //    ⛔ 体里只放入口身份线索；成败一律读 body.code（本口回 `CommonResult` = 同形的 {code,message,data}）。
        map.put(ACTION_RUN_TIMEOUT_CANCEL_SWEEP, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("plan_id", planId);
            request.put("execution_id", executionId);
            request.put("batch_limit", parseLong(plan.get("batch_limit_raw")));
            // 🔴 R4（B-11）：批量扫描给独立超时（30s 连接 / 120s 读取），⛔ 套客户端默认 5s。
            return portalOpsClient.timeoutCancelSweep(serviceKey, request, BATCH_CALL_OPTIONS);
        });
        // 🔴 C-1 `reconcile_stock_lock_ledger`（MO-M11-6b）：执行口在 portal（本类的 `/internal/ops/reconcile` 控制器），
        //    体里 ⛔ 只有 `sku_id` —— 目标值由 portal 按 Σ在途 重算，网关不许代填（注册表 params_schema 就声明这一枚）。
        //    成败一律读 body.code；409 EVIDENCE_ROW_PROTECTED 是「明确拒绝」⇒ 由解码器带回落 code 分支收口。
        map.put(ACTION_RECONCILE_STOCK_LOCK_LEDGER, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("sku_id", parseLong(plan.get("sku_id_raw")));
            return portalOpsClient.stockLockLedger(serviceKey, request);
        });
        // 🔴 C-3 `reconcile_order_stock_delta` 写半（MO-M11-6c / 工单 11-6，2026-10-19 用户授权）：
        //    执行口在 portal（`/internal/ops/reconcile/order-stock-delta`），体里 ⛔ 只有 `order_id`
        //    —— 目标值由 portal 事务内按 Σ在途 现算（与 D104-1 写口/只读复算口逐字同源），网关不许代填。
        //    409 CONCURRENT_STATE_CHANGE / EVIDENCE_ROW_* 是「明确拒绝」⇒ 解码器带回落 code 分支收口。
        map.put(ACTION_RECONCILE_ORDER_STOCK_DELTA, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            return portalOpsClient.orderStockDelta(serviceKey, request);
        });
        // 🔴 卡 A-4 `reconcile_receive_status` 执行件（MO-A4）：执行口在 portal
        //    （`/internal/ops/receive-status`），体里 ⛔ 只有 `order_id`（注册表 params_schema 就这一枚）。
        //    409 ORDER_NOT_RECEIVABLE / CONCURRENT_STATE_CHANGE 是「明确拒绝」⇒ 解码器带回落 code 分支收口。
        map.put(ACTION_RECEIVE_STATUS, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            return portalOpsClient.receiveStatus(serviceKey, request);
        });
        // 🔴 MO-WRAP-R1：D-4 `reconcile_coupon_quota` 执行件。此前**没有**这条登记 ⇒ 即使注册表
        //    把 enabled 翻成 true，执行也会 fail-closed 落 `409 OPS_ACTION_NO_EXECUTOR`（组14 判据在守这个）。
        //    体里 ⛔ 只有 `coupon_id`：目标值由 portal 事务内按 `receive_count − history_rows` 现算，
        //    网关代填 `count/receive_count` = 让调用方决定写多少（账本类动作最要防的越界）。
        //    404 COUPON_NOT_FOUND / 409 CONCURRENT_STATE_CHANGE / QUOTA_RECLAIM_EXCEEDS_REMAINING
        //    都是「明确拒绝」⇒ 解码器带回落 code 分支收口，⛔ 不落进"响应丢失 ⇒ RECOVERING"。
        map.put(ACTION_RECONCILE_COUPON_QUOTA, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("coupon_id", parseLong(plan.get("coupon_id_raw")));
            return portalOpsClient.couponQuota(serviceKey, request);
        });
        // 🔴 A-5 `restore_order_visibility`（MO-WRAP-R1 补口）：执行口在本模块
        //    （`OmsOrderServiceImpl#restoreVisibility`），⛔ 不经 portal、⛔ 不发 HTTP（形制同 C-2）。
        //    只回滚 `delete_status`，且**反向门**要求 `status ∈ {1,2}`（进行中）——
        //    已完成/已关闭被软删是正常业务态，回滚它反而是破坏。
        //    0 行 ⇒ `NOTHING_TO_RESTORE`（幂等档：重复执行就落这里），仍返 200 走同一条收口路径，
        //    真伪由独立验证器重读 `delete_status` 判，⛔ 不在这里自证。
        map.put(ACTION_RESTORE_ORDER_VISIBILITY, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            Long orderId = parseLong(plan.get("order_id_raw"));
            int rows = omsOrderService.restoreVisibility(orderId == null ? -1L : orderId);
            envelope.put("code", 200L);
            envelope.put("outcome_code", rows == 1 ? "RECONCILED" : "NOTHING_TO_RESTORE");
            envelope.put("message", rows == 1
                    ? "已把 delete_status 由 1 回滚到 0（status / 金额 / payment_time 一字未动）"
                    : "0 行：该订单不是「进行中被软删」的状态（已恢复过 / 不是进行中 / 不存在）");
            return envelope;
        });
        // 🔴 D-1 `handle_return_apply`（MO-WRAP-W3 补口）：执行口在本模块
        //    （`OmsOrderReturnApplyServiceImpl#updateStatus`，11-2 写口：事务 + 按目标态 CAS），
        //    ⛔ 不经 portal、⛔ 不发 HTTP（形制同 A-5）。本动作固定"确认退货"（status 0→1）——
        //    完成退货(2)/拒绝(3)是下游人工动作，⛔ 不归这个自主动作管。
        //    执行侧权威门（verifier 独立复核，两层口径互相独立）：
        //      ① 申请单必须 status=0（待处理）——0 行/已处理 ⇒ 409 CONCURRENT_STATE_CHANGE（escalate_human）；
        //      ② 金额门：0 < return_amount ≤ pay_amount（注册表 preconditions；超额即 409，⛔ 不写后靠验证器兜）。
        //    handle_man 写 "ops:<executionId>"：验证器 V2 以「由本次执行写」承重（⛔ 不是随便谁都能改）。
        map.put(ACTION_HANDLE_RETURN_APPLY, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            Long applyId = parseLong(plan.get("apply_id_raw"));
            String amountText = str(plan.get("return_amount_raw"));
            Long addressId = parseLong(plan.get("company_address_id_raw"));
            if (applyId == null || amountText == null || addressId == null) {
                envelope.put("code", CODE_CONFLICT);
                envelope.put("outcome_code", "CANDIDATE_REJECTED");
                envelope.put("message", "计划 params 缺 apply_id / return_amount / company_address_id（注册表 params_schema 三枚全必填）");
                return envelope;
            }
            BigDecimal amount;
            try {
                amount = new BigDecimal(amountText.trim());
            } catch (NumberFormatException e) {
                envelope.put("code", CODE_CONFLICT);
                envelope.put("outcome_code", "CANDIDATE_REJECTED");
                envelope.put("message", "return_amount 不是合法十进制数：" + amountText);
                return envelope;
            }
            long applyStatus;
            BigDecimal payAmount;
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT a.status, o.pay_amount FROM oms_order_return_apply a"
                                 + " JOIN oms_order o ON o.id = a.order_id WHERE a.id = ?")) {
                ps.setLong(1, applyId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        envelope.put("code", CODE_NOT_FOUND);
                        envelope.put("outcome_code", "APPLY_NOT_FOUND");
                        envelope.put("message", "申请单不存在（或其订单已被物理删除）：" + applyId);
                        return envelope;
                    }
                    applyStatus = rs.getLong(1);
                    payAmount = rs.getBigDecimal(2);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("读申请单前置失败：" + e.getMessage(), e);
            }
            if (applyStatus != 0L) {
                envelope.put("code", CODE_CONFLICT);
                envelope.put("outcome_code", "CONCURRENT_STATE_CHANGE");
                envelope.put("message", "申请单不在待处理态（status=" + applyStatus + "，须 0）⇒ escalate_human");
                return envelope;
            }
            if (amount.signum() <= 0 || payAmount == null || amount.compareTo(payAmount) > 0) {
                envelope.put("code", CODE_CONFLICT);
                envelope.put("outcome_code", "RETURN_AMOUNT_INVALID");
                envelope.put("message", "return_amount 必须 >0 且 ≤ pay_amount（pay_amount=" + payAmount + "，申报=" + amount + "）");
                return envelope;
            }
            OmsUpdateStatusParam param = new OmsUpdateStatusParam();
            param.setStatus(1);
            param.setReturnAmount(amount);
            param.setCompanyAddressId(addressId);
            param.setHandleMan("ops:" + executionId);
            param.setHandleNote("MallOps 计划 " + planId + " 确认退货（受控执行）");
            int rows = returnApplyService.updateStatus(applyId, param);
            envelope.put("code", 200L);
            envelope.put("outcome_code", rows == 1 ? "RECONCILED" : "CONCURRENT_STATE_CHANGE");
            envelope.put("message", rows == 1
                    ? "确认退货已写入（status 0→1，return_amount=" + amount + "，handle_man=ops:" + executionId + "）"
                    : "0 行：申请单状态在本事务外已变化 ⇒ escalate_human");
            return envelope;
        });
        // 🔴 B-4 `reconcile_refund_status`（MO-WRAP-W4 方案甲）：执行口在 portal
        //    （`/internal/ops/reconcile/refund-status`），体里 ⛔ 只有 `apply_id`——权威读数由 portal
        //    问通道（按幂等号）得出，网关 ⛔ 代填结果。404/409 契约码是「明确拒绝」⇒ 解码器回落分支收口；
        //    信封 result=UNKNOWN（通道说不清）是合法终态 ⇒ 验证器把 refund_status=0 读作 INCONCLUSIVE。
        map.put(ACTION_RECONCILE_REFUND_STATUS, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("apply_id", parseLong(plan.get("apply_id_raw")));
            return portalOpsClient.refundStatus(serviceKey, request);
        });
        // 🔴 B-3 `execute_approved_refund`（MO-WRAP-W5，本地桩形状档）：执行链经本模块退款服务转调
        //    portal（幂等号/状态门/物流单号门/金额门全在 portal 侧，⛔ 网关不重复造第二份判据）。
        //    🔴 R0-B01：**只接明确拒绝**（ApiException）；超时/IO/解码失败一律上抛走 ⑩b。
        map.put(ACTION_EXECUTE_APPROVED_REFUND, (planId, executionId, serviceKey, plan) ->
                executeApprovedRefund(returnApplyService, executionId, plan));
        return map;
    }

    /**
     * `execute_approved_refund` 的执行体（R0-B01）。
     *
     * <p>只有 {@link ApiException} = portal **明确拒绝**（`OmsOrderReturnApplyServiceImpl#refund` 把
     * `body.code != 200` 转成它）⇒ 就地落 409 信封。⛔ 不再 `catch (Exception)`：Feign 超时/连接失败/
     * 解码失败都可能是「副作用已提交而响应丢失」，必须向上抛，由 {@code execute()} ⑩b 转
     * {@code RECOVERING} 复查收口（⛔ 把"未知"写成"业务拒绝"）。
     *
     * <p>包内可见 + 静态：让单测直接钉「明确拒绝 vs 响应丢失」两分类，不必绕过执行守卫造 L3/未启用动作。
     */
    static Map<String, Object> executeApprovedRefund(OmsOrderReturnApplyService returnApplyService,
                                                     long executionId, Map<String, Object> plan) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        Long applyId = parseLong(plan.get("apply_id_raw"));
        if (applyId == null) {
            envelope.put("code", CODE_CONFLICT);
            envelope.put("outcome_code", "CANDIDATE_REJECTED");
            envelope.put("message", "计划 params 缺 apply_id（注册表 params_schema 就这一枚）");
            return envelope;
        }
        try {
            PortalRefundResult r = returnApplyService.refund(applyId, "ops:" + executionId);
            boolean ok = r != null && r.getRefundStatus() != null && r.getRefundStatus() == 1;
            envelope.put("code", 200L);
            envelope.put("outcome_code", ok ? "RECONCILED" : "NOT_EFFECTIVE");
            envelope.put("message", ok
                    ? "退款已执行成功（refundTradeNo=" + r.getRefundTradeNo() + "，券回退/积分冲销随成功收口）"
                    : "portal 返回非成功态（refundStatus=" + (r == null ? "null" : r.getRefundStatus()) + "）");
        } catch (ApiException e) {
            // 明确拒绝：portal 已回「业务门拒绝」的信封（状态门/物流单号门/金额门）
            envelope.put("code", CODE_CONFLICT);
            envelope.put("outcome_code", "CANDIDATE_REJECTED");
            envelope.put("message", "portal 业务门明确拒绝：" + e.getMessage());
        }
        // ⛔ 其余异常不接：Feign 超时/IO/解码失败 ⇒ 交给 execute() ⑩b 转 RECOVERING（响应丢失 ≠ 业务失败）
        return envelope;
    }

    /** 启动/定时触发（卡面「启动 + 每 5 分钟」）：异常一律吞在调度线程内，⛔ 不因一次扫描失败打断调度。 */
    @Override
    public void run(ApplicationArguments args) {
        // 🔴 R6（B-15）：原来这里写死 `Math.max(30L, 300L)` —— 与调度实际用的配置值可能不同，
        //    排障按日志推算轮询节奏会算错。改成打印建调度器读的**同一枚字段**，日志与真实节奏单一来源。
        LOGGER.info("MallOps 恢复扫描调度已启动（worker={}，间隔={}s）", workerId,
                recoveryScanIntervalSeconds);
    }

    private void scanSafely() {
        try {
            int claimed = recoverExpired(workerId, "scheduled");
            if (claimed > 0) {
                LOGGER.info("MallOps 恢复扫描：本轮领取并收口 {} 条租约失效的非终态执行", claimed);
            }
        } catch (Exception e) {
            LOGGER.warn("MallOps 恢复扫描本轮失败（下一轮重试，⛔ 不外抛）：{}: {}",
                    e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // 对外入口
    // ------------------------------------------------------------------

    /** 执行结果信封：{@code code} 既是 CommonResult 的 code，也是调用方回给前端的判据。 */
    public static final class Outcome {
        public final long code;
        public final String resultCode;
        public final String message;
        public final Long executionId;
        public final Integer executionStatus;
        public final String outcomeCode;

        private Outcome(long code, String resultCode, String message, Long executionId,
                        Integer executionStatus, String outcomeCode) {
            this.code = code;
            this.resultCode = resultCode;
            this.message = message;
            this.executionId = executionId;
            this.executionStatus = executionStatus;
            this.outcomeCode = outcomeCode;
        }

        static Outcome accepted(Long executionId, Integer executionStatus, String message) {
            return new Outcome(CODE_ACCEPTED, "OPS_EXECUTION_ACCEPTED", message, executionId, executionStatus, null);
        }

        static Outcome failure(long code, String resultCode, String message) {
            return new Outcome(code, resultCode, message, null, null, null);
        }
    }

    /**
     * 受理一次执行（02 §3.4 完整时序）。同步走完「短事务受理 → 事务外 Feign → 独立验证 → 终态回写」；
     * 返回 {@code 202} = **已受理**（≠ 修复成功，终态见 execution 行）。
     *
     * @param idempotencyKey 请求头 Idempotency-Key：**只留痕，不参与业务幂等**。业务幂等键由服务端生成
     *                        {@code {plan_id}:{action}:1}（⛔ 客户端不可改号）；本键进执行审计的
     *                        {@code client_idempotency_key} 字段，供排障时与调用方的重试对齐（R4/B-09）
     */
    public Outcome execute(long planId, int expectedVersion, String precheckId, String actor,
                           String idempotencyKey, String requestId) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> plan = readPlan(c, planId);
            if (plan == null) {
                return Outcome.failure(CODE_NOT_FOUND, "OPS_PLAN_NOT_FOUND", "计划不存在：plan_id=" + planId);
            }
            final String action = str(plan.get("action"));
            final int version = number(plan.get("version")).intValue();
            final int status = number(plan.get("status")).intValue();
            final int riskLevel = number(plan.get("risk_level")).intValue();
            // 🔴 免审批档（L1，8.49/03 §4.1 新增边）：`approval_required=false` 的动作从 PRECHECKED(2) 直接进 EXECUTING(5)；
            //    其余（含未注册/缺格）一律走既有「APPROVED(4) → EXECUTING(5)」那一套（失败关闭见 ActionRegistry.approvalRequired）。
            final boolean needApproval = actionRegistry.approvalRequired(action);
            final int requiredFrom = needApproval ? PLAN_APPROVED : PLAN_PRECHECKED;
            // 🔴 免审批档的第二道口径：数据库侧那条新边只在 `risk_level=1` 放行 ⇒ 网关先把口径对齐，给出可分辨的拒绝原因
            final boolean l1Consistent = needApproval || riskLevel == 1;
            final String approvedBy = str(plan.get("approved_by"));
            final String approvedDigest = str(plan.get("approved_command_digest"));
            // 冻结的目标主键：订单类动作取 params.order_id；秒杀类动作（C-2）取 params.relation_id；
            // 锁定账动作（C-1，MO-M11-6b）取 params.sku_id。
            // 🟠 三者的主键都冻结进 `ops_repair_execution.order_id` 列（列名沿用，语义 = 目标对象主键）。
            Long orderId = parseLong(plan.get("order_id_raw"));
            if (orderId == null) {
                orderId = parseLong(plan.get("relation_id_raw"));
            }
            if (orderId == null) {
                orderId = parseLong(plan.get("sku_id_raw"));
            }
            // 🔴 MO-WRAP-R1：券配额动作的目标是**券模板**（D-4），既不是订单也不是 sku。
            //    不加这一支 ⇒ targetId 落 null ⇒ 后面 NPE 或被当成"无目标"。
            if (orderId == null) {
                orderId = parseLong(plan.get("coupon_id_raw"));
            }
            // 🔴 MO-WRAP-W3：处理退货申请的目标是**申请单**（D-1）。不加这一支 ⇒ targetId=0 ⇒
            //    验证器读不到行 ⇒ INCONCLUSIVE（负向腿真机踩到：409 拒绝被误收口成"不可确认"）。
            if (orderId == null) {
                orderId = parseLong(plan.get("apply_id_raw"));
            }
            final long incidentId = number(plan.get("incident_id")).longValue();
            final String serviceKey = planId + ":" + action + ":1";

            // 🔴 R4（B-10）：五条目标键分支都没命中 ⇒ 后面的前置 409 会叫停（⛔ 不再让 order_id 落 0）。
            // ① 幂等预检：同键 ⇒ 返回已有 execution_id（⛔ 不回执行）；同计划异键 ⇒ 409
            Map<String, Object> existing = readExecutionByPlan(c, planId);
            if (existing != null) {
                if (serviceKey.equals(str(existing.get("idempotency_key")))) {
                    return Outcome.accepted(number(existing.get("id")).longValue(),
                            number(existing.get("status")).intValue(),
                            "幂等命中：返回已有执行，⛔ 不重复执行");
                }
                return Outcome.failure(CODE_CONFLICT, "OPS_EXECUTION_CONFLICT",
                        "该计划已存在另一条执行（idempotency_key 不一致，UNIQUE(plan_id) 兜底）");
            }

            // 🔴 R4（B-10）落点：目标主键全缺 ⇒ 前置 409（幂等命中路径已在上一步返回，⛔ 不受影响）。
            // 🔴 2026-10-21 补：本前置**只适用于注册表声明了单目标的动作** —— 批量/无单目标动作
            //    （`run_timeout_cancel_sweep` 只有 batch_limit、`replay_es_sync_failure` 只有 limit）
            //    本来就没有目标键；旧写法无条件叫停 ⇒ 这两动作一律 409（组18 live 首跑现证：
            //    受理 202 被读成 409，批量动作整条链断在入口）。判据：动作的 `params_schema.fields`
            //    里有没有五条目标键之一；注册表未声明 ⇒ 本前置不适用（后面 ②-0 的「未注册」闸照旧兜）。
            if (orderId == null && declaresSingleTarget(actionRegistry.schema(action))) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_TARGET_ID_MISSING");
                return Outcome.failure(CODE_CONFLICT, "OPS_TARGET_ID_MISSING",
                        "计划 params 里没有可用的目标主键（order_id/relation_id/sku_id/coupon_id/apply_id 全缺）");
            }
            // 🔴 执行行 `order_id` 是 NOT NULL（03 §3.5）⇒ 注册表声明为**无单目标**的批量动作写 sentinel 0。
            //    ⛔ 这不是「缺目标兜底」：声明了目标的动作缺键时上一行已 409 叫停，到不了这里
            //    （B-10 原写法把兜底一并删掉 ⇒ 批量动作在 insertExecution 里 NPE，组18 live 首跑现证）。
            final long targetId = orderId == null ? NO_SINGLE_TARGET_ID : orderId;

            // ②-0 守卫：动作已注册且已启用（注册 ≠ 允许执行；`Plan1/09 §3` 边界 4 / 卡 M10 §判据「禁用档不可执行」）。
            //      与 precheck 那半**正交**：⛔ 不拿「precheck 已经拦过」当前提（预检令牌是另一个面、可被别的路径签出）。
            //      fail-closed：未注册 or enabled=false ⇒ 直接失败；⛔ 不落地执行、⛔ 不调 portal（一切副作用之前）。
            Map<String, Object> registeredAction = findRegisteredAction(action);
            if (registeredAction == null || !Boolean.TRUE.equals(registeredAction.get("enabled"))) {
                LOGGER.warn("动作不可执行（{}）⇒ 拒绝执行计划 {}（action={}，执行侧独立复核注册表）",
                        registeredAction == null ? "未注册" : "enabled=false", planId, action);
                auditSecurity(c, incidentId, actor, requestId, "OPS_ACTION_NOT_EXECUTABLE");
                return Outcome.failure(CODE_CONFLICT, "OPS_ACTION_NOT_EXECUTABLE",
                        registeredAction == null
                                ? "动作未注册（不在 document/ops/actions.yaml）：" + action
                                : "动作未启用（enabled=false，status=" + str(registeredAction.get("status")) + "）：" + action);
            }

            // ②-1 守卫：动作**有网关执行器**（🔴 MO-M10d：「注册表启用了」≠「网关会执行它」）。
            //      此前路由隐式写死（:362 无条件调 reconcileOrderPayment）⇒ 多启用一个动作就**误送到支付端点**。
            //      fail-closed：无执行器 ⇒ 直接失败；⛔ 不落地执行、⛔ 不调任何业务端点（与 ②-0 同一位置口径）。
            if (!executors.containsKey(action)) {
                LOGGER.warn("动作无网关执行器（{}）⇒ 拒绝执行计划 {}（⛔ 不落到任何业务端点）", action, planId);
                auditSecurity(c, incidentId, actor, requestId, "OPS_ACTION_NO_EXECUTOR");
                return Outcome.failure(CODE_CONFLICT, "OPS_ACTION_NO_EXECUTOR",
                        "动作已注册且已启用，但网关尚无执行器（路由表未登记）：" + action);
            }

            // ② 守卫：状态 / 版本（免审批档（L1）接受 PRECHECKED(2)；需审批档仍只认 APPROVED(4)）
            if (!l1Consistent) {
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                        "免审批档只对 risk_level=1 开放（实际 risk_level=" + riskLevel + "）：" + action);
            }
            if (status != requiredFrom) {
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                        "计划状态不接受执行（需 status=" + requiredFrom + "，实际 status=" + status + "）");
            }
            if (expectedVersion != version) {
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_VERSION_MISMATCH",
                        "If-Match 期望 version=" + expectedVersion + " 实际 " + version);
            }

            // ③ 守卫：创建超窗 或 incident 已非 IN_PROGRESS/WAITING_REPAIR ⇒ 转 STALE（过程内同事务写审计）
            final int ageSeconds = number(plan.get("age_seconds")).intValue();
            final Integer incidentStatus = readIncidentStatus(c, incidentId);
            final boolean incidentOk = incidentStatus != null
                    && (incidentStatus == INCIDENT_IN_PROGRESS || incidentStatus == INCIDENT_WAITING_REPAIR);
            if ((staleMinutes > 0 && ageSeconds > staleMinutes * 60L) || !incidentOk) {
                Transition t = callTransition(c, planId, requiredFrom, PLAN_STALE, actor,
                        "执行前守卫：创建超窗或 incident 状态已变更");
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE",
                        "计划已失效（转 STALE，⛔ 不落地执行）：" + describe(t));
            }

            // ④ 守卫：摘要重算比对。需审批档（L2/L3）与批准时那枚**逐字节比对**；免审批档（L1）本就没有
            //    「批准摘要」可比，但**仍必须可重算** —— 算出的这一枚会冻进 `execution.params_digest`，
            //    成为该次执行唯一的命令绑定（04 §F-42「摘要单一事实源」照旧）。
            if (needApproval && (approvedDigest == null || approvedDigest.isEmpty())) {
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED", "计划无已批准命令摘要");
            }
            final String currentDigest;
            try {
                currentDigest = computeDigest(c, planId, schemaVersionOf(action));
            } catch (SQLException e) {
                // 函数 SIGNAL（形状/类型超 v1 规则）也按「不可信」处理：转 STALE + 审计（失败关闭）
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：摘要重算被拒（规则形状不符）");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_RECOMPUTE_FAILED");
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE", "命令摘要重算失败（转 STALE + 审计）");
            }
            if (currentDigest == null || currentDigest.isEmpty()) {
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：摘要重算为空（未注册动作/无契约）");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_RECOMPUTE_FAILED");
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE", "命令摘要不可重算（转 STALE + 审计）");
            }
            if (needApproval && !approvedDigest.equals(currentDigest)) {
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：命令摘要与批准时不符");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_MISMATCH");
                return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE",
                        "命令摘要与批准时不符（转 STALE + 审计）；关键内容变化必须 version+1 重走审批");
            }

            // ⑤ 守卫：L3 永不自主执行 ⇒ 423
            if (riskLevel == 3) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_RISK_FORBIDDEN_L3");
                return Outcome.failure(CODE_RISK_FORBIDDEN, "OPS_RISK_FORBIDDEN", "L3 动作不经网关执行（人工/线下）");
            }

            // ⑥ 守卫：职责分离（执行人 ≠ 审批人）
            if (actor != null && actor.equals(approvedBy)) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_EXECUTOR_IS_APPROVER");
                return Outcome.failure(CODE_CONFLICT, "OPS_EXECUTOR_IS_APPROVER", "执行人不得与审批人相同");
            }

            // ⑦ 守卫：precheck 签名令牌（绑 plan_id + version + checked_at，TTL 5 分钟）
            if (!verifyPrecheck(precheckId, planId, version)) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_PRECHECK_INVALID");
                return Outcome.failure(CODE_CONFLICT, "OPS_PRECHECK_INVALID", "precheck 令牌无效/过期/版本不符");
            }

            // ⑧ 短事务：计划 4→5 + 冻结执行记录 + attempt 审计（提交后才发起 Feign）
            final long executionId;
            try {
                c.setAutoCommit(false);
                Transition t = callTransition(c, planId, requiredFrom, PLAN_EXECUTING, actor, "网关受理执行");
                if (t == null || !"TRANSITIONED".equals(t.resultCode)) {
                    c.rollback();
                    c.setAutoCommit(true);
                    return Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                            "计划转执行态失败（条件更新未命中）：" + describe(t));
                }
                executionId = insertExecution(c, plan, version, targetId, action, currentDigest, precheckId, serviceKey);
                // 执行租约字段（EXECUTING 期用作超时截止；G-47 的 INSERT 清单不含它 ⇒ 同事务内 UPDATE）
                updateRecoveryLease(c, executionId, null, recoveryLeaseSeconds);
                insertAudit(c, incidentId, SVC_GATEWAY, "EXECUTE", "4", "5",
                        jsonObj("plan_id", planId, "plan_version", version, "order_id", targetId,
                                "operator", actor, "idempotency_key", serviceKey, "fence", 0,
                                // 🔴 R4（B-09）：请求头那枚键**不当业务幂等键**（服务端生成 `serviceKey`，
                                //    客户端不可改号），但必须留痕 —— 原实现收下就丢，排障时无法把这一次执行
                                //    与调用方那一次重试对上。留 null 时写空串（JSON 里 ⛔ 写 null 值）。
                                "client_idempotency_key", idempotencyKey == null ? "" : idempotencyKey),
                        "exec:" + executionId + ":attempt:0", requestId);
                c.commit();
                c.setAutoCommit(true);
            } catch (SQLException e) {
                safeRollback(c);
                if (isDuplicateKey(e)) {
                    // UNIQUE(plan_id) 兜底：并发同计划 ⇒ 回滚本次事务，读已存在执行并返回（⛔ 不当业务失败）
                    Map<String, Object> dup = readExecutionByPlan(c, planId);
                    if (dup != null) {
                        return Outcome.accepted(number(dup.get("id")).longValue(),
                                number(dup.get("status")).intValue(), "并发同计划：返回已存在执行");
                    }
                }
                LOGGER.error("受理事务失败（plan_id={}）：{}", planId, e.getMessage(), e);
                return Outcome.failure(CODE_SERVER_ERROR, "OPS_TX_FAILED", "受理事务失败（详见服务端日志）");
            }

            // ⑨ 事务外调**本动作自己的执行口**（分派表；0 重试 5s 超时）；成败一律读 body.code，⛔ 只看 HTTP 状态码
            Map<String, Object> response;
            try {
                response = executors.get(action).invoke(planId, executionId, serviceKey, plan);
            } catch (PortalOpsClient.ContractRejectionException e) {
                // ⑩a portal 以 4xx 契约信封**明确拒绝**（ErrorDecoder 已把 body 解出来）⇒ ⛔ 不是"响应丢失"：
                //     走既有 body.code 分支按明确失败收口（终态仍由验证器读库得出，⛔ 不拿 HTTP 状态码下结论）。
                LOGGER.info("portal 明确拒绝执行 {}（HTTP {}，body.code={}）⇒ 按业务失败收口（⛔ 不转 RECOVERING）",
                        executionId, e.status(), bodyCode(e.contractBody()));
                response = e.contractBody();
            } catch (Exception e) {
                // ⑩b 真异常（超时/IO/连接失败/无信封响应）⇒ ⛔ 不判失败：执行 1→3 RECOVERING（条件更新带 fence）
                LOGGER.warn("portal 修复调用异常 ⇒ 执行 {} 转 RECOVERING（⛔ 不判失败）", executionId);
                enterRecovering(c, incidentId, executionId, planId, targetId, serviceKey, 0, actor, requestId,
                        e.getClass().getSimpleName());
                return Outcome.accepted(executionId, EXEC_RECOVERING, "已受理；远端响应丢失 ⇒ 转复查收口");
            }

            final long bodyCode = bodyCode(response);
            // 🔴 R3（B-04）：portal 各口把 `outcome_code` 放在 **data 里**（`InternalOpsReconcileController:74`、
            //    关单口同形）⇒ 只读顶层等于永远拿不到 ⇒ settle 的「他方完成」分支从来不会触发。
            //    先读顶层、再退到 data（两种形状都认）。
            final String portalOutcome = portalOutcomeOf(response);
            final String portalMsg = bodyString(response, "message");
            final boolean success = bodyCode == 200L;

            // ⑪ 执行 1→2 VERIFYING（条件更新带 status+fence；被恢复 worker 夺权则 ⛔ 不覆盖）
            if (!moveExecution(c, executionId, EXEC_EXECUTING, EXEC_VERIFYING, 0, null)) {
                return Outcome.accepted(executionId, currentExecutionStatus(c, executionId),
                        "执行已被恢复流程接管，本次不覆盖其状态");
            }
            // 计划 5→6 VERIFYING（过程内同事务写审计）
            callTransition(c, planId, PLAN_EXECUTING, PLAN_VERIFYING, SVC_GATEWAY, "进入独立验证");

            // ⑫ 独立验证器按**动作**重读不变量（订单/券/…各有自己的判定集）；⛔ 网关不用 HTTP 200 判成功
            OpsRepairVerifier.Result vr = verifier.verifyForAction(action, orderId == null ? -1L : orderId,
                    executionId, serviceKey);
            Settlement settlement = settle(vr, portalOutcome, ASYNC_ACTIONS.contains(action));

            final String verifyJson = verifyResultJson(vr);
            final String afterJson = afterStateJson(vr);
            final String errorCode = success ? null : truncate(String.valueOf(bodyCode), 32);
            final String errorMsg = success ? null : truncate(portalMsg == null ? "portal 返回非成功码" : portalMsg, 500);

            // ⑬ 终态回写：execution 终态 + 计划 6→终态 + incident + 审计（同一事务）
            try {
                c.setAutoCommit(false);
                if (settlement.awaitingAsync) {
                    // 🔴 异步动作「未排空」：⛔ 不落终态 —— execution 回非终态 RECOVERING(3) 并**续租**，
                    //    计划留在 VERIFYING(6)、incident 不动；由恢复扫描轮询到排空（VERIFIED）或超窗（ESCALATED）。
                    //    ⛔ 不写 outcome_code/verify_result 等终态列（读出来应仍是「未定」，02 §3.5）。
                    //    🔴 R0-B02：被恢复流程夺权（fence 已变）⇒ 本条 0 行，⛔ 不续租、不写审计、不报"已收口"。
                    if (!moveExecution(c, executionId, EXEC_VERIFYING, EXEC_RECOVERING, 0, null)) {
                        c.rollback();
                        c.setAutoCommit(true);
                        return Outcome.accepted(executionId, currentExecutionStatus(c, executionId),
                                "执行已被恢复流程接管，本次不覆盖其状态");
                    }
                    updateRecoveryLease(c, executionId, 0, recoveryLeaseSeconds);
                    insertAudit(c, incidentId, SVC_GATEWAY, "RECOVER_PENDING", "2", "3",
                            jsonObj("execution_id", executionId, "plan_id", planId, "outcome_code", settlement.outcomeCode,
                                    "fence", 0, "reason", "ASYNC_AWAITING", "portal_body_code", bodyCode),
                            "exec:" + executionId + ":pending:0", requestId);
                } else {
                    // 🔴 R0-B02：终态写必须带 fence 条件并判返回值。被恢复扫描领先领取（fence+1）后，
                    //    本条 0 行 ⇒ 立刻回滚返回，⛔ 不得再改 incident/写审计/对外宣布"终态已回写"
                    //    （否则可把对方判定的 ESCALATED(5) 覆写成 RESOLVED(4)，计划/事件自相矛盾）。
                    if (!moveExecution(c, executionId, EXEC_VERIFYING, settlement.execStatus, 0,
                            new Terminal(settlement.outcomeCode, verifyJson, afterJson, errorCode, errorMsg))) {
                        c.rollback();
                        c.setAutoCommit(true);
                        return Outcome.accepted(executionId, currentExecutionStatus(c, executionId),
                                "执行已被恢复流程接管，本次不覆盖其状态");
                    }
                    closePlan(c, planId, settlement.planTo, SVC_GATEWAY, "独立验证收口");
                    updateIncident(c, incidentId, settlement.incidentStatus);
                    insertAudit(c, incidentId, success ? SVC_VERIFIER : SVC_GATEWAY,
                            "VERIFY", "2", String.valueOf(settlement.execStatus),
                            jsonObj("execution_id", executionId, "plan_id", planId, "outcome_code", settlement.outcomeCode,
                                    "fence", 0, "portal_body_code", bodyCode),
                            "exec:" + executionId + ":" + (settlement.execStatus == EXEC_VERIFIED ? "success" : "failure") + ":0",
                            requestId);
                }
                c.commit();
                c.setAutoCommit(true);
            } catch (SQLException e) {
                safeRollback(c);
                LOGGER.error("执行 {} 终态回写失败（下一轮恢复扫描重领）：{}", executionId, e.getMessage());
            }
            return Outcome.accepted(executionId, settlement.execStatus,
                    settlement.awaitingAsync ? "已受理（异步动作未排空：转非终态等待轮询收口）"
                            : "已受理（终态已回写：" + settlement.outcomeCode + "）");
        } catch (SQLException e) {
            LOGGER.error("execute 失败（plan_id={}）：{}", planId, e.getMessage());
            return Outcome.failure(CODE_SERVER_ERROR, "OPS_GATEWAY_ERROR", "网关内部异常（详见服务端日志）");
        }
    }

    /**
     * 恢复扫描：按 03 §4.3 定稿口径领取租约失效的**全部非终态**（{@code status IN (1,2,3)}），
     * 领取 = 条件更新 + {@code fence+1}（双 worker 只有一个拿到）；领不到的跳过。
     *
     * @return 本轮真正领取并收口的条数
     */
    public int recoverExpired(String workerId, String trigger) {
        List<Object[]> candidates;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, fence FROM ops_repair_execution"
                             + " WHERE status IN (1,2,3)"
                             + " AND (recovery_lease_until IS NULL OR recovery_lease_until < NOW())"
                             + " ORDER BY id ASC LIMIT 50")) {
            try (ResultSet rs = ps.executeQuery()) {
                candidates = new ArrayList<>();
                while (rs.next()) {
                    candidates.add(new Object[]{rs.getLong("id"), rs.getInt("fence")});
                }
            }
        } catch (SQLException e) {
            LOGGER.error("恢复扫描读取候选失败：{}", e.getMessage());
            return 0;
        }
        int done = 0;
        for (Object[] row : candidates) {
            // 🔴 R4（B-13）：逐条隔离 —— 单条坏行（租约/状态被并发改、库瞬断、验证器抛）⛔ 不许中断整轮，
            //    否则它后面的候选这一轮全部不处理，而调度器只会说「本轮领取 0 条」（看起来像没事）。
            try {
                if (recoverOne(((Number) row[0]).longValue(), ((Number) row[1]).intValue(), workerId, trigger)) {
                    done++;
                }
            } catch (RuntimeException e) {
                LOGGER.error("恢复扫描单条收口失败（execution_id={}，本轮继续处理其余候选）：{}",
                        row[0], e.getMessage(), e);
            }
        }
        return done;
    }

    /**
     * 对单条执行做复查收口（领取成功 = 授权已收回，才允许下结论）。
     *
     * <p>🔴 R6（B-15）：这是**单条手工/测试入口** —— 生产调度只走 {@link #recoverExpired}（扫描候选 + 逐条隔离）。
     * 保留它的原因：IT 与人工排障要能对指定 execution 立刻跑一轮而不用等扫描窗口。⛔ 不要把它接进定时器：
     * 它不做候选筛选，等于绕过「租约失效才能领」这条前置。
     */
    public Outcome recover(long executionId, String workerId, String trigger) {
        int fence;
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> row = readExecution(c, executionId);
            if (row == null) {
                return Outcome.failure(CODE_NOT_FOUND, "OPS_EXECUTION_NOT_FOUND", "执行不存在：" + executionId);
            }
            fence = number(row.get("fence")).intValue();
        } catch (SQLException e) {
            LOGGER.error("读取执行失败（execution_id={}）：{}", executionId, e.getMessage(), e);
            return Outcome.failure(CODE_SERVER_ERROR, "OPS_GATEWAY_ERROR", "读取执行失败（详见服务端日志）");
        }
        return recoverOne(executionId, fence, workerId, trigger)
                ? Outcome.accepted(executionId, null, "复查已领取并收口")
                : Outcome.failure(CODE_CONFLICT, "OPS_RECOVERY_NOT_CLAIMED",
                        "未领到（租约仍有效或已被其它 worker 夺权）；⛔ 未收回授权前只能保持 RECOVERING");
    }

    // ------------------------------------------------------------------
    // precheck 一次性签名令牌（HMAC 绑 plan_id + plan_version + checked_at，TTL 5 分钟）
    // ------------------------------------------------------------------

    /** 签发 precheck 令牌 {@code PC-{planId}-{version}-{checkedAt}-{hmac16}}（04 §A4）。 */
    public String signPrecheck(long planId, int version, long checkedAtMillis) {
        String payload = planId + ":" + version + ":" + checkedAtMillis;
        String mac = hmacHex(payload);
        return "PC-" + planId + "-" + version + "-" + checkedAtMillis + "-" + mac.substring(0, 16);
    }

    /** 验签 + 验版本 + 验有效期（5 分钟；允许 60 s 时钟偏移）。 */
    public boolean verifyPrecheck(String token, long planId, int version) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String[] parts = token.trim().split("-");
        if (parts.length != 5 || !"PC".equals(parts[0])) {
            return false;
        }
        long tokenPlanId;
        int tokenVersion;
        long checkedAt;
        try {
            tokenPlanId = Long.parseLong(parts[1]);
            tokenVersion = Integer.parseInt(parts[2]);
            checkedAt = Long.parseLong(parts[3]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (tokenPlanId != planId || tokenVersion != version) {
            return false;
        }
        String expected = "PC-" + planId + "-" + version + "-" + checkedAt + "-"
                + hmacHex(planId + ":" + version + ":" + checkedAt).substring(0, 16);
        if (!constantTimeEquals(expected, token.trim())) {
            return false;
        }
        long now = System.currentTimeMillis();
        return checkedAt <= now + 60_000L && (now - checkedAt) <= precheckTtlMillis;
    }

    /** 动作 `params_schema.schema_version`（🔴 04 §F-42 / 卡 M10：进命令摘要）；未注册或无契约 ⇒ 0（永不匹配的哨兵，失败关闭）。 */
    public int schemaVersionOf(String action) {
        Map<String, Object> schema = (action == null) ? null : actionRegistry.schema(action);
        Object sv = (schema == null) ? null : schema.get("schema_version");
        return (sv instanceof Integer) ? (Integer) sv : 0;
    }

    /** 当前命令摘要（唯一事实源 = SQL 函数；`schema_version` 取自动作注册表 ⇒ 改 Schema 必使旧审批摘要不匹配）。 */
    public String commandDigest(long planId, String action) {
        try (Connection c = dataSource.getConnection()) {
            return computeDigest(c, planId, schemaVersionOf(action));
        } catch (SQLException e) {
            return null;
        }
    }

    private String hmacHex(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(precheckSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC 计算失败（precheck 密钥不可用）", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    // ------------------------------------------------------------------
    // 恢复领取与收口
    // ------------------------------------------------------------------

    private boolean recoverOne(long executionId, int expectedFence, String workerId, String trigger) {
        try (Connection c = dataSource.getConnection()) {
            Map<String, Object> row = readExecution(c, executionId);
            if (row == null) {
                return false;
            }
            int status = number(row.get("status")).intValue();
            if (status != EXEC_EXECUTING && status != EXEC_VERIFYING && status != EXEC_RECOVERING) {
                return false;
            }
            // 领取（授权收回的唯一时点 = 本事务成功提交）：条件更新 + fence+1 + 新 owner/租约
            c.setAutoCommit(false);
            int rows;
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ops_repair_execution SET status = ?, fence = fence + 1, recovery_owner = ?,"
                            + " recovery_lease_until = DATE_ADD(NOW(), INTERVAL ? SECOND)"
                            + " WHERE id = ? AND fence = ? AND status IN (1,2,3)"
                            + " AND (recovery_lease_until IS NULL OR recovery_lease_until < NOW())")) {
                ps.setInt(1, EXEC_RECOVERING);
                ps.setString(2, workerId);
                ps.setInt(3, recoveryLeaseSeconds);
                ps.setLong(4, executionId);
                ps.setInt(5, expectedFence);
                rows = ps.executeUpdate();
            }
            if (rows != 1) {
                c.rollback();
                c.setAutoCommit(true);
                return false;    // 双 worker 只有一个拿到；领不到 ⇒ 不重放写
            }
            int newFence = expectedFence + 1;
            long planId = number(row.get("plan_id")).longValue();
            Long orderId = parseLong(row.get("order_id"));
            String serviceKey = str(row.get("idempotency_key"));
            long incidentId = 0L;
            try (PreparedStatement ps = c.prepareStatement("SELECT incident_id FROM ops_repair_plan WHERE id = ?")) {
                ps.setLong(1, planId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        incidentId = rs.getLong(1);
                    }
                }
            }
            insertAudit(c, incidentId, SVC_RECOVERY_WORKER, "RECOVER", String.valueOf(status), String.valueOf(EXEC_RECOVERING),
                    jsonObj("worker_id", workerId, "execution_id", executionId, "plan_id", planId,
                            "fence", newFence, "trigger", trigger),
                    "exec:" + executionId + ":recovery:" + newFence, null);
            c.commit();
            c.setAutoCommit(true);

            // 领取成功后（授权已收回）才跑**本动作的完整判定集**并四分收口
            // （🔴 动作取自执行行冻结列，⛔ 不猜：同一枚 `recovers` 也要能收非支付动作的残留）
            String action = str(row.get("action"));
            OpsRepairVerifier.Result vr = verifier.verifyForAction(action,
                    orderId == null ? -1L : orderId, executionId, serviceKey);
            // 🔴 异步动作：还在重领上限内 ⇒ 再续一轮（⛔ 不落终态）；超上限 ⇒ 按「超窗仍不可确认」转终态 ESCALATED
            boolean asyncPending = ASYNC_ACTIONS.contains(action) && newFence <= MAX_ASYNC_RECOVERY_ATTEMPTS;
            Settlement settlement = settle(vr, null, asyncPending);
            c.setAutoCommit(false);
            if (settlement.awaitingAsync) {
                // 本轮仍「未排空」：状态保持 RECOVERING、租约已在上面那次领取 UPDATE 里刷新过 ⇒ 只补审计、收工
                insertAudit(c, incidentId, SVC_RECOVERY_WORKER, "RECOVER_PENDING",
                        String.valueOf(EXEC_RECOVERING), String.valueOf(EXEC_RECOVERING),
                        jsonObj("execution_id", executionId, "plan_id", planId, "outcome_code", settlement.outcomeCode,
                                "fence", newFence, "reason", "ASYNC_AWAITING", "trigger", trigger),
                        "exec:" + executionId + ":pending:" + newFence, null);
                c.commit();
                c.setAutoCommit(true);
                return true;
            }
            boolean moved = moveExecution(c, executionId, EXEC_RECOVERING, settlement.execStatus, newFence,
                    new Terminal(settlement.outcomeCode, verifyResultJson(vr), afterStateJson(vr), null, null));
            if (!moved) {
                c.rollback();
                c.setAutoCommit(true);
                return false;   // 旧请求迟到 / 失权 ⇒ ⛔ 不覆盖终态、⛔ 不发布成功结论
            }
            closePlan(c, planId, settlement.planTo, SVC_RECOVERY_WORKER, "复查收口（fence=" + newFence + "）");
            updateIncident(c, incidentId, settlement.incidentStatus);
            insertAudit(c, incidentId, SVC_RECOVERY_WORKER,
                    "VERIFY", String.valueOf(EXEC_RECOVERING), String.valueOf(settlement.execStatus),
                    jsonObj("execution_id", executionId, "plan_id", planId, "outcome_code", settlement.outcomeCode,
                            "fence", newFence, "trigger", trigger),
                    "exec:" + executionId + ":" + (settlement.execStatus == EXEC_VERIFIED ? "success" : "failure")
                            + ":" + newFence, null);
            c.commit();
            c.setAutoCommit(true);
            return true;
        } catch (SQLException e) {
            LOGGER.error("复查收口失败（execution_id={}）：{}", executionId, e.getMessage());
            return false;
        }
    }

    /** 失败分支：执行 1→3 RECOVERING（条件更新带 fence）+ 审计（⛔ 不判失败）。 */
    private void enterRecovering(Connection c, long incidentId, long executionId, long planId, Long orderId,
                                 String serviceKey, int fence, String actor, String requestId, String reason) {
        try {
            c.setAutoCommit(false);
            boolean moved = moveExecution(c, executionId, EXEC_EXECUTING, EXEC_RECOVERING, fence,
                    new Terminal("INCONCLUSIVE", null, null, "REMOTE_UNKNOWN", "Feign 异常/超时：" + reason));
            if (moved) {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE ops_repair_execution SET recovery_owner = ?,"
                                + " recovery_lease_until = DATE_ADD(NOW(), INTERVAL ? SECOND)"
                                + " WHERE id = ? AND status = ? AND fence = ?")) {
                    ps.setString(1, workerId);
                    ps.setInt(2, recoveryLeaseSeconds);
                    ps.setLong(3, executionId);
                    ps.setInt(4, EXEC_RECOVERING);
                    ps.setInt(5, fence);
                    ps.executeUpdate();
                }
                insertAudit(c, incidentId, SVC_GATEWAY, "RECOVER_PENDING", "1", "3",
                        jsonObj("execution_id", executionId, "plan_id", planId, "order_id", orderId,
                                "operator", actor, "fence", fence, "reason", reason),
                        "exec:" + executionId + ":recovery:" + fence, requestId);
            }
            c.commit();
            c.setAutoCommit(true);
        } catch (SQLException e) {
            safeRollback(c);
            LOGGER.error("转 RECOVERING 失败（execution_id={}，交下一轮恢复扫描）：{}", executionId, e.getMessage());
        }
    }

    private static final class Settlement {
        final int execStatus;
        final int planTo;
        final String outcomeCode;
        final Integer incidentStatus;
        /** 异步动作「未排空」：**非终态** —— 不落终态字段、计划留在 `VERIFYING(6)`、incident 不动，交恢复扫描轮询。 */
        final boolean awaitingAsync;

        Settlement(int execStatus, int planTo, String outcomeCode, Integer incidentStatus) {
            this(execStatus, planTo, outcomeCode, incidentStatus, false);
        }

        Settlement(int execStatus, int planTo, String outcomeCode, Integer incidentStatus, boolean awaitingAsync) {
            this.execStatus = execStatus;
            this.planTo = planTo;
            this.outcomeCode = outcomeCode;
            this.incidentStatus = incidentStatus;
            this.awaitingAsync = awaitingAsync;
        }
    }

    /**
     * 四分结论（02 §3.5：本次已提交 / 他方完成 / 未生效 / 不可确认；「他方完成」⛔ 不入成功分子）。
     *
     * <p>🔴 本批新增第五条分流（🟠 偏离，见 {@link #ASYNC_ACTIONS}）：**异步动作**在「读不到权威终态」时
     * ⛔ 不落终态 ESCALATED，改走**非终态** {@code awaitingAsync} ⇒ 由恢复扫描带租约轮询，直到排空（VERIFIED）
     * 或超过 {@link #MAX_ASYNC_RECOVERY_ATTEMPTS} 次重领（转终态 ESCALATED）。理由：异步动作执行口返回时
     * 库侧**必然**还没落终态 —— 用同步口径判它，等于把「还没跑完」写成「不可确认」（02 §3.5 明禁把未定状态当终态）。
     */
    private Settlement settle(OpsRepairVerifier.Result vr, String portalOutcome, boolean asyncPending) {
        if (vr.isVerified()) {
            // 🔴 R3（B-04，用户令）：幂等 no-op = 「他方完成」⇒ 结果码单列，⛔ 不入成功分子
            //    （仪表盘 `verified` 只数 `status=4 AND outcome_code='RECONCILED'` 那一支）。
            //    业务目标确实达成了（订单已关/已付）⇒ 状态仍是 VERIFIED / 计划 RESOLVED，⛔ 不升级成 ESCALATED。
            if ("ALREADY_PAID_OTHER".equals(portalOutcome)) {
                return new Settlement(EXEC_VERIFIED, PLAN_RESOLVED, "ALREADY_PAID_OTHER", INCIDENT_RESOLVED);
            }
            return new Settlement(EXEC_VERIFIED, PLAN_RESOLVED, "RECONCILED", INCIDENT_RESOLVED);
        }
        if (OpsRepairVerifier.FAILED.equals(vr.conclusion)) {
            if ("ALREADY_PAID_OTHER".equals(portalOutcome)) {
                return new Settlement(EXEC_ESCALATED, PLAN_ESCALATED, "ALREADY_PAID_OTHER", INCIDENT_ESCALATED);
            }
            return new Settlement(EXEC_FAILED, PLAN_FAILED, "NOT_EFFECTIVE", null);
        }
        if (asyncPending) {
            return new Settlement(EXEC_RECOVERING, PLAN_VERIFYING, "AWAITING_ASYNC", null, true);
        }
        return new Settlement(EXEC_ESCALATED, PLAN_ESCALATED, "INCONCLUSIVE", INCIDENT_ESCALATED);
    }

    // ------------------------------------------------------------------
    // SQL 原语
    // ------------------------------------------------------------------

    private Map<String, Object> readPlan(Connection c, long planId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT p.id, p.incident_id, p.version, p.action, p.status, p.risk_level, p.approved_by,"
                        + " p.approved_command_digest, p.create_time, TIMESTAMPDIFF(SECOND, p.create_time, NOW()) AS age_seconds,"
                        + " CAST(p.params AS CHAR) AS params_text, CAST(p.preconditions AS CHAR) AS preconditions_text,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_id')) AS order_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.amount')) AS amount_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.currency')) AS currency_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.relation_id')) AS relation_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.limit')) AS limit_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.batch_limit')) AS batch_limit_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.sku_id')) AS sku_id_raw,"
                        // 🔴 MO-WRAP-R1：D-4 券配额回写的目标键。⛔ 漏这一行 ⇒ 执行器里 `coupon_id_raw`
                        //    永远是 null ⇒ 请求体 `coupon_id=null` ⇒ portal 侧读成"缺参"而不是"券不存在"。
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.coupon_id')) AS coupon_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.expect_status')) AS expect_status_raw,"
                        // 🔴 MO-WRAP-W3：D-1 处理退货申请的三枚参数键（漏了 ⇒ 执行器读成"缺参"而不是"申请单不存在"）。
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.apply_id')) AS apply_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.return_amount')) AS return_amount_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.company_address_id')) AS company_address_id_raw"
                        + " FROM ops_repair_plan p WHERE p.id = ?")) {
            ps.setLong(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowOf(rs) : null;
            }
        }
    }

    private String computeDigest(Connection c, long planId, int schemaVersion) throws SQLException {
        if (schemaVersion <= 0) {
            // 动作未注册 / 无 params 契约 ⇒ 无摘要可比 ⇒ ⛔ 不调函数（返回 null = 必不匹配，失败关闭，04 §F-42）
            return null;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT ops_compute_command_digest(?, ?)")) {
            ps.setLong(1, planId);
            ps.setInt(2, schemaVersion);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private Integer readIncidentStatus(Connection c, long incidentId) throws SQLException {
        if (incidentId <= 0) {
            return null;
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT status FROM ops_incident WHERE id = ?")) {
            ps.setLong(1, incidentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? (Integer) rs.getInt(1) : null;
            }
        }
    }

    private void updateIncident(Connection c, long incidentId, Integer target) throws SQLException {
        if (incidentId <= 0 || target == null) {
            return;
        }
        if (target == INCIDENT_RESOLVED) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ops_incident SET status = 4, resolved_at = NOW() WHERE id = ? AND status IN (2,3,5)")) {
                ps.setLong(1, incidentId);
                ps.executeUpdate();
            }
        } else if (target == INCIDENT_ESCALATED) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE ops_incident SET status = 5 WHERE id = ? AND status IN (1,2,3)")) {
                ps.setLong(1, incidentId);
                ps.executeUpdate();
            }
        }
    }

    private Map<String, Object> readExecutionByPlan(Connection c, long planId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, status, fence, idempotency_key FROM ops_repair_execution WHERE plan_id = ?")) {
            ps.setLong(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowOf(rs) : null;
            }
        }
    }

    private Map<String, Object> readExecution(Connection c, long executionId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, plan_id, plan_version, order_id, action, status, fence, idempotency_key"
                        + " FROM ops_repair_execution WHERE id = ?")) {
            ps.setLong(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowOf(rs) : null;
            }
        }
    }

    private int currentExecutionStatus(Connection c, long executionId) {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT status FROM ops_repair_execution WHERE id = ?")) {
            ps.setLong(1, executionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        } catch (SQLException e) {
            return -1;
        }
    }

    private long insertExecution(Connection c, Map<String, Object> plan, int version, long targetId, String action,
                                 String digest, String precheckId, String serviceKey) throws SQLException {
        // 🔴 只插 G-47 授权清单里的 9 列（status 不在清单 ⇒ 新建只能是 EXECUTING(1)，由 DDL 默认给）
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_repair_execution (plan_id, plan_version, order_id, action, params_digest,"
                        + " params_snapshot, preconditions_snapshot, idempotency_key, precheck_result)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, number(plan.get("id")).longValue());
            ps.setInt(2, version);
            // 声明了单目标的动作 ⇒ 真目标主键；无单目标批量动作 ⇒ NO_SINGLE_TARGET_ID（0），
            // 不存在「目标键缺了却落 0」的路径（那一路在 execute 的前置 409 已叫停）。
            ps.setLong(3, targetId);
            ps.setString(4, action);
            ps.setString(5, digest);
            ps.setString(6, str(plan.get("params_text")));
            ps.setString(7, str(plan.get("preconditions_text")));
            ps.setString(8, serviceKey);
            ps.setString(9, jsonObj("precheck_id", precheckId, "checked_at", System.currentTimeMillis()));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        }
        throw new SQLException("插入执行记录未取回主键");
    }

    private void updateRecoveryLease(Connection c, long executionId, Integer fence, int leaseSeconds) throws SQLException {
        String sql = fence == null
                ? "UPDATE ops_repair_execution SET recovery_lease_until = DATE_ADD(NOW(), INTERVAL ? SECOND) WHERE id = ?"
                : "UPDATE ops_repair_execution SET recovery_lease_until = DATE_ADD(NOW(), INTERVAL ? SECOND)"
                + " WHERE id = ? AND fence = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, leaseSeconds);
            ps.setLong(2, executionId);
            if (fence != null) {
                ps.setInt(3, fence);
            }
            ps.executeUpdate();
        }
    }

    private static final class Terminal {
        final String outcomeCode;
        final String verifyJson;
        final String afterJson;
        final String errorCode;
        final String errorMsg;

        Terminal(String outcomeCode, String verifyJson, String afterJson, String errorCode, String errorMsg) {
            this.outcomeCode = outcomeCode;
            this.verifyJson = verifyJson;
            this.afterJson = afterJson;
            this.errorCode = errorCode;
            this.errorMsg = errorMsg;
        }
    }

    /** 条件更新（status + fence 双条件）；命中 0 行 = 已被他人夺权/已终态 ⇒ ⛔ 不覆盖。 */
    private boolean moveExecution(Connection c, long executionId, int fromStatus, int toStatus, int fence,
                                  Terminal terminal) throws SQLException {
        String sql = terminal == null
                ? "UPDATE ops_repair_execution SET status = ? WHERE id = ? AND status = ? AND fence = ?"
                : "UPDATE ops_repair_execution SET status = ?, outcome_code = ?, verify_result = ?, after_state = ?,"
                + " error_code = ?, error_msg = ?, finished_at = NOW()"
                + " WHERE id = ? AND status = ? AND fence = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setInt(i++, toStatus);
            if (terminal != null) {
                ps.setString(i++, terminal.outcomeCode);
                setJson(ps, i++, terminal.verifyJson);
                setJson(ps, i++, terminal.afterJson);
                ps.setString(i++, terminal.errorCode);
                ps.setString(i++, terminal.errorMsg);
            }
            ps.setLong(i++, executionId);
            ps.setInt(i++, fromStatus);
            ps.setInt(i, fence);
            return ps.executeUpdate() == 1;
        }
    }

    private Map<String, Object> readPlanState(Connection c, long planId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT status FROM ops_repair_plan WHERE id = ?")) {
            ps.setLong(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowOf(rs) : null;
            }
        }
    }

    /** 计划收口：5→6（若仍在 EXECUTING）再 6→终态；已经是终态则不动（幂等）。 */
    private void closePlan(Connection c, long planId, int planTo, String actor, String reason) throws SQLException {
        Map<String, Object> row = readPlanState(c, planId);
        if (row == null) {
            return;
        }
        int st = number(row.get("status")).intValue();
        if (st == PLAN_EXECUTING) {
            Transition t = callTransition(c, planId, PLAN_EXECUTING, PLAN_VERIFYING, actor, reason);
            if (t != null && "TRANSITIONED".equals(t.resultCode)) {
                st = PLAN_VERIFYING;
            }
        }
        if (st == PLAN_VERIFYING) {
            callTransition(c, planId, PLAN_VERIFYING, planTo, actor, reason);
        }
    }

    private static final class Transition {
        final String resultCode;
        final String reason;
        final Integer actualStatus;

        Transition(String resultCode, String reason, Integer actualStatus) {
            this.resultCode = resultCode;
            this.reason = reason;
            this.actualStatus = actualStatus;
        }
    }

    private Transition callTransition(Connection c, long planId, int fromStatus, int toStatus, String actor, String reason)
            throws SQLException {
        try (CallableStatement cs = c.prepareCall("{CALL ops_plan_transition(?,?,?,?,?)}")) {
            cs.setLong(1, planId);
            cs.setInt(2, fromStatus);
            cs.setInt(3, toStatus);
            cs.setString(4, actor);
            cs.setString(5, reason);
            try (ResultSet rs = cs.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Transition(rs.getString("result_code"), rs.getString("reason"), (Integer) rs.getObject("actual_status"));
            }
        }
    }

    private void insertAudit(Connection c, long incidentId, String actor, String action, String beforeState,
                             String afterState, String detailJson, String eventKey, String requestId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_audit_event (incident_id, actor, action, before_state, after_state, detail, request_id, event_key)"
                        + " VALUES (?,?,?,?,?,?,?,?)")) {
            if (incidentId > 0) {
                ps.setLong(1, incidentId);
            } else {
                ps.setNull(1, java.sql.Types.BIGINT);
            }
            ps.setString(2, actor);
            ps.setString(3, action);
            ps.setString(4, beforeState);
            ps.setString(5, afterState);
            setJson(ps, 6, detailJson);
            ps.setString(7, requestId);
            ps.setString(8, eventKey);
            ps.executeUpdate();
        }
    }

    /** 安全拒绝类审计（{@code sec:{request_id}:{action}}）；失败只告警，⛔ 不掩盖本来的拒绝结论。 */
    private void auditSecurity(Connection c, long incidentId, String actor, String requestId, String action) {
        String key = "sec:" + (requestId == null || requestId.isBlank() ? "no-req-id" : requestId) + ":" + action;
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            insertAudit(tx, incidentId, actor == null ? "unknown" : actor, action, null, null,
                    jsonObj("reject", action, "request_id", requestId), key, requestId);
            tx.commit();
        } catch (SQLException e) {
            LOGGER.error("安全拒绝审计写入失败（⛔ 失败关闭：本次操作已被拒绝）：{}: {}", key, e.getMessage());
        }
    }

    private static String describe(Transition t) {
        return t == null ? "无结果集" : (t.resultCode + "｜" + t.reason + "｜actual_status=" + t.actualStatus);
    }

    /** 按 {@code action_id} 从注册表取条目（唯一真源，⛔ 不在代码里养第二份清单）。未注册 ⇒ {@code null}。 */
    private Map<String, Object> findRegisteredAction(String action) {
        if (action == null || action.isBlank()) {
            return null;
        }
        for (Map<String, Object> item : actionRegistry.list()) {
            if (action.equals(str(item.get("name")))) {
                return item;
            }
        }
        return null;
    }

    private String verifyResultJson(OpsRepairVerifier.Result vr) {
        List<String> items = new ArrayList<>();
        for (OpsRepairVerifier.InvariantReading r : vr.readings) {
            items.add(jsonObj("invariant_id", r.invariantId, "pass", r.pass, "actual", jsonOfMap(r.actual)));
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(items.get(i));
        }
        return sb.append(']').toString();
    }

    private String afterStateJson(OpsRepairVerifier.Result vr) {
        for (OpsRepairVerifier.InvariantReading r : vr.readings) {
            if ("V1".equals(r.invariantId)) {
                return jsonOfMap(r.actual);
            }
        }
        return null;
    }

    private static long bodyCode(Map<String, Object> response) {
        if (response == null) {
            return -1L;
        }
        Object code = response.get("code");
        if (code instanceof Number) {
            return ((Number) code).longValue();
        }
        if (code != null) {
            try {
                return Long.parseLong(String.valueOf(code).trim());
            } catch (NumberFormatException ignored) {
                return -1L;
            }
        }
        return -1L;
    }

    private static String bodyString(Map<String, Object> response, String key) {
        if (response == null || response.get(key) == null) {
            return null;
        }
        return String.valueOf(response.get(key));
    }

    /** 信封 {@code data} 里的同名键（portal 各口的业务结果码都在这一层）。 */
    private static String bodyDataString(Map<String, Object> response, String key) {
        Object data = response == null ? null : response.get("data");
        if (data instanceof Map<?, ?> map && map.get(key) != null) {
            return String.valueOf(map.get(key));
        }
        return null;
    }

    /**
     * 🔴 R3（B-04）：portal 的 `outcome_code` 两种形状都认 —— 顶层（网关自造信封）与 `data.*`（portal 各口）。
     * 原先只读顶层 ⇒ 对 portal 真实回包永远拿到 null ⇒ settle 的「他方完成」分支是死代码。
     */
    static String portalOutcomeOf(Map<String, Object> response) {
        String top = bodyString(response, "outcome_code");
        return top != null ? top : bodyDataString(response, "outcome_code");
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static Map<String, Object> rowOf(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        java.sql.ResultSetMetaData meta = rs.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            row.put(meta.getColumnLabel(i).toLowerCase(), rs.getObject(i));
        }
        return row;
    }

    private static Number number(Object v) {
        return v == null ? 0 : (Number) v;
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Long parseLong(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        int dot = s.indexOf('.');
        if (dot >= 0) {
            s = s.substring(0, dot);
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 🔴 R4（B-10）前置的适用范围：注册表 `params_schema.fields` 声明了这五条单目标键之一才算「有目标」。 */
    static final Set<String> SINGLE_TARGET_PARAM_KEYS =
            Set.of("order_id", "relation_id", "sku_id", "coupon_id", "apply_id");

    /** 无单目标动作在执行行 `order_id`（NOT NULL）里落的值：0 = 批量动作没有单个目标对象。 */
    static final long NO_SINGLE_TARGET_ID = 0L;

    /**
     * 该动作在注册表里是否**声明了单目标**（`params_schema.fields` 含 {@link #SINGLE_TARGET_PARAM_KEYS} 之一）。
     *
     * <p>批量/无单目标动作（`run_timeout_cancel_sweep` 只声明 `batch_limit`、`replay_es_sync_failure`
     * 只声明 `limit`）返回 false ⇒ 目标主键前置不适用；未注册（schema=null）同样 false，
     * 由后面的「未注册」闸兜底（⛔ 不把「未注册」误报成「缺目标」）。
     */
    static boolean declaresSingleTarget(Map<String, Object> schema) {
        if (schema == null) {
            return false;
        }
        Object fields = schema.get("fields");
        if (!(fields instanceof List<?> list)) {
            return false;
        }
        for (Object raw : list) {
            if (raw instanceof Map<?, ?> field) {
                Object name = field.get("name");
                if (name != null && SINGLE_TARGET_PARAM_KEYS.contains(String.valueOf(name))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String truncate(String v, int max) {
        if (v == null) {
            return null;
        }
        return v.length() <= max ? v : v.substring(0, max);
    }

    private static void setJson(PreparedStatement ps, int index, String json) throws SQLException {
        if (json == null) {
            ps.setNull(index, java.sql.Types.VARCHAR);
        } else {
            ps.setString(index, json);
        }
    }

    private static void safeRollback(Connection c) {
        try {
            c.rollback();
            c.setAutoCommit(true);
        } catch (SQLException ignored) {
            // 回滚失败已经是最坏情况，交由连接池丢弃该连接
        }
    }

    /**
     * 只把 MySQL **1062（Duplicate entry）** 当作「并发同计划」的兜底信号。
     *
     * <p>🔴 R4（B-08）：原实现是 `SQLState.startsWith("23")` —— 23xxx 整族（23000 完整性约束里的
     * 1452 外键、3819 check、1048 非空…）都会被当"并发"接住 ⇒ 真错误被静默改写成
     * 「幂等命中 / 返回已有执行」，运维读不到那次失败。这里按 **vendor code 1062 + SQLState 23000** 双条件收窄。
     */
    private static boolean isDuplicateKey(SQLException e) {
        String state = e.getSQLState();
        return "23000".equals(state) && e.getErrorCode() == 1062;
    }

    /** 极简 JSON 构造（⛔ 不引第三方序列化，也⛔ 让语言默认序列化决定顺序）。 */
    private static String jsonObj(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(jsonString(String.valueOf(kv[i]))).append(':').append(jsonValue(kv[i + 1]));
        }
        return sb.append('}').toString();
    }

    private static String jsonOfMap(Map<String, Object> map) {
        if (map == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(jsonString(e.getKey())).append(':').append(jsonValue(e.getValue()));
        }
        return sb.append('}').toString();
    }

    private static String jsonValue(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        return jsonString(String.valueOf(v));
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
