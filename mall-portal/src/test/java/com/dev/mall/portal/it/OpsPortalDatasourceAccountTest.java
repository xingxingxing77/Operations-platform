package com.dev.mall.portal.it;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * MO-WRAP-R2①：**portal 运行时连库账号的已知缺口闸**（无容器，跑在默认门禁 {@code mvn -o test} 里）。
 *
 * <p>卡 B6 要的第三格之一是「权限绕过」的活体判据。2026-10-20 只读取数（⛔ 未改任何配置，那是环境/运维面）：
 * <ul>
 *   <li>仓内基线 {@code mall-portal/src/main/resources/application.yml:36} = {@code username: root}；</li>
 *   <li>Nacos 侧 {@code DEFAULT_GROUP/mall-portal-dev.yaml:4} 也是 {@code username: root}
 *       （留档在 {@code .qoder-tmp/nacos-restore/tenant-config-data/public/DEFAULT_GROUP/mall-portal-dev.yaml}，
 *       ⚠️ 那是临时目录，⛔ 当长期依据；本闸只钉仓内基线）；</li>
 *   <li>⇒ **portal 进程用 root 连库，数据库侧最小权限对 portal 不成立** —— 这**不是"旁证不足"，
 *       是已确认不成立**。{@code OpsAccountGuardIT} 那 8 格证的是 {@code ops_reader/ops_writer/ops_writer_admin}
 *       三账号的授权负向，与本缺口正交（⛔ 拿它当"权限绕过已封"的证据）。</li>
 * </ul>
 *
 * <p>所以本闸不假装能修它，只做两件事：<b>把现值钉住</b>（缺口不许悄悄漂成"看着像修了"）、
 * <b>把验收条件写死在闸里</b>（一旦有人把账号换掉，本闸立刻红并告诉他还差什么）。
 *
 * <p>🟡 翻 ✅ 的三个条件（缺一格 ⛔ 翻）：
 * <ol>
 *   <li>基线 + Nacos 两侧的 {@code spring.datasource.username} 都不是 {@code root}；</li>
 *   <li>该账号对 {@code ops_*} 之外的表**无写权限**（在 {@code OpsAccountGuardIT} 里补一格活体：
 *       用该账号直写 {@code oms_order} 必须被拒 1142/1143）；</li>
 *   <li>portal 的既有写路径（下单/退款/库存…）在该账号下全绿 —— 否则就是"锁了库、断了业务"。</li>
 * </ol>
 *
 * <p>变异靶：把 {@code application.yml} 的 {@code username} 改成非 {@code root}（或删掉该行）⇒
 * 第 1 格与第 2 格的"缺口仍在"判定都会变 ⇒ 至少一格红（⛔ 让人以为改个字符串就把 B6 那格收了）。
 */
class OpsPortalDatasourceAccountTest {

    /** 当前已知缺口：portal 基线连库账号。🔴 改成别的值 ⇒ 先读本类头 §🟡 那三条，⛔ 只改常量。 */
    private static final String KNOWN_GAP_ACCOUNT = "root";

    private static final Pattern BASELINE_USERNAME = Pattern.compile("(?m)^    username:\\s*(\\S+)\\s*$");

    @Test
    void baselineDatasourceAccountIsStillTheKnownGap() throws Exception {
        String account = baselineAccount();
        assertThat(account)
                .as("portal 基线连库账号（application.yml 的 spring.datasource.username）读数变了：旧 = %s、现 = %s。"
                        + "若你正在收 R2①，读完本类头那三条再走 —— ⛔ 只改本测试的常量了事",
                        KNOWN_GAP_ACCOUNT, account)
                .isEqualTo(KNOWN_GAP_ACCOUNT);
    }

    @Test
    void gapIsStillOpenSoAccountGuardCannotClaimTheBypassCell() throws Exception {
        // 本格是"账实一致"格：缺口开着（账号 = root）⇒ B6 那格只能标 🟡；
        // 缺口真关了（账号 ≠ root）⇒ 本格强制红，提醒把 🟡 翻成 ✅ 并补活体判据。
        boolean gapOpen = KNOWN_GAP_ACCOUNT.equals(baselineAccount());
        assertThat(gapOpen)
                .as("portal 连库账号已不是 root ⇒ R2① 的数据库侧最小权限缺口**具备了收口前提**："
                        + "① 在 OpsAccountGuardIT 补一格「该账号直写 oms_order 被拒 1143」；"
                        + "② 跑 portal 既有写路径回归；③ 之后才把 Plan1 里 B6 那格从 🟡 翻 ✅、"
                        + "并把本测试（连同 KNOWN_GAP 这个形状）一起删掉或改写")
                .isTrue();
    }

    @Test
    void noProfileOverrideHidesTheEffectiveAccount() throws Exception {
        Path root = findRoot();
        for (String profile : List.of("application-dev.yml", "application-prod.yml")) {
            Path p = root.resolve("mall-portal/src/main/resources/" + profile);
            if (!Files.exists(p)) {
                continue;
            }
            String text = Files.readString(p, StandardCharsets.UTF_8);
            assertThat(Pattern.compile("(?m)^\\s+username:\\s*\\S+").matcher(text).find())
                    .as("%s 里出现了 username ⇒ 本闸读的基线档可能不是运行时生效档，"
                            + "先量清楚哪份生效再信本闸（⛔ 让它空转成假绿）", profile)
                    .isFalse();
        }
    }

    // ------------------------------------------------------------------

    private static String baselineAccount() throws Exception {
        Path p = findRoot().resolve("mall-portal/src/main/resources/application.yml");
        String text = Files.readString(p, StandardCharsets.UTF_8);
        Matcher m = BASELINE_USERNAME.matcher(text);
        if (!m.find()) {
            fail("在 " + p + " 里找不到 `    username:` 行 ⇒ 数据源配置形状变了，本闸要跟着改");
        }
        return m.group(1);
    }

    /** 从当前工作目录往上找仓根（含 {@code mall-portal/src/main/resources/application.yml} 的那一层）。 */
    private static Path findRoot() {
        Path cur = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && cur != null; i++) {
            if (Files.exists(cur.resolve("mall-portal/src/main/resources/application.yml"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("找不到仓根（往上 6 层都没有 mall-portal/src/main/resources/application.yml）");
    }
}
