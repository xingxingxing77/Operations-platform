package com.dev.mall.admin.ops.repair;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.shared.client.PortalOpsClient;
import com.dev.mall.admin.ops.repair.ActionRegistry;
import com.dev.mall.admin.order.dto.OmsUpdateStatusParam;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import com.dev.mall.admin.order.service.OmsOrderService;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import com.dev.mall.admin.marketing.service.SeckillStockAdminService;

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
 * MallOps 修复执行网关：把一条已获准执行的修复计划真正执行完。
 *
 * <p>一次执行分四步：在短事务里把计划迁到执行态并冻结执行记录，调用动作自己的执行入口，
 * 由 {@link OpsRepairVerifier} 独立重读业务数据判定结果，最后在同一事务里回写执行记录、计划、事件与审计。
 * 全程写 {@code ops_repair_execution} 与 {@code ops_audit_event}。网关不自行判定修复是否成功，
 * 终态只来自验证器的判定结果。
 *
 * <p>关键约束：
 * <ul>
 *   <li>短事务：状态迁移、执行记录冻结与受理审计在一个事务里提交（{@code autoCommit=false}）。
 *       不使用 Spring 的 {@code @Transactional}，因为 Feign 调用不在事务内。提交后才发起远端调用，
 *       不持执行记录的行锁等待外部响应。</li>
 *   <li>命令摘要只有一个来源：只调用数据库函数 {@code ops_compute_command_digest(plan_id, schema_version)}
 *       重算，与审批用的是同一个函数，Java 侧不再写第二套规范化。执行记录的 {@code params_digest}
 *       冻结这次重算的结果，{@code params_snapshot} 冻结计划行 {@code params} 的原始文本
 *       （MySQL 的 JSON 列会规范化存储，字段顺序稳定）。
 *       若改成 Java 侧拼 JSON，审批与执行就可能针对不同内容，等于给「审批 A、执行 B」开口子。</li>
 *   <li>计划状态只能通过存储过程迁移：批准走 {@code ops_approve_plan}（不在本类），其余一律走
 *       {@code ops_plan_transition}；{@code ops_writer_admin} 账号对计划表没有 UPDATE 权限，直接改也改不动。</li>
 *   <li>审计身份分两轨：服务自身操作固定记为 {@code svc:gateway} 或 {@code svc:recovery-worker}，
 *       细节写 {@code detail}；发起本次执行的登录用户写进 {@code detail.operator}，后台动作不冒用登录用户名。</li>
 *   <li>审计幂等键格式为 {@code exec:{execution_id}:{phase}:{fence}}，
 *       {@code phase} 只取 {@code attempt}、{@code success}、{@code failure}、{@code recovery}、{@code pending}。
 *       {@code pending} 表示执行仍在 RECOVERING 等待异步动作排空，既不是终局失败也不是恢复领取，
 *       不要新增其他取值。</li>
 *   <li>fencing：所有执行状态更新都是条件更新（{@code WHERE id=? AND status=? AND fence=?}）。
 *       恢复流程必须先成功领取（条件更新、{@code fence+1}、写入 {@code recovery_owner}）才能下结论；
 *       未领到之前只能保持 RECOVERING。读超时不等于远端操作已经终止。</li>
 * </ul>
 *
 * <p>缺少配置时启动失败是刻意设计：{@code mall.ops.repair.precheck-secret} 的 {@code @Value}
 * 没有默认值，配置文件里也没有这一项（真实值来自 Nacos 或环境变量），缺失会直接启动失败。
 * 不要硬编码密钥，也不要补一个弱默认值。整个类由 {@code mall.ops.enabled=true} 控制，
 * 开关关闭时不会被注册，也就不会要求这个密钥。
 *
 * <p>打开 {@code mall.ops.enabled} 的集成测试必须同时提供 {@code mall.ops.repair.precheck-secret}，
 * 否则 Spring 上下文无法启动，例如 {@code ActionRegistryIT}、{@code OpsDiagnosisIT}、
 * {@code OpsTraceTimelineIT}。默认的单元测试不打开该开关，因此不受影响。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairGateway implements ApplicationRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsRepairGateway.class);

    /** 审计身份：服务自身发起的动作使用固定名字，不冒用登录用户名。 */
    public static final String SVC_GATEWAY = "svc:gateway";
    public static final String SVC_VERIFIER = "svc:verifier";
    public static final String SVC_RECOVERY_WORKER = "svc:recovery-worker";

    /** 修复计划状态码，与 {@code ops_repair_plan.status} 的取值一致。 */
    public static final int PLAN_READY = 1;
    public static final int PLAN_PRECHECKED = 2;
    public static final int PLAN_APPROVED = 4;
    public static final int PLAN_EXECUTING = 5;
    public static final int PLAN_VERIFYING = 6;
    public static final int PLAN_RESOLVED = 7;
    public static final int PLAN_FAILED = 8;
    public static final int PLAN_ESCALATED = 9;
    public static final int PLAN_STALE = 10;

    /** 执行记录状态码，与 {@code ops_repair_execution.status} 的取值一致。 */
    public static final int EXEC_EXECUTING = 1;
    public static final int EXEC_VERIFYING = 2;
    public static final int EXEC_RECOVERING = 3;
    public static final int EXEC_VERIFIED = 4;
    public static final int EXEC_FAILED = 5;
    public static final int EXEC_ESCALATED = 6;

    /** 事件状态码：处理中 / 等待修复 / 已解决 / 已升级。 */
    private static final int INCIDENT_IN_PROGRESS = 2;
    private static final int INCIDENT_WAITING_REPAIR = 3;
    private static final int INCIDENT_RESOLVED = 4;
    private static final int INCIDENT_ESCALATED = 5;

    /** 结果信封里的 code：失败也返回 HTTP 200，通过 body 里的 code 区分；423 表示 L3 风险动作被禁止执行。 */
    public static final long CODE_ACCEPTED = 202L;
    public static final long CODE_NOT_FOUND = 404L;
    public static final long CODE_CONFLICT = 409L;
    public static final long CODE_RISK_FORBIDDEN = 423L;
    public static final long CODE_SERVER_ERROR = 500L;

    private final DataSource dataSource;
    private final OpsRepairVerifier verifier;
    private final PortalOpsClient portalOpsClient;
    /** 动作注册表：执行前独立复核动作已注册且已启用，不依赖预检阶段是否拦过。 */
    private final ActionRegistry actionRegistry;
    /** 秒杀余量重推动作（reconcile_seckill_stock）的执行入口：写入就在 mall-admin 内，不经 portal，也不发 HTTP。 */
    private final SeckillStockAdminService seckillStockAdminService;
    /** ES 失败账重放动作（replay_es_sync_failure）的执行入口：也在 mall-admin 内，由 InternalProductIndexSyncController 提供。 */
    private final ProductIndexSyncService productIndexSyncService;
    /** 恢复被误软删的进行中订单（restore_order_visibility）的执行件：同在 mall-admin 内，不经 portal，也不发 HTTP。 */
    private final OmsOrderService omsOrderService;
    /** 处理退货申请（确认退货 0→1）的执行件：写入在 mall-admin 内，不经 portal。 */
    private final OmsOrderReturnApplyService returnApplyService;

    /**
     * 动作名到执行器的路由表。
     *
     * <p>早先的路由是隐式的：无论什么动作都调用支付对账接口，多启用一个动作就会被误送到支付端点。
     * 现在按动作显式分派，未登记执行器的动作一律拒绝（{@code 409 OPS_ACTION_NO_EXECUTOR}，无副作用）。
     * 路由表暂放在代码里，新增动作时需要在这里登记执行器。
     */
    /** 订单支付状态对账（reconcile_order_payment）：目标是订单。 */
    private static final String ACTION_RECONCILE_ORDER_PAYMENT = "reconcile_order_payment";
    /** 按订单退回优惠券（return_coupon_by_order）：目标是订单。 */
    private static final String ACTION_RETURN_COUPON_BY_ORDER = "return_coupon_by_order";
    /** 秒杀余量重推：目标主键在计划 params 里叫 {@code relation_id}，执行入口接收的参数名是 {@code seckillGoodsId}。 */
    private static final String ACTION_RECONCILE_SECKILL_STOCK = "reconcile_seckill_stock";
    /** ES 同步失败账重放（replay_es_sync_failure）：计划 params 只有 {@code limit}。 */
    private static final String ACTION_REPLAY_ES_SYNC_FAILURE = "replay_es_sync_failure";
    /**
     * 批量扫描并取消超时未支付订单（run_timeout_cancel_sweep）：没有单个目标对象，计划 params 只有
     * {@code batch_limit}，取不到 {@code order_id} 或 {@code relation_id}，执行记录的 {@code order_id} 落空是预期行为。
     */
    private static final String ACTION_RUN_TIMEOUT_CANCEL_SWEEP = "run_timeout_cancel_sweep";
    /** 已支付订单的关单处理（close_paid_order）：执行入口在 portal 的关单接口，不是通用对账接口。 */
    private static final String ACTION_CLOSE_PAID_ORDER = "close_paid_order";

    /**
     * 锁定账修复（reconcile_stock_lock_ledger）：目标主键在计划 params 里叫 {@code sku_id}
     * （即 {@code pms_sku_stock.id}），同样冻结进 {@code ops_repair_execution.order_id} 列
     * （列名沿用，语义是目标对象主键，与秒杀余量动作的 {@code relation_id} 同类）。
     */
    private static final String ACTION_RECONCILE_STOCK_LOCK_LEDGER = "reconcile_stock_lock_ledger";

    /** 按订单重算并修正库存变化量（reconcile_order_stock_delta）：目标是订单。 */
    private static final String ACTION_RECONCILE_ORDER_STOCK_DELTA = "reconcile_order_stock_delta";

    /** 修复订单收货状态（reconcile_receive_status）：目标是订单。 */
    private static final String ACTION_RECEIVE_STATUS = "reconcile_receive_status";
    /** 券配额对账回写（reconcile_coupon_quota）：目标是券模板，不是订单或 sku。 */
    private static final String ACTION_RECONCILE_COUPON_QUOTA = "reconcile_coupon_quota";
    /** 恢复订单可见性（restore_order_visibility）：撤销误加的软删标记。 */
    private static final String ACTION_RESTORE_ORDER_VISIBILITY = "restore_order_visibility";
    /** 处理退货申请（handle_return_apply）：固定为确认退货（status 0→1），params 为 apply_id、return_amount、company_address_id。 */
    private static final String ACTION_HANDLE_RETURN_APPLY = "handle_return_apply";
    /** 退款结果对账（reconcile_refund_status）：params 只有 apply_id，执行入口在 portal，由它向支付通道查询权威结果。 */
    private static final String ACTION_RECONCILE_REFUND_STATUS = "reconcile_refund_status";
    /**
     * 执行已批准的退款（execute_approved_refund）：经本模块的退款服务转调 portal 的
     * {@code /internal/returnApply/{id}/refund}，状态门、物流单号门、金额门和幂等号都在 portal 侧校验。
     *
     * <p>该动作默认保持 {@code enabled=false}，只用于本地桩通道验证流程形状；真实支付通道凭据配齐前不要打开。
     * portal 返回的业务拒绝（抛 {@link ApiException}）按明确拒绝处理，不进入 RECOVERING。
     */
    private static final String ACTION_EXECUTE_APPROVED_REFUND = "execute_approved_refund";

    /**
     * 异步动作集合：这些动作的执行入口只把任务入队就返回，库里的终态由别的线程稍后写入
     * （例如失败账重放由 {@code es-index-sync} 线程刷成功后才销账）。
     * 网关对它们读不到权威终态时不落终态，而是转成带租约的非终态 RECOVERING，
     * 由恢复扫描轮询直到写终态（见 {@link #settle} 与 {@link #recoverOne}）。
     *
     * <p>这份名单放在代码里，与执行器路由表同一处维护；新增异步动作时两处都要登记。
     */
    private static final Set<String> ASYNC_ACTIONS = Set.of(ACTION_REPLAY_ES_SYNC_FAILURE);

    /** 异步动作被恢复扫描重领的上限（每次重领 fence 加一）；超过后按「超时仍不可确认」转终态 ESCALATED，不无限轮询。 */
    private static final int MAX_ASYNC_RECOVERY_ATTEMPTS = 5;

    /**
     * 批量动作的独立超时：连接 30 秒、读取 120 秒。
     * 客户端默认的 5 秒适合单对象动作；批量扫描的耗时与批大小成正比，套用默认值会把
     * 「批次还没跑完」误判成响应丢失，导致恢复扫描重复处理同一批。仍然是有界值。
     */
    static final feign.Request.Options BATCH_CALL_OPTIONS =
            new feign.Request.Options(30, TimeUnit.SECONDS, 120, TimeUnit.SECONDS, true);

    /**
     * 单个动作的执行器：把已注册且已启用的动作交给它自己的执行入口，返回契约信封
     * {@code {code,message,data}}，成功与否一律看 {@code code}，不看 HTTP 状态码。
     *
     * <p>抛异常表示结果未知（超时、IO、响应无信封），网关按「响应丢失」转 RECOVERING；
     * 抛 {@link PortalOpsClient.ContractRejectionException} 表示远端明确拒绝，按 {@code body.code} 判断。
     */
    @FunctionalInterface
    interface ActionExecutor {
        Map<String, Object> invoke(long planId, long executionId, String serviceKey, Map<String, Object> plan)
                throws Exception;
    }

    private final Map<String, ActionExecutor> executors;
    private final int staleMinutes;
    private final int recoveryLeaseSeconds;
    /** 恢复扫描实际生效的间隔（秒，已套 30 秒下限）；启动日志与调度器读同一个字段，便于按日志推算轮询节奏。 */
    private final long recoveryScanIntervalSeconds;
    private final long precheckTtlMillis;
    private final String precheckSecret;
    private final String workerId;
    /** P6-2：执行期前置复验（只读）；支持集内动作在受理前重读业务行。 */
    private final OpsPreconditionEvaluator preconditionEvaluator;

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
        this.preconditionEvaluator = new OpsPreconditionEvaluator(dataSource);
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
        // 启动时先扫一次，之后按固定间隔扫描；两者共用同一个单线程调度器。
        this.recoveryTimer.scheduleWithFixedDelay(this::scanSafely, 0L,
                recoveryScanIntervalSeconds, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        recoveryTimer.shutdownNow();
    }

    /**
     * 建「动作 → 执行器」分派表，这里是唯一的登记处，不要在 {@code execute} 里再写分支。
     *
     * <p>请求体只放入口身份线索（{@code plan_id}、{@code execution_id}、{@code plan_version}、
     * {@code expect_fence}、{@code order_id} 等），真正的执行依据由远端从冻结字段中读取。
     * {@code plan_version} 与 {@code expect_fence} 必须带上：远端 {@code ops_lock_execution_auth}
     * 会核对这两项，参数缺省（NULL）时对应条件会被跳过，使授权校验静默通过。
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
        // 只送 order_id 与 expect_status：portal 侧请求体只声明这两个键，这个接口也没有 execution 授权绑定。
        map.put(ACTION_CLOSE_PAID_ORDER, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            // JSON_UNQUOTE(JSON_EXTRACT(...)) 取出的是字符串，必须用 parseLong；number() 会把它强转成 Number，
            // 抛 ClassCastException，从而把明确拒绝误记成结果未知。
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
        // 执行入口在本模块（SeckillStockAdminServiceImpl#reconcile），不发 HTTP：
        // 把本地结果包成与远端一致的信封 {code,outcome_code,message}，成功与否只看 code。
        // 业务拒绝（ApiException）按明确失败返回 409，不进入「响应丢失转 RECOVERING」的分支。
        map.put(ACTION_RECONCILE_SECKILL_STOCK, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> envelope = new LinkedHashMap<>();
            try {
                // 键名对齐：计划 params 里的 relation_id 就是执行入口的 seckillGoodsId。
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
        // 异步动作：replayPending 只入队，不写库侧终态，因此这里只报「已受理」；终态由 es-index-sync
        // 线程稍后写入，网关按 ASYNC_ACTIONS 走「非终态 + 租约轮询」直到写终态。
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
        // 执行入口在 portal 的 InternalOpsOrderMaintenanceController，走 Feign；只下发冻结的 batch_limit
        // （有界扫描）与入口身份线索，成功与否读 body.code（该接口返回 {code,message,data} 形状）。
        map.put(ACTION_RUN_TIMEOUT_CANCEL_SWEEP, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("plan_id", planId);
            request.put("execution_id", executionId);
            request.put("batch_limit", parseLong(plan.get("batch_limit_raw")));
            // 批量扫描用独立超时，不用客户端默认的 5 秒。
            return portalOpsClient.timeoutCancelSweep(serviceKey, request, BATCH_CALL_OPTIONS);
        });
        // 执行入口在 portal 的 /internal/ops/reconcile 控制器，请求体只有 sku_id：
        // 目标值由 portal 按在途数量重算，网关不代填。
        // 409 EVIDENCE_ROW_PROTECTED 表示明确拒绝，按 body.code 判断。
        map.put(ACTION_RECONCILE_STOCK_LOCK_LEDGER, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("sku_id", parseLong(plan.get("sku_id_raw")));
            return portalOpsClient.stockLockLedger(serviceKey, request);
        });
        // 执行入口在 portal 的 /internal/ops/reconcile/order-stock-delta，请求体只有 order_id：
        // 目标值由 portal 在事务内按在途数量现算，网关不代填。
        // 409 CONCURRENT_STATE_CHANGE / EVIDENCE_ROW_* 表示明确拒绝，按 body.code 判断。
        map.put(ACTION_RECONCILE_ORDER_STOCK_DELTA, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            return portalOpsClient.orderStockDelta(serviceKey, request);
        });
        // 执行入口在 portal 的 /internal/ops/receive-status，请求体只有 order_id。
        // 409 ORDER_NOT_RECEIVABLE / CONCURRENT_STATE_CHANGE 表示明确拒绝，按 body.code 判断。
        map.put(ACTION_RECEIVE_STATUS, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("order_id", parseLong(plan.get("order_id_raw")));
            return portalOpsClient.receiveStatus(serviceKey, request);
        });
        // 请求体只有 coupon_id：目标值由 portal 在事务内按 receive_count − history_rows 现算。
        // 网关代填数量等于让调用方决定写多少，账本类动作必须避免这一点。
        // 404 COUPON_NOT_FOUND / 409 CONCURRENT_STATE_CHANGE / QUOTA_RECLAIM_EXCEEDS_REMAINING
        // 都是明确拒绝，按 body.code 判断，不进入「响应丢失转 RECOVERING」。
        map.put(ACTION_RECONCILE_COUPON_QUOTA, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("coupon_id", parseLong(plan.get("coupon_id_raw")));
            return portalOpsClient.couponQuota(serviceKey, request);
        });
        // 执行入口在本模块（OmsOrderServiceImpl#restoreVisibility），不发 HTTP。
        // 只回滚 delete_status，且只对进行中（status 为 1 或 2）的订单生效：
        // 已完成或已关闭的订单被软删是正常业务态，恢复它反而会破坏数据。
        // 更新 0 行返回 NOTHING_TO_RESTORE（重复执行落这里），仍走 200 的结束路径，
        // 真假由验证器重读 delete_status 判断，不在这里自证。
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
        // 执行入口在本模块（OmsOrderReturnApplyServiceImpl#updateStatus，事务内按目标状态做 CAS）。
        // 动作固定为「确认退货」（status 0→1）；完成退货（2）与拒绝（3）由人工操作，不归这里。
        // 执行前在本类内再查一次申请单与订单金额，确认申请单仍为待处理（0）、0 < return_amount ≤ pay_amount，
        // 任一不满足即返回 409 转人工，不写库再靠验证器补救。
        // 验证器收尾时还会独立复核一次，两层校验互不依赖。
        // handle_man 写 "ops:<executionId>"，验证器据此确认这条记录是由本次执行写入的。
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
        // 执行入口在 portal 的 /internal/ops/reconcile/refund-status，请求体只有 apply_id：
        // 权威结果由 portal 按幂等号向支付通道查询，网关不代填。404/409 是明确拒绝；
        // 通道答复 UNKNOWN 时，验证器把 refund_status=0 读作不可确认。
        map.put(ACTION_RECONCILE_REFUND_STATUS, (planId, executionId, serviceKey, plan) -> {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("apply_id", parseLong(plan.get("apply_id_raw")));
            return portalOpsClient.refundStatus(serviceKey, request);
        });
        // 执行链经本模块的退款服务转调 portal，幂等号、状态门、物流单号门、金额门都在 portal 侧校验，
        // 网关不重复实现。只接明确拒绝（ApiException）；超时、IO、解码失败一律上抛，按响应丢失处理。
        map.put(ACTION_EXECUTE_APPROVED_REFUND, (planId, executionId, serviceKey, plan) ->
                executeApprovedRefund(returnApplyService, executionId, plan));
        return map;
    }

    /**
     * execute_approved_refund 的执行体：只把 {@link ApiException} 当作 portal 的明确拒绝，就地返回 409 信封。
     * Feign 超时、连接失败、解码失败都可能是「副作用已提交但响应丢失」，必须向上抛出，
     * 由调用方转 RECOVERING 复查，不能把结果未知写成业务拒绝。
     *
     * <p>包内可见且为静态，便于单元测试直接验证「明确拒绝」与「响应丢失」两种分类，
     * 不必构造 L3 或未启用动作来绕过执行前检查。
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
            // portal 已明确回业务门拒绝（状态门 / 物流单号门 / 金额门）。
            envelope.put("code", CODE_CONFLICT);
            envelope.put("outcome_code", "CANDIDATE_REJECTED");
            envelope.put("message", "portal 业务门明确拒绝：" + e.getMessage());
        }
        // 其余异常不在这里接：Feign 超时、IO、解码失败交给 execute 转 RECOVERING（响应丢失不等于业务失败）。
        return envelope;
    }

    /** 启动时先做注册表一致性断言，再记录恢复扫描的调度参数。扫描本身由构造时创建的调度器执行，单次失败不会中断后续轮次。 */
    @Override
    public void run(ApplicationArguments args) {
        // 构建期一致性闸：enabled 且非 readonly 的动作缺执行器/验证器 ⇒ 拒绝启动（fail-loud），
        // ⛔ 漏配留到运行期才暴露（执行入口找不到执行器、验证静默 INCONCLUSIVE）。
        List<String> problems = OpsActionConsistency.check(
                actionRegistry, executors.keySet(), verifier.verifiableActions());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("MallOps 动作注册表与执行器/验证器不一致（拒绝启动）：" + problems);
        }
        // 打印调度器实际使用的间隔字段，避免日志里的数字与真实轮询节奏不一致。
        LOGGER.info("MallOps 恢复扫描调度已启动（worker={}，间隔={}s）", workerId,
                recoveryScanIntervalSeconds);
    }

    /** 网关已登记执行器的动作名集合（一致性检查与测试读它；分派表唯一登记处在 {@link #buildExecutors}）。 */
    Set<String> executorActions() {
        return Set.copyOf(executors.keySet());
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

    /** 执行结果信封：{@code code} 同时作为接口返回给前端的 code。 */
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
     * 受理一次执行：同步走完「短事务受理 → 事务外调用执行入口 → 独立验证 → 终态回写」。
     * 返回 202 只表示已受理，不代表修复成功，最终状态看执行记录。
     *
     * @param idempotencyKey 请求头 Idempotency-Key，只用于留痕，不参与业务幂等。
     *                       业务幂等键由服务端生成为 {plan_id}:{action}:1，客户端不能改；
     *                       这个键写进执行审计的 {@code client_idempotency_key}，用于排障时与调用方的重试对齐。
     */
    public Outcome execute(long planId, int expectedVersion, String precheckId, String actor,
                           String idempotencyKey, String requestId) {
        try (Connection c = dataSource.getConnection()) {
            // 三段拆分（2026-11-01 批⑥）：授权受理 → 事务外派发 → 验证收尾。区段逐行搬移未改逻辑，
            // 段内提前退出以 GuardStop（无栈私有异常）穿出，本方法捕获后原样返回——行为等价。
            try {
                ExecContext ctx = authorizeAndAccept(c, planId, expectedVersion, precheckId, actor,
                        idempotencyKey, requestId);
                // P6-2：目标态已一致 ⇒ 不调执行器、不写业务表；仍走既有“验证 + 终态回写”收口，
                // 让本次受理留下执行审计，并由独立验证器确认目标态成立。
                Map<String, Object> response = ctx.precondition().isNoop()
                        ? noopResponse(ctx)
                        : dispatchExternal(c, planId, ctx);
                return finalizeWithVerification(c, planId, ctx, response);
            } catch (GuardStop stop) {
                return stop.outcome;
            }
        } catch (SQLException e) {
            LOGGER.error("execute 失败（plan_id={}）：{}", planId, e.getMessage());
            return Outcome.failure(CODE_SERVER_ERROR, "OPS_GATEWAY_ERROR", "网关内部异常（详见服务端日志）");
        }
    }

    /**
     * 目标态已一致时的合成回包：形状与 portal 信封一致（{@code code/message/data}），
     * 但不调用任何执行器。结果词沿用 portal 的既有词（IDEMPOTENT_SKIP / ALREADY_CONSISTENT），
     * 由结算层统一记「他方完成」。
     */
    private Map<String, Object> noopResponse(ExecContext ctx) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("outcome_code", ctx.precondition().noopResult());
        data.put("result", ctx.precondition().noopResult());
        data.put("order_id", ctx.orderId());
        data.put("updated_rows", 0);
        data.put("noop", true);
        data.put("reason", ctx.precondition().reason());
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("code", 200L);
        envelope.put("message", "目标态已一致：未调用执行器、未写业务表");
        envelope.put("data", data);
        return envelope;
    }

    /** execute 三段的段间上下文（2026-11-01 批⑥）：授权段产出、派发/收尾段消费；字段不可变。
     *  {@code orderId} 可空（批量动作无单目标）；{@code targetId} 已做 NO_SINGLE_TARGET_ID 归一。 */
    private record ExecContext(Map<String, Object> plan, String action, Long orderId, long targetId,
                               long incidentId, String serviceKey, long executionId,
                               String actor, String requestId,
                               OpsPreconditionEvaluator.Evaluation precondition) {
    }

    /** 授权/派发段提前退出的载体：无栈（不抓快照）、私有，execute 统一捕获后原样返回 Outcome。
     *  引入它使两个区段的既有 return 逐字保真（仅 return→throw 一词之改），便于 diff 审计。 */
    private static final class GuardStop extends RuntimeException {
        final Outcome outcome;

        GuardStop(Outcome outcome) {
            super(null, null, false, false);
            this.outcome = outcome;
        }
    }

    /** 第一段 授权与受理：读计划、全部执行前守卫（If-Match 版本/幂等预检/目标主键/注册与启用/
     *  执行器在位/状态与 L1 捷径/时效与 incident 状态/摘要重算比对/L3 永禁/职责分离/预检令牌），
     *  短事务（转执行态 + 执行记录 + 租约 + 受理审计）提交后返回上下文。
     *  任何拒绝/命中以 {@link GuardStop} 穿出；调用方不持锁跨外部调用（P0-B 短事务口径）。 */
    private ExecContext authorizeAndAccept(Connection c, long planId, int expectedVersion, String precheckId,
                                           String actor, String idempotencyKey, String requestId)
            throws SQLException {
            Map<String, Object> plan = readPlan(c, planId);
            if (plan == null) {
                throw new GuardStop(Outcome.failure(CODE_NOT_FOUND, "OPS_PLAN_NOT_FOUND", "计划不存在：plan_id=" + planId));
            }
            final String action = str(plan.get("action"));
            final int version = number(plan.get("version")).intValue();
            final int status = number(plan.get("status")).intValue();
            final int riskLevel = number(plan.get("risk_level")).intValue();
            // 免审批档（L1）：approval_required=false 的动作允许从预检完成（2）直接进入执行中（5）；
            // 其余动作（含未注册）仍要求已批准（4）。
            final boolean needApproval = actionRegistry.approvalRequired(action);
            final int requiredFrom = needApproval ? PLAN_APPROVED : PLAN_PRECHECKED;
            // 数据库里这条捷径只对 risk_level=1 放行，这里先做同样的判断，以便拒绝时给出明确原因。
            final boolean l1Consistent = needApproval || riskLevel == 1;
            final String approvedBy = str(plan.get("approved_by"));
            final String approvedDigest = str(plan.get("approved_command_digest"));
            // 目标主键：订单类动作取 params.order_id，秒杀类动作取 params.relation_id，锁定账动作取 params.sku_id。
            // 三者都写进 ops_repair_execution.order_id 列（列名沿用，语义是目标对象主键）。
            Long orderId = parseLong(plan.get("order_id_raw"));
            if (orderId == null) {
                orderId = parseLong(plan.get("relation_id_raw"));
            }
            if (orderId == null) {
                orderId = parseLong(plan.get("sku_id_raw"));
            }
            // 券配额动作的目标是券模板，不是订单也不是 sku；漏掉这一支会得到空目标。
            if (orderId == null) {
                orderId = parseLong(plan.get("coupon_id_raw"));
            }
            // 处理退货申请的目标是申请单；漏掉这一支会取到空目标，验证器读不到行而判为不可确认。
            if (orderId == null) {
                orderId = parseLong(plan.get("apply_id_raw"));
            }
            final long incidentId = number(plan.get("incident_id")).longValue();
            final String serviceKey = planId + ":" + action + ":1";

            // ①-0 If-Match 必须绑定当前计划版本：放在幂等命中之前，否则已执行过的计划
            // 会吞掉错误版本直接回 202（2026-10-26 A-9 真机现证）。
            if (expectedVersion != version) {
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_VERSION_MISMATCH",
                        "If-Match 期望 version=" + expectedVersion + " 实际 " + version));
            }

            // ① 幂等预检：同一幂等键返回已有执行记录，不重复执行；同一计划出现不同幂等键则返回 409。
            Map<String, Object> existing = readExecutionByPlan(c, planId);
            if (existing != null) {
                if (serviceKey.equals(str(existing.get("idempotency_key")))) {
                    throw new GuardStop(Outcome.accepted(number(existing.get("id")).longValue(),
                            number(existing.get("status")).intValue(),
                            "幂等命中：返回已有执行，⛔ 不重复执行"));
                }
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_EXECUTION_CONFLICT",
                        "该计划已存在另一条执行（idempotency_key 不一致，UNIQUE(plan_id) 兜底）"));
            }

            // 目标主键全缺时拒绝执行。该检查只适用于注册表声明了单目标的动作：
            // 批量动作（run_timeout_cancel_sweep 只有 batch_limit，replay_es_sync_failure 只有 limit）本来就没有目标键，
            // 无条件拒绝会让它们无法执行。判断依据是 params_schema.fields 是否包含五种目标键之一；
            // 注册表没有声明时本检查不适用，后面「动作未注册」的检查会兜底。
            if (orderId == null && declaresSingleTarget(actionRegistry.schema(action))) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_TARGET_ID_MISSING");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_TARGET_ID_MISSING",
                        "计划 params 里没有可用的目标主键（order_id/relation_id/sku_id/coupon_id/apply_id 全缺）"));
            }
            // 执行记录的 order_id 是 NOT NULL，无单目标的批量动作写 0。
            // 这不是缺目标的兜底：声明了目标的动作缺键时上一步已经拒绝，走不到这里。
            final long targetId = orderId == null ? NO_SINGLE_TARGET_ID : orderId;

            // ②-0 动作必须已注册且已启用：注册不等于允许执行。
            // 不拿「预检已经拦过」当前提，因为预检令牌可能由其他路径签发。
            // 未注册或 enabled=false 时直接失败，此前不产生任何副作用，也不调用 portal。
            Map<String, Object> registeredAction = findRegisteredAction(action);
            if (registeredAction == null || !Boolean.TRUE.equals(registeredAction.get("enabled"))) {
                LOGGER.warn("动作不可执行（{}）⇒ 拒绝执行计划 {}（action={}，执行侧独立复核注册表）",
                        registeredAction == null ? "未注册" : "enabled=false", planId, action);
                auditSecurity(c, incidentId, actor, requestId, "OPS_ACTION_NOT_EXECUTABLE");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_ACTION_NOT_EXECUTABLE",
                        registeredAction == null
                                ? "动作未注册（不在 document/ops/actions.yaml）：" + action
                                : "动作未启用（enabled=false，status=" + str(registeredAction.get("status")) + "）：" + action));
            }

            // ②-1 动作必须有网关执行器：注册表启用不等于网关会执行。
            // 没有执行器时直接失败，不写执行记录，也不调用任何业务接口。
            if (!executors.containsKey(action)) {
                LOGGER.warn("动作无网关执行器（{}）⇒ 拒绝执行计划 {}（⛔ 不落到任何业务端点）", action, planId);
                auditSecurity(c, incidentId, actor, requestId, "OPS_ACTION_NO_EXECUTOR");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_ACTION_NO_EXECUTOR",
                        "动作已注册且已启用，但网关尚无执行器（路由表未登记）：" + action));
            }

            // ② 状态与版本：免审批档接受预检完成（2），需审批档只接受已批准（4）。
            if (!l1Consistent) {
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                        "免审批档只对 risk_level=1 开放（实际 risk_level=" + riskLevel + "）：" + action));
            }
            if (status != requiredFrom) {
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                        "计划状态不接受执行（需 status=" + requiredFrom + "，实际 status=" + status + "）"));
            }
            // ③ 计划创建过久，或关联事件已不在处理中 / 等待修复状态时，计划转失效（STALE），并在同一事务里写审计。
            final int ageSeconds = number(plan.get("age_seconds")).intValue();
            final Integer incidentStatus = readIncidentStatus(c, incidentId);
            final boolean incidentOk = incidentStatus != null
                    && (incidentStatus == INCIDENT_IN_PROGRESS || incidentStatus == INCIDENT_WAITING_REPAIR);
            if ((staleMinutes > 0 && ageSeconds > staleMinutes * 60L) || !incidentOk) {
                Transition t = callTransition(c, planId, requiredFrom, PLAN_STALE, actor,
                        "执行前守卫：创建超窗或 incident 状态已变更");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE",
                        "计划已失效（转 STALE，⛔ 不落地执行）：" + describe(t)));
            }

            // ④ 摘要重算比对：需审批的动作与批准时的摘要逐字节比较；免审批动作没有批准摘要，
            // 但仍必须能重算——算出的值会冻结进执行记录的 params_digest，作为本次执行的命令绑定。
            if (needApproval && (approvedDigest == null || approvedDigest.isEmpty())) {
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED", "计划无已批准命令摘要"));
            }
            final String currentDigest;
            try {
                currentDigest = computeDigest(c, planId, schemaVersionOf(action));
            } catch (SQLException e) {
                // 数据库函数抛错（形状或类型不符合规则）同样按不可信处理：转 STALE 并写审计。
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：摘要重算被拒（规则形状不符）");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_RECOMPUTE_FAILED");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE", "命令摘要重算失败（转 STALE + 审计）"));
            }
            if (currentDigest == null || currentDigest.isEmpty()) {
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：摘要重算为空（未注册动作/无契约）");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_RECOMPUTE_FAILED");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE", "命令摘要不可重算（转 STALE + 审计）"));
            }
            if (needApproval && !approvedDigest.equals(currentDigest)) {
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor, "执行前守卫：命令摘要与批准时不符");
                auditSecurity(c, incidentId, actor, requestId, "OPS_DIGEST_MISMATCH");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_STALE",
                        "命令摘要与批准时不符（转 STALE + 审计）；关键内容变化必须 version+1 重走审批"));
            }

            // ⑤ L3 风险动作永不自主执行，直接返回 423。
            if (riskLevel == 3) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_RISK_FORBIDDEN_L3");
                throw new GuardStop(Outcome.failure(CODE_RISK_FORBIDDEN, "OPS_RISK_FORBIDDEN", "L3 动作不经网关执行（人工/线下）"));
            }

            // ⑥ 职责分离：执行人不能是审批人。
            if (actor != null && actor.equals(approvedBy)) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_EXECUTOR_IS_APPROVER");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_EXECUTOR_IS_APPROVER", "执行人不得与审批人相同"));
            }

            // ⑦ 预检令牌必须有效：签名绑定 plan_id、计划版本与签发时间，默认有效期 5 分钟。
            if (!verifyPrecheck(precheckId, planId, version)) {
                auditSecurity(c, incidentId, actor, requestId, "OPS_PRECHECK_INVALID");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PRECHECK_INVALID", "precheck 令牌无效/过期/版本不符"));
            }

            // ⑦-2 执行期前置复验（P6-2）：预检令牌只证明「计划形状可执行」，不证明「业务前提仍然成立」。
            // 受理前重读权威业务行：旧前置已失效 ⇒ 转 STALE + 409、零执行；目标态已一致 ⇒ 标记 NOOP，
            // 受理后跳过执行器派发（零业务写），仍由独立验证器确认目标态。
            final OpsPreconditionEvaluator.Evaluation precondition = preconditionEvaluator.evaluate(action, plan);
            if (precondition.isStale()) {
                callTransition(c, planId, requiredFrom, PLAN_STALE, actor,
                        "执行前置复验失败：" + precondition.reason());
                auditSecurity(c, incidentId, actor, requestId, "OPS_PRECONDITION_STALE");
                throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PRECONDITION_STALE",
                        "执行前置复验失败（计划转 STALE，⛔ 未执行）：" + precondition.reason()));
            }

            // ⑧ 短事务：计划转执行态、写入执行记录、写受理审计；提交后才发起外部调用。
            final long executionId;
            try {
                c.setAutoCommit(false);
                Transition t = callTransition(c, planId, requiredFrom, PLAN_EXECUTING, actor, "网关受理执行");
                if (t == null || !"TRANSITIONED".equals(t.resultCode)) {
                    c.rollback();
                    c.setAutoCommit(true);
                    throw new GuardStop(Outcome.failure(CODE_CONFLICT, "OPS_PLAN_NOT_APPROVED",
                            "计划转执行态失败（条件更新未命中）：" + describe(t)));
                }
                executionId = insertExecution(c, plan, version, targetId, action, currentDigest, precheckId, serviceKey);
                // 恢复租约字段不在插入语句的列清单里，插入后在同一事务内补写。
                updateRecoveryLease(c, executionId, null, recoveryLeaseSeconds);
                insertAudit(c, incidentId, SVC_GATEWAY, "EXECUTE", "4", "5",
                        jsonObj("plan_id", planId, "plan_version", version, "order_id", targetId,
                                "operator", actor, "idempotency_key", serviceKey, "fence", 0,
                                // 请求头里的幂等键不参与业务幂等，但必须留痕，方便把本次执行与调用方的重试对应起来；为空时写空串。
                                "client_idempotency_key", idempotencyKey == null ? "" : idempotencyKey),
                        "exec:" + executionId + ":attempt:0", requestId);
                c.commit();
                c.setAutoCommit(true);
            } catch (SQLException e) {
                safeRollback(c);
                if (isDuplicateKey(e)) {
                    // 唯一索引兜底：同一计划并发受理时，回滚本次事务并返回已存在的执行记录，不当成业务失败。
                    Map<String, Object> dup = readExecutionByPlan(c, planId);
                    if (dup != null) {
                        throw new GuardStop(Outcome.accepted(number(dup.get("id")).longValue(),
                                number(dup.get("status")).intValue(), "并发同计划：返回已存在执行"));
                    }
                }
                LOGGER.error("受理事务失败（plan_id={}）：{}", planId, e.getMessage(), e);
                throw new GuardStop(Outcome.failure(CODE_SERVER_ERROR, "OPS_TX_FAILED", "受理事务失败（详见服务端日志）"));
            }

            return new ExecContext(plan, action, orderId, targetId, incidentId, serviceKey,
                    executionId, actor, requestId, precondition);
    }

    /** 第二段 事务外派发：按分派表调用本动作的执行入口（不重试，默认 5 秒超时）；
     *  成功与否只看 body.code。远端明确拒绝按业务失败信封收口；超时/IO/无信封 = 响应丢失，
     *  执行转 RECOVERING（GuardStop 穿出，受理照常返回 202）。 */
    private Map<String, Object> dispatchExternal(Connection c, long planId, ExecContext ctx)
            throws SQLException {
        final Map<String, Object> plan = ctx.plan();
        final String action = ctx.action();
        final long executionId = ctx.executionId();
        final String serviceKey = ctx.serviceKey();
        final long incidentId = ctx.incidentId();
        final long targetId = ctx.targetId();
        final String actor = ctx.actor();
        final String requestId = ctx.requestId();
            // ⑨ 事务外调用本动作自己的执行入口（按分派表；不重试，默认 5 秒超时）；成功与否只看 body.code，不看 HTTP 状态码。
            Map<String, Object> response;
            try {
                response = executors.get(action).invoke(planId, executionId, serviceKey, plan);
            } catch (PortalOpsClient.ContractRejectionException e) {
                // ⑩a 远端以 4xx 契约信封明确拒绝（ErrorDecoder 已解出 body），不属于响应丢失：
                // 按 body.code 走明确失败路径，终态仍由验证器读库得出，不拿 HTTP 状态码下结论。
                LOGGER.info("portal 明确拒绝执行 {}（HTTP {}，body.code={}）⇒ 按业务失败收口（⛔ 不转 RECOVERING）",
                        executionId, e.status(), bodyCode(e.contractBody()));
                response = e.contractBody();
            } catch (Exception e) {
                // ⑩b 超时、IO、连接失败或响应无信封：结果未知，不判失败，执行记录转 RECOVERING 等待复查（条件更新带 fence）。
                LOGGER.warn("portal 修复调用异常 ⇒ 执行 {} 转 RECOVERING（⛔ 不判失败）", executionId);
                enterRecovering(c, incidentId, executionId, planId, targetId, serviceKey, 0, actor, requestId,
                        e.getClass().getSimpleName());
                throw new GuardStop(Outcome.accepted(executionId, EXEC_RECOVERING, "已受理；远端响应丢失 ⇒ 转复查收口"));
            }

        return response;
    }

    /** 第三段 验证与终态收尾：执行记录转验证中（fence 条件）→ 计划转验证中 → 验证器按动作重读
     *  不变量 → 结算（异步未排空转 RECOVERING 续租）→ 终态回写（fence 条件 + 同事务审计/事件/计划/incident）。
     *  被恢复流程接管（fence 已变）时不覆盖对方状态。 */
    private Outcome finalizeWithVerification(Connection c, long planId, ExecContext ctx,
                                             Map<String, Object> response) throws SQLException {
        final String action = ctx.action();
        final Long orderId = ctx.orderId();
        final long executionId = ctx.executionId();
        final String serviceKey = ctx.serviceKey();
        final long incidentId = ctx.incidentId();
        final String actor = ctx.actor();
        final String requestId = ctx.requestId();
            final long bodyCode = bodyCode(response);
            // portal 各接口把 outcome_code 放在 data 里，网关自造的信封放在顶层：
            // 两种形状都要读，否则拿不到业务结果码，「他方完成」分支永远不会触发。
            final String portalOutcome = portalOutcomeOf(response);
            final String portalMsg = bodyString(response, "message");
            final boolean success = bodyCode == 200L;

            // ⑪ 执行记录从执行中（1）转验证中（2）；条件更新带状态和 fence，若已被恢复流程接管则不覆盖。
            if (!moveExecution(c, executionId, EXEC_EXECUTING, EXEC_VERIFYING, 0, null)) {
                return Outcome.accepted(executionId, currentExecutionStatus(c, executionId),
                        "执行已被恢复流程接管，本次不覆盖其状态");
            }
            // 计划从执行中（5）转验证中（6），存储过程内部同时写审计。
            callTransition(c, planId, PLAN_EXECUTING, PLAN_VERIFYING, SVC_GATEWAY, "进入独立验证");

            // ⑫ 验证器按动作重读各自的不变量（订单、券等各有自己的判定集）；网关不用 HTTP 200 判断成功。
            // NOOP 时跳过执行器派发，验证只验目标态不变量（不要求本次执行回执）。
            final boolean noopPrecondition = ctx.precondition() != null && ctx.precondition().isNoop();
            OpsRepairVerifier.Result vr = verifier.verifyForAction(action, orderId == null ? -1L : orderId,
                    executionId, serviceKey, noopPrecondition);
            Settlement settlement = settle(vr, portalOutcome, ASYNC_ACTIONS.contains(action));

            final String verifyJson = verifyResultJson(vr);
            String afterJson = afterStateJson(vr);
            if (ctx.precondition() != null && ctx.precondition().isNoop()) {
                afterJson = withNoop(afterJson, ctx.precondition().reason());
            }
            final String errorCode = success ? null : truncate(String.valueOf(bodyCode), 32);
            final String errorMsg = success ? null : truncate(portalMsg == null ? "portal 返回非成功码" : portalMsg, 500);

            // ⑬ 终态回写：执行记录、计划、事件与审计在同一个事务里提交。
            try {
                c.setAutoCommit(false);
                if (settlement.awaitingAsync) {
                    // 异步动作尚未排空：不落终态。执行记录回到非终态的 RECOVERING（3）并续租，计划停在验证中（6），
                    // 事件不动；由恢复扫描轮询到排空（VERIFIED）或超过重领上限（ESCALATED）。
                    // 不写 outcome_code、verify_result 等终态字段，读出来应仍是「未定」。
                    // 若已被恢复流程接管（fence 已变），更新命中 0 行，此时不续租、不写审计、不宣称已收尾。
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
                    // 终态写必须带 fence 条件并检查返回值：若恢复扫描已先领取（fence 加一），本次更新命中 0 行，
                    // 立刻回滚，不改事件、不写审计，避免把对方判定的 ESCALATED 覆写成 RESOLVED。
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
                                    "noop", ctx.precondition() != null && ctx.precondition().isNoop(),
                                    "precondition_reason", ctx.precondition() == null ? null : ctx.precondition().reason(),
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
    }


    /**
     * 恢复扫描：领取租约已失效的非终态执行记录（status 为 1、2、3）。
     * 领取通过条件更新完成并令 fence 加一，多个实例同时扫描时只有一个能领到，领不到的跳过。
     *
     * @return 本轮真正领取并处理完的条数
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
            // 逐条隔离：单条记录失败（并发改动、数据库瞬断、验证器抛异常）不能中断整轮，
            // 否则后面的候选本轮都不会被处理，日志却只显示本轮领取 0 条。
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
     * 对指定执行记录手动做一次复查并写结论，只有成功领取（租约失效且 fence 匹配）才会下结论。
     *
     * <p>本方法是手工/测试入口，生产调度只走 {@link #recoverExpired}，因为后者会先筛选候选。
     * 不要把这个方法接进定时器：它不做候选筛选，会绕过「租约失效才能领取」的前置条件。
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
    // 预检一次性签名令牌：HMAC 绑定 plan_id、计划版本与签发时间，默认 5 分钟有效
    // ------------------------------------------------------------------

    /** 签发预检令牌，格式为 {@code PC-{planId}-{version}-{checkedAt}-{hmac16}}。 */
    public String signPrecheck(long planId, int version, long checkedAtMillis) {
        String payload = planId + ":" + version + ":" + checkedAtMillis;
        String mac = hmacHex(payload);
        return "PC-" + planId + "-" + version + "-" + checkedAtMillis + "-" + mac.substring(0, 16);
    }

    /** 校验预检令牌：签名、计划 ID、版本与有效期，允许 60 秒时钟偏移。 */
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

    /** 动作的 params_schema 版本号，参与命令摘要计算；未注册或没有契约时返回 0，使摘要永远不匹配（失败关闭）。 */
    public int schemaVersionOf(String action) {
        Map<String, Object> schema = (action == null) ? null : actionRegistry.schema(action);
        Object sv = (schema == null) ? null : schema.get("schema_version");
        return (sv instanceof Integer) ? (Integer) sv : 0;
    }

    /** 按 SQL 函数重算当前命令摘要；schema_version 来自动作注册表，因此改动 schema 会让旧审批的摘要不再匹配。 */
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
    // 恢复领取与结论回写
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
            // 领取：条件更新并令 fence 加一、写入新的 owner 和租约；事务提交成功才算真正收回授权。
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
                return false;    // 多个 worker 同时领取时只有一个能成功；领不到就不再处理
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

            // 领取成功后（授权已收回）才按动作跑完整判定集并给出结论；动作取自执行记录冻结的 action 列，不靠推测。
            String action = str(row.get("action"));
            OpsRepairVerifier.Result vr = verifier.verifyForAction(action,
                    orderId == null ? -1L : orderId, executionId, serviceKey);
            // 异步动作在重领上限内再等一轮，不落终态；超过上限按「超时仍不可确认」转 ESCALATED。
            boolean asyncPending = ASYNC_ACTIONS.contains(action) && newFence <= MAX_ASYNC_RECOVERY_ATTEMPTS;
            Settlement settlement = settle(vr, null, asyncPending);
            c.setAutoCommit(false);
            if (settlement.awaitingAsync) {
                // 本轮仍未排空：状态保持 RECOVERING，租约在领取时已刷新，只补一条审计。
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
                return false;   // 旧请求迟到或已失权：不覆盖终态，也不对外宣布成功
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

    /** 远端结果未知时把执行记录从执行中（1）转 RECOVERING（3）并写审计；此时不判失败。 */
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
        /** 异步动作尚未排空：这是非终态，不写终态字段，计划停在验证中（6），事件不动，交给恢复扫描轮询。 */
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
     * 由验证结果与远端结果码得出最终结论，共四种：本次执行已生效、他方已完成、未生效、不可确认。
     * 「他方完成」单列（仪表盘 verified 分子按 status=4 计入，它是 verified 的子集，⛔ 不相加）。
     *
     * <p>异步动作还有第五种去向：读不到权威终态时不直接落 ESCALATED，而是返回非终态的 awaitingAsync，
     * 由恢复扫描带租约轮询，直到排空（VERIFIED）或超过重领上限（ESCALATED）。原因是异步动作的执行入口返回时
     * 库侧终态必然还没写入，用同步标准判断会把「还没跑完」写成「不可确认」。
     */
    private Settlement settle(OpsRepairVerifier.Result vr, String portalOutcome, boolean asyncPending) {
        if (vr.isVerified()) {
            // 幂等空操作视为「他方已完成」：结果码单独记录（仪表盘 verified 按 status=4 计入，
            // already_paid_other 是它的子集）。业务目标已经达成，状态仍记 VERIFIED、计划记 RESOLVED。
            if (isAlreadyDone(portalOutcome)) {
                return new Settlement(EXEC_VERIFIED, PLAN_RESOLVED, "ALREADY_PAID_OTHER", INCIDENT_RESOLVED);
            }
            return new Settlement(EXEC_VERIFIED, PLAN_RESOLVED, "RECONCILED", INCIDENT_RESOLVED);
        }
        if (OpsRepairVerifier.FAILED.equals(vr.conclusion)) {
            if (isAlreadyDone(portalOutcome)) {
                return new Settlement(EXEC_ESCALATED, PLAN_ESCALATED, "ALREADY_PAID_OTHER", INCIDENT_ESCALATED);
            }
            return new Settlement(EXEC_FAILED, PLAN_FAILED, "NOT_EFFECTIVE", null);
        }
        if (asyncPending) {
            return new Settlement(EXEC_RECOVERING, PLAN_VERIFYING, "AWAITING_ASYNC", null, true);
        }
        return new Settlement(EXEC_ESCALATED, PLAN_ESCALATED, "INCONCLUSIVE", INCIDENT_ESCALATED);
    }

    /** 远端的结果词里，哪些表示「目标态已由他方达成/本来就一致」（P6-2 的 NOOP 也走这一桶）。 */
    private static boolean isAlreadyDone(String portalOutcome) {
        return "ALREADY_PAID_OTHER".equals(portalOutcome)
                || "IDEMPOTENT_SKIP".equals(portalOutcome)
                || "ALREADY_CONSISTENT".equals(portalOutcome);
    }

    // ------------------------------------------------------------------
    // SQL 操作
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
                        // 券配额动作的目标键；漏掉这一行会让 coupon_id 恒为空，portal 会读成缺参而不是券不存在。
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.coupon_id')) AS coupon_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.expect_status')) AS expect_status_raw,"
                        // 处理退货申请的三个参数键；漏掉会让执行器读成缺参，而不是申请单不存在。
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
            // 动作未注册或没有参数契约时没有可比的摘要，直接返回 null，使后续比对必然失败。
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
        // 只插入这 9 列；status 不在列清单里，新建记录由表默认值落为执行中（1）。
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO ops_repair_execution (plan_id, plan_version, order_id, action, params_digest,"
                        + " params_snapshot, preconditions_snapshot, idempotency_key, precheck_result)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, number(plan.get("id")).longValue());
            ps.setInt(2, version);
            // 声明了单目标的动作写真目标主键；无单目标的批量动作写 NO_SINGLE_TARGET_ID（0）。
            // 缺目标键的情况在 execute 的前置检查里已经被拒绝，不会走到这里。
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

    /** 按状态和 fence 双条件更新；命中 0 行说明已被其他流程接管或已终态，不得覆盖。 */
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

    /** 计划收尾：仍在执行中（5）时先转验证中（6），再转终态；已是终态则不动（幂等）。 */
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

    /** 写安全拒绝审计，幂等键为 {@code sec:{request_id}:{action}}；审计写失败只记日志，不改变拒绝结论。 */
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

    /** 按动作名从注册表取条目；注册表是唯一来源，代码里不维护第二份清单。未注册返回 {@code null}。 */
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

    /**
     * no-op 的标记落在 {@code after_state}（对象、可空），⛔ 不改编 {@code verify_result} 的数组契约
     * （读接口的 {@code verify_result_parsed} 按数组归一）。
     */
    private static String withNoop(String afterJson, String reason) {
        String marker = "\"noop\":true,\"precondition_reason\":" + jsonString(reason);
        if (afterJson == null || "null".equals(afterJson)) {
            return "{" + marker + "}";
        }
        String body = afterJson.startsWith("{") ? afterJson.substring(1) : afterJson;
        return body.startsWith("}") ? "{" + marker + "}" : "{" + marker + "," + body;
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

    /** 信封 {@code data} 里的同名键（portal 各接口的业务结果码都在这一层）。 */
    private static String bodyDataString(Map<String, Object> response, String key) {
        Object data = response == null ? null : response.get("data");
        if (data instanceof Map<?, ?> map && map.get(key) != null) {
            return String.valueOf(map.get(key));
        }
        return null;
    }

    /**
     * 读取远端回包里的 {@code outcome_code}，顶层和 {@code data} 内两种位置都认：
     * 网关自己造的信封放在顶层，portal 各接口放在 {@code data} 里。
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

    /** 判断动作是否声明了单目标的依据：{@code params_schema.fields} 里出现以下任意一个键。 */
    static final Set<String> SINGLE_TARGET_PARAM_KEYS =
            Set.of("order_id", "relation_id", "sku_id", "coupon_id", "apply_id");

    /** 无单目标动作在 {@code order_id}（NOT NULL）列里写入的值：0 表示批量动作没有单个目标对象。 */
    static final long NO_SINGLE_TARGET_ID = 0L;

    /**
     * 动作在注册表里是否声明了单目标（{@code params_schema.fields} 含五种目标键之一）。
     *
     * <p>批量动作（run_timeout_cancel_sweep 只声明 batch_limit，replay_es_sync_failure 只声明 limit）返回 false，
     * 目标主键检查对它们不适用；未注册（schema 为 null）同样返回 false，由后面的未注册检查兜底，
     * 避免把「未注册」误报成「缺目标」。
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
     * 只把 MySQL 的 1062（Duplicate entry）当作「同一计划并发受理」的信号。
     *
     * <p>不能用 SQLState 以 23 开头来判断：23000 整族还包括 1452 外键、3819 check、1048 非空等错误，
     * 那样会把真实错误静默改写成「幂等命中、返回已有执行」，运维读不到失败原因。
     * 这里要求 SQLState 为 23000 且错误码为 1062。
     */
    private static boolean isDuplicateKey(SQLException e) {
        String state = e.getSQLState();
        return "23000".equals(state) && e.getErrorCode() == 1062;
    }

    /** 极简 JSON 构造：不引入第三方序列化，也不依赖默认序列化决定字段顺序。 */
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
