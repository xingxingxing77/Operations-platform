package com.dev.mall.it;

import com.dev.mall.dto.OmsUpdateStatusParam;
import com.dev.mall.service.OmsOrderReturnApplyService;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-M11 工单 **11-2** 判据（卡 M11「业务 API 补齐」）：退货处理 {@code updateStatus} 的
 * <b>状态门 + 事务 + 幂等</b>。
 *
 * <p>改前（判据先行应当红）的实现走 {@code returnApplyMapper.updateByPrimaryKeySelective(returnApply)} ——
 * 🔴 那是「只按 id 的无条件覆盖」：**任何状态**的申请单都能被再次处理（含已确认/已完成/已拒绝），
 * 重复调用还会把 {@code handle_time}/{@code receive_time} 刷新成新时刻 ⇒ 幂等与状态门双缺。
 *
 * <p>①~⑤ = MO-M11 工单 11-2 原五格：① 正向（待处理 status=0 ⇒ 可处理，字段真的落地）；
 * ② 反向（**已处理**（status=1）⇒ 返回 **0 行**且整行逐字节不变）；
 * ③ 幂等（同参数重复调用 ⇒ 第二次 **0 行**、{@code receive_time} 不被刷新）；
 * ④ 非法状态（status=5）⇒ 0 行；
 * ⑤ **正向对照**（另一张 status=0 的单确实能被处理）⇒ 证明「0 行」不是恒真。
 *
 * <p>🔴 变异锚点：把新加的条件更新的 `status = 0` 守卫摘掉 ⇒ ②③ 恰红（证明守卫承重）。
 *
 * <p>🔴 <b>MO-D104-2c 追加三格</b>：11-2 把门写成「三支一律要求来源 status=0」，那只挡住了越权改写，
 * 却把<b>合法链</b>一起挡了 —— 确认退货(0→1) 之后「完成退货」拿 0 行，而这张表的 status 只有这里能写
 * （portal 侧只写 refund_*）⇒ C 端 {@code updateExpress} 要求的 1 与退款门要求的 2 之间永远接不上。
 * ⑥ 钉住这条链能走通；⑦⑧ 钉住「其余状态分支不误处理」（门不许因为补链而放得过宽）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-m11-return-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
class OmsReturnApplyGuardIT {

    @Autowired
    private OmsOrderReturnApplyService service;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
    }

    /** 造一张指定状态的申请单（本表除 id 外皆可空 ⇒ 造行最省） */
    private long seed(int status) {
        jdbc.update("INSERT INTO oms_order_return_apply (order_id, company_address_id, return_name,"
                + " status, create_time) VALUES (?, ?, ?, ?, NOW())", 9_000_001L, 1L, "IT-11-2", status);
        Long id = jdbc.queryForObject("SELECT MAX(id) FROM oms_order_return_apply", Long.class);
        assertThat(id).as("夹具行必须造出来").isNotNull();
        return id;
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT status, handle_man, receive_time, receive_man, handle_note"
                + " FROM oms_order_return_apply WHERE id = ?", id);
    }

    private static OmsUpdateStatusParam p1(String man, String note) {
        OmsUpdateStatusParam p = new OmsUpdateStatusParam();
        p.setStatus(1);
        p.setReturnAmount(new java.math.BigDecimal("10.00"));
        p.setCompanyAddressId(1L);
        p.setHandleMan(man);
        p.setHandleNote(note);
        return p;
    }

    private static OmsUpdateStatusParam p2(String man, String note) {
        OmsUpdateStatusParam p = new OmsUpdateStatusParam();
        p.setStatus(2);
        p.setReceiveMan(man);
        p.setReceiveNote(note);
        p.setCompany("SF");
        p.setCompanyNo("SF-11-2");
        return p;
    }

    private static OmsUpdateStatusParam p3(String man) {
        OmsUpdateStatusParam p = new OmsUpdateStatusParam();
        p.setStatus(3);
        p.setHandleMan(man);
        p.setHandleNote("拒绝退货");
        return p;
    }

    @Test
    @DisplayName("11-2①：待处理(status=0) ⇒ 可处理，字段真的落地")
    void pendingCanBeHandled() {
        long id = seed(0);
        assertThat(service.updateStatus(id, p1("alice", "确认退货"))).as("待处理单应被处理").isEqualTo(1);
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo(1);
        assertThat(r.get("handle_man")).isEqualTo("alice");
        assertThat(r.get("handle_note")).isEqualTo("确认退货");
    }

    @Test
    @DisplayName("11-2②：已处理(status=1) ⇒ 0 行且整行逐字节不变（状态门）")
    void alreadyHandledRefused() {
        long id = seed(1);
        Map<String, Object> before = row(id);
        assertThat(service.updateStatus(id, p1("bob", "想改写已处理的单")))
                .as("已处理的申请单不许被再次改写").isEqualTo(0);
        assertThat(row(id)).as("被拒之后整行一个字节都不该动").isEqualTo(before);
    }

    @Test
    @DisplayName("11-2③：幂等 —— 同参数重复完成(status=2) ⇒ 第二次 0 行、receive_time 不被刷新")
    void repeatedCompleteIsIdempotent() {
        long id = seed(0);
        assertThat(service.updateStatus(id, p2("carol", "签收"))).isEqualTo(1);
        Object firstReceiveTime = row(id).get("receive_time");
        assertThat(firstReceiveTime).as("首次完成应落 receive_time").isNotNull();

        assertThat(service.updateStatus(id, p2("dave", "重复签收")))
                .as("重复调用必须 0 行（幂等）").isEqualTo(0);
        Map<String, Object> after = row(id);
        assertThat(after.get("receive_time")).as("重复调用不得刷新 receive_time").isEqualTo(firstReceiveTime);
        assertThat(after.get("receive_man")).as("重复调用不得改写 receive_man").isEqualTo("carol");
    }

    @Test
    @DisplayName("11-2④：非法状态(5) ⇒ 0 行")
    void illegalStatusRefused() {
        long id = seed(0);
        Map<String, Object> before = row(id);
        OmsUpdateStatusParam bad = new OmsUpdateStatusParam();
        bad.setStatus(5);
        assertThat(service.updateStatus(id, bad)).isEqualTo(0);
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    @DisplayName("11-2⑤：正向对照 —— 另一张待处理单确实能被处理（证明「0 行」不是恒真）")
    void positiveControlSecondPendingIsHandled() {
        long a = seed(0);
        long b = seed(0);
        assertThat(service.updateStatus(a, p1("erin", "A 单处理"))).isEqualTo(1);
        assertThat(service.updateStatus(b, p1("frank", "B 单处理"))).as("第二张待处理单同样要能处理").isEqualTo(1);
        assertThat(row(b).get("handle_man")).isEqualTo("frank");
    }

    // ==== MO-D104-2c：门按目标态分档（合法链走得通 + 其余分支不误处理）====

    @Test
    @DisplayName("D104-2c⑥：真流程链 —— 确认退货(0→1) 之后还能完成退货(1→2)")
    void confirmedApplyCanStillBeCompleted() {
        long id = seed(0);
        assertThat(service.updateStatus(id, p1("gina", "确认退货"))).as("第一发：待处理 ⇒ 退货中").isEqualTo(1);
        assertThat(service.updateStatus(id, p2("hank", "签收退货")))
                .as("第二发：退货中 ⇒ 已完成（这一发拿 0 行就等于售后链断在中间，退款门再也读不到 status=2）")
                .isEqualTo(1);
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo(2);
        assertThat(r.get("receive_time")).as("完成退货必须落 receive_time（后台与退款都读它）").isNotNull();
        assertThat(r.get("receive_man")).isEqualTo("hank");
        assertThat(r.get("handle_man")).as("第二支不许改写第一支落的 handle_man").isEqualTo("gina");
    }

    @Test
    @DisplayName("D104-2c⑦：终态不误处理 —— 已完成(2) 与已拒绝(3) 的行三支全拒、整行不动")
    void terminalRowsAreNotRewritten() {
        long finished = seed(2);
        Map<String, Object> beforeFinished = row(finished);
        assertThat(service.updateStatus(finished, p2("ivan", "再点一次完成"))).as("已完成不许被再次完成").isEqualTo(0);
        assertThat(service.updateStatus(finished, p1("judy", "已完成改回退货中"))).as("已完成不许被回退").isEqualTo(0);
        assertThat(service.updateStatus(finished, p3("karl"))).as("已完成不许被改成已拒绝").isEqualTo(0);
        assertThat(row(finished)).as("三笔全被拒 ⇒ 整行一个字节都不该动").isEqualTo(beforeFinished);

        long rejected = seed(3);
        Map<String, Object> beforeRejected = row(rejected);
        assertThat(service.updateStatus(rejected, p1("lisa", "已拒绝改成退货中"))).as("已拒绝不许被复活").isEqualTo(0);
        assertThat(service.updateStatus(rejected, p2("mike", "已拒绝改成已完成"))).as("已拒绝不许被复活").isEqualTo(0);
        assertThat(service.updateStatus(rejected, p3("nina"))).as("已拒绝不许被改写").isEqualTo(0);
        assertThat(row(rejected)).as("三笔全被拒 ⇒ 整行一个字节都不该动").isEqualTo(beforeRejected);
    }

    @Test
    @DisplayName("D104-2c⑧：退货中(1) 不许被拒绝(3) —— 拒绝只认待处理，门不许为补链而放宽")
    void inProgressCannotBeRejected() {
        long id = seed(1);
        Map<String, Object> before = row(id);
        assertThat(service.updateStatus(id, p3("olive"))).isEqualTo(0);
        assertThat(row(id)).as("被拒之后整行不动").isEqualTo(before);
    }
}
