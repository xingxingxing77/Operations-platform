package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MO-M1（卡 M1 步骤①「判据先行」的结构半边）：ops 表在夹具库里必须**建成 03 §3 那个形状**。
 *
 * <p>🔴 枚数沿革：M1 期钉的是**九表**（03 §3.1-3.9）。第十张 `ops_trade_event`（MO-D104-7b，现库 2026-10-18
 * 一手读数 = `ops_%` **10 张**）已进共享夹具 ⇒ 本类口径随之改为**十表**（`M9-fixtures` 收口批）。
 *
 * <p>🔴 口径：本类只测**结构与数据库原生约束**（表在不在 / 公共列补齐 / 生成列 STORED / CHECK 真强制 /
 * 默认值 / 唯一键引用列 / 并发同指纹只一行）。三账号与 6 过程 1 函数的**授权负向不在本类**——
 * 那份脚本是 `mall.` 限定的表级授权，跑不进名为 {@code mall_it} 的夹具库（实测 1227/1146，
 * 见 {@code Plan1/AUTOPILOT_STATE.md} §5-Q1），落点待拍板后单独成批。
 *
 * <p>🔴 阳性对照：每条「被拒」都配一条「应当过」——只数拒不算判据（AGENTS.md §6-1）。
 * 数据一律打自己的 ops 行并在 {@link #cleanOpsRows()} 里清净，⛔ 不碰业务表与禁改的证据行。
 */
@Tag("integration")
@DisplayName("MO-M1 ops 十表结构守卫：建形 / 默认值 / CHECK 强制 / 生成列唯一键")
class OpsSchemaGuardIT {

    private static final List<String> OPS_TABLES = List.of(
            "ops_incident", "ops_incident_evidence", "ops_diagnosis_run", "ops_repair_plan",
            "ops_repair_execution", "ops_audit_event", "ops_fault_injection", "ops_diagnosis_event",
            "ops_reconcile_receipt", "ops_trade_event", "ops_workflow_run", "ops_workflow_step");

    /** 取一条标量读数；读不到就抛，⛔ 让调用方拿 null 去"等于零"地假绿。 */
    private static String one(String sql) {
        MallMysqlContainer.ensureSchemaLoaded();
        return MallMysqlContainer.scalarString(sql);
    }

    private static long count(String sql) {
        MallMysqlContainer.ensureSchemaLoaded();
        return MallMysqlContainer.scalarLong(sql);
    }

    /** 夹具自清：只删本类自己造的 ops 行（业务表一行不碰）。 */
    private static void cleanOpsRows() {
        MallMysqlContainer.ensureSchemaLoaded();
        MallMysqlContainer.update(
                "DELETE FROM ops_diagnosis_event",
                "DELETE FROM ops_audit_event",
                "DELETE FROM ops_reconcile_receipt",
                "DELETE FROM ops_fault_injection",
                "DELETE FROM ops_repair_execution",
                "DELETE FROM ops_repair_plan",
                "DELETE FROM ops_diagnosis_run",
                "DELETE FROM ops_incident_evidence",
                "DELETE FROM ops_incident");
    }

    @AfterEach
    void tearDown() {
        cleanOpsRows();
    }

    @Test
    void tenTablesExistWithCommonColumns() {
        String names = one("SELECT GROUP_CONCAT(table_name ORDER BY table_name) FROM information_schema.tables"
                + " WHERE table_schema = DATABASE() AND table_name LIKE 'ops\\_%'");
        assertThat(names).as("03 §3.1-3.12 的十二表清单").isEqualTo(String.join(",",
                List.of("ops_audit_event", "ops_diagnosis_event", "ops_diagnosis_run", "ops_fault_injection",
                        "ops_incident", "ops_incident_evidence", "ops_reconcile_receipt",
                        "ops_repair_execution", "ops_repair_plan", "ops_trade_event",
                        "ops_workflow_run", "ops_workflow_step")));

        // 公共列补齐（03 §3 片段省略不写 ⇒ 施工脚本必须显式加，漏了这里就红）
        assertThat(count("SELECT COUNT(*) FROM (SELECT table_name FROM information_schema.columns"
                + " WHERE table_schema = DATABASE() AND table_name LIKE 'ops\\_%'"
                + " AND column_name IN ('id','create_time','update_time')"
                + " GROUP BY table_name HAVING COUNT(DISTINCT column_name) = 3) t"))
                .as("十二表都要有 id/create_time/update_time").isEqualTo(12);

        assertThat(count("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name LIKE 'ops\\_%' AND column_name = 'update_time'"
                + " AND extra LIKE '%on update CURRENT_TIMESTAMP%'")).isEqualTo(12);
    }

    @Test
    void generatedColumnsAreStoredAndUniquelyIndexed() {
        assertThat(count("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND column_name IN ('fingerprint_active','active_incident','plan_active')"
                + " AND extra = 'STORED GENERATED'")).as("三枚活动期归并键都是 STORED 生成列").isEqualTo(3);

        // 唯一键引用列逐枚点名（⛔ 只数索引个数：引用列写错一样数得对）
        assertThat(one("SELECT index_name FROM information_schema.statistics WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_incident' AND column_name = 'fingerprint_active' AND non_unique = 0"))
                .isEqualTo("uk_ops_incident_fp_active");
        assertThat(one("SELECT index_name FROM information_schema.statistics WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_diagnosis_run' AND column_name = 'active_incident' AND non_unique = 0"))
                .isEqualTo("uk_ops_run_active");
        assertThat(one("SELECT index_name FROM information_schema.statistics WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_repair_plan' AND column_name = 'plan_active' AND non_unique = 0"))
                .isEqualTo("uk_ops_plan_active");
    }

    @Test
    void fourCheckConstraintsAreEnforced() {
        // 🔴 视图名口径：CHECK 的强制位在 TABLE_CONSTRAINTS.ENFORCED，子句文本在 CHECK_CONSTRAINTS
        //    （03 §5.2-8 那句"看 CHECK_CONSTRAINTS 是否 enforced"字面上跑不通：那张视图没有 enforcement 列，实测 1054）
        assertThat(count("SELECT COUNT(*) FROM information_schema.table_constraints tc"
                + " JOIN information_schema.check_constraints cc"
                + " ON cc.constraint_schema = tc.constraint_schema AND cc.constraint_name = tc.constraint_name"
                + " WHERE tc.constraint_schema = DATABASE() AND tc.constraint_type = 'CHECK'"
                + " AND tc.enforced = 'YES'"))
                .as("四条 CHECK 全在且 enforced=YES（MySQL 8.0.16 起才强制；本镜像读数见 versionIsAtLeast8016）")
                .isEqualTo(4);
    }

    @Test
    void mysqlVersionIsNewEnoughForChecks() {
        String version = one("SELECT VERSION()");
        assertThat(version).as("SELECT VERSION() 现值（卡十轮 ⑬ 那条 🟡 的落点）").isNotBlank();
        String[] parts = version.split("\\.");
        int major = Integer.parseInt(parts[0]);
        int minor = Integer.parseInt(parts[1]);
        int patch = Integer.parseInt(parts[2].split("[^0-9]")[0]);
        assertThat(major > 8 || (major == 8 && (minor > 0 || patch >= 16)))
                .as("%s 是否 ≥ 8.0.16（CHECK 强制的下限）", version).isTrue();
    }

    @Test
    void budgetAndStatusDefaultsMatchDdl() {
        assertThat(one("SELECT column_default FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_diagnosis_run' AND column_name = 'budget_limit'")).isEqualTo("2.0000");
        assertThat(one("SELECT is_nullable FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_diagnosis_run' AND column_name = 'budget_limit'")).isEqualTo("NO");
        // 卡十三轮 ⑫：execution 必须有 DEFAULT 1（插不出"一创建就 VERIFIED"）
        assertThat(one("SELECT column_default FROM information_schema.columns WHERE table_schema = DATABASE()"
                + " AND table_name = 'ops_repair_execution' AND column_name = 'status'")).isEqualTo("1");
        for (String table : List.of("ops_incident", "ops_diagnosis_run", "ops_repair_plan", "ops_repair_execution")) {
            assertThat(one("SELECT column_default FROM information_schema.columns WHERE table_schema = DATABASE()"
                    + " AND table_name = '" + table + "' AND column_name = 'status'"))
                    .as(table + " 的 status 默认初态").isEqualTo("1");
        }

        // 实插一条后的默认读数（⛔ 只看 DDL 文本不算，要量落到库里的那一行）
        cleanOpsRows();
        MallMysqlContainer.update("INSERT INTO ops_diagnosis_run(incident_id) VALUES (1)");
        assertThat(one("SELECT CONCAT(budget_limit,'|',budget_currency,'|',budget_reserved,'|',budget_settled,'|',"
                + "budget_overrun,'|',last_event_seq,'|',fence,'|',status) FROM ops_diagnosis_run LIMIT 1"))
                .isEqualTo("2.0000|CNY|0.0000|0.0000|0|0|0|1");

        // 预留额向上取整口径（CEILING 与 ROUND 必须给出不同读数，否则"严格上限"不成立）
        assertThat(one("SELECT CONCAT(CEILING(0.12344*10000)/10000, '|', ROUND(0.12344,4))"))
                .as("CEILING=0.1235 而 ROUND=0.1234 ⇒ 预留按向上取整").isEqualTo("0.1235|0.1234");
    }

    @Test
    void activeFingerprintSlotIsTakenAndReleased() {
        cleanOpsRows();
        MallMysqlContainer.update(
                "INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                        + " VALUES('INC-20261015-AAA00001','fp-guard-1','PAY_ORDER_MISMATCH','t',NOW())");
        // 阳性对照：换指纹的活动行插得进
        MallMysqlContainer.update(
                "INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                        + " VALUES('INC-20261015-AAA00002','fp-guard-2','PAY_ORDER_MISMATCH','t',NOW())");
        assertThat(count("SELECT COUNT(*) FROM ops_incident")).isEqualTo(2);

        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                        + " VALUES('INC-20261015-AAA00003','fp-guard-1','PAY_ORDER_MISMATCH','t',NOW())"))
                .as("活动期同指纹第二行撞 uk_ops_incident_fp_active")
                .hasMessageContaining("Duplicate entry 'fp-guard-1'");

        // 终态 ⇒ 生成列置 NULL ⇒ 同指纹可再建（这就是"再检出开新事件"的库侧依据）
        MallMysqlContainer.update("UPDATE ops_incident SET status = 4, resolved_at = NOW()"
                + " WHERE incident_no = 'INC-20261015-AAA00001'" /* ⛔ 别按 id 定位：DELETE 不清 AUTO_INCREMENT，夹具里的 id 每轮都漂 */);
        MallMysqlContainer.update(
                "INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                        + " VALUES('INC-20261015-AAA00004','fp-guard-1','PAY_ORDER_MISMATCH','t',NOW())");
        assertThat(count("SELECT COUNT(*) FROM ops_incident WHERE fingerprint = 'fp-guard-1'")).isEqualTo(2);

        // 🔴 十轮定稿：ESCALATED(5) 计入活动集 ⇒ 占着坑，同指纹再建必撞
        MallMysqlContainer.update("UPDATE ops_incident SET status = 5 WHERE incident_no = 'INC-20261015-AAA00004'");
        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                        + " VALUES('INC-20261015-AAA00005','fp-guard-1','PAY_ORDER_MISMATCH','t',NOW())"))
                .hasMessageContaining("Duplicate entry 'fp-guard-1'");
    }

    @Test
    void budgetEventChecksAndReservationUniqueKey() {
        cleanOpsRows();
        MallMysqlContainer.update("INSERT INTO ops_diagnosis_run(incident_id) VALUES (1)");
        long runId = MallMysqlContainer.scalarLong("SELECT id FROM ops_diagnosis_run LIMIT 1");

        // 阳性对照：普通事件（class 走默认 1，四个账务列全空）插得进
        MallMysqlContainer.update("INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload) VALUES ("
                + runId + ",1,'run_queued','{}')");
        assertThat(count("SELECT COUNT(*) FROM ops_diagnosis_event")).isEqualTo(1);

        // class=2 却漏 reservation_id ⇒ CHECK 双向里"必填"那一半（3819）
        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload,event_class,reservation_id)"
                        + " VALUES(" + runId + ",2,'x','{}',2,NULL)"))
                .hasMessageContaining("ck_ops_diag_event_budget_full");
        // class=1 却带账务列 ⇒ 另一半（漏填/多填都要拒）
        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload,reservation_id,budget_event_kind,"
                        + "price_table_version,fx_rate_version) VALUES(" + runId + ",3,'x','{}','R1',1,'v','v')"))
                .hasMessageContaining("ck_ops_diag_event_budget_absent");
        // kind=5 ⇒ ⛔ 让 TINYINT 自己表达业务语义
        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload,event_class,reservation_id,"
                        + "budget_event_kind,price_table_version,fx_rate_version) VALUES("
                        + runId + ",4,'x','{}',2,'R2',5,'v','v')"))
                .hasMessageContaining("ck_ops_diag_event_budget_kind");
        // 合法账务行插得进，同 reservation+kind 二次 ⇒ 撞唯一键
        MallMysqlContainer.update("INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload,event_class,"
                + "reservation_id,budget_event_kind,price_table_version,fx_rate_version) VALUES("
                + runId + ",5,'x','{}',2,'R3',1,'v','v')");
        assertThatThrownBy(() -> MallMysqlContainer.update(
                "INSERT INTO ops_diagnosis_event(run_id,seq,event_type,payload,event_class,reservation_id,"
                        + "budget_event_kind,price_table_version,fx_rate_version) VALUES("
                        + runId + ",6,'x','{}',2,'R3',1,'v','v')"))
                .hasMessageContaining("Duplicate entry");
    }

    @Test
    void auditEventKeyNotNullAndReplayRejected() {
        cleanOpsRows();
        MallMysqlContainer.update("INSERT INTO ops_audit_event(actor,action,event_key) VALUES('svc:gateway','CREATE','exec:1:attempt:0')");
        assertThat(count("SELECT COUNT(*) FROM ops_audit_event")).as("阳性对照：带键插得进").isEqualTo(1);

        // 缺键 ⇒ 严格模式下报 1364；显式 NULL ⇒ 1048。🔴 卡十轮 ⑬ 写的是 1048 ⇒ 口径按实测两条都记（都拒才是要害）
        assertThatThrownBy(() -> MallMysqlContainer.update("INSERT INTO ops_audit_event(actor,action) VALUES('svc:gateway','CREATE')"))
                .hasMessageContaining("event_key");
        assertThatThrownBy(() -> MallMysqlContainer.update("INSERT INTO ops_audit_event(actor,action,event_key) VALUES('svc:gateway','CREATE',NULL)"))
                .hasMessageContaining("cannot be null");
        assertThatThrownBy(() -> MallMysqlContainer.update("INSERT INTO ops_audit_event(actor,action,event_key) VALUES('svc:gateway','CREATE','exec:1:attempt:0')"))
                .hasMessageContaining("Duplicate entry");
        // 换 phase / 换 fence 是**不同**一次可追溯尝试 ⇒ 都插得进（⛔ 被唯一键吞掉就是审计丢人）
        MallMysqlContainer.update(
                "INSERT INTO ops_audit_event(actor,action,event_key) VALUES('svc:recovery-worker','EXECUTE','exec:1:recovery:1')",
                "INSERT INTO ops_audit_event(actor,action,event_key) VALUES('svc:recovery-worker','EXECUTE','exec:1:recovery:2')");
        assertThat(count("SELECT COUNT(*) FROM ops_audit_event")).isEqualTo(3);
    }

    @Test
    void concurrentScannersCreateSingleRowPerFingerprint() throws Exception {
        cleanOpsRows();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<String> job = () -> {
                start.await();
                String no = "INC-20261015-RACE" + String.format("%04d", Thread.currentThread().getId() % 9000);
                try (Connection c = MallMysqlContainer.connect(); Statement s = c.createStatement()) {
                    s.executeUpdate("INSERT INTO ops_incident(incident_no,fingerprint,type,title,detected_at)"
                            + " VALUES('" + no + "','fp-race','PAY_ORDER_MISMATCH','t',NOW())");
                    return "OK";
                } catch (SQLException e) {
                    return "DUP:" + e.getErrorCode();
                }
            };
            List<Future<String>> futures = List.of(pool.submit(job), pool.submit(job));
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> f : futures) {
                results.add(f.get());
            }
            assertThat(results).as("一发成、一发撞唯一键").containsExactlyInAnyOrder("OK", "DUP:1062");
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM ops_incident WHERE fingerprint = 'fp-race'"))
                .as("库里只有一行").isEqualTo(1);
    }
}
