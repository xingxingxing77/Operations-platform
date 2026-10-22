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
 * portal 运行时连库账号的最小权限闸（纯文件断言，无容器，跑在默认 {@code mvn -o test} 里）。
 *
 * <p>背景：2026-10-20 盘点时，portal 的基线配置（{@code application.yml}）与 Nacos dev dataId 两侧都是
 * {@code username: root}，数据库侧最小权限对 portal 不成立。2026-10-21 已建独立账号
 * {@code mall_portal}（授权脚本 {@code document/sql/upgrade-portal-user.sql}），两侧配置同步换号。
 *
 * <p>本测试固定三件事（防止配置悄悄漂回 root，也防止只改这里的常量蒙混过关）：
 * <ol>
 *   <li><b>基线档</b>：{@code application.yml} 的 {@code spring.datasource.username} = {@code mall_portal}；</li>
 *   <li><b>Nacos 仓库副本</b>：{@code config/portal/mall-portal-dev.yaml} 的 {@code username} 同值
 *       （两侧必须同步改，不能出现一边 root 一边非 root 的半成品状态）；</li>
 *   <li><b>口令不进仓库</b>：基线档 {@code password} 必须是 {@code CHANGE_ME} 占位（真实口令只在 Nacos ENC / env）。</li>
 * </ol>
 *
 * <p>运行时行为（职责外 ops 表零写入、零 DDL、业务写路径可执行）由
 * {@code PortalDatasourceLeastPrivilegeIT}（{@code @Tag("integration")}，需容器）验证。
 * 全量 portal 集成测试本身跑在非 root 的夹具账号 {@code mall_it} 上，作为"业务写路径在非 root 账号下可用"的旁证。
 *
 * <p>防回归验证：把基线或 Nacos 副本任一 {@code username} 改回 {@code root}，对应用例失败；
 * 把 {@code password} 改成真实值，第 3 条用例失败。
 */
class OpsPortalDatasourceAccountTest {

    /** 运行时连库账号（最小权限档；脚本 = {@code document/sql/upgrade-portal-user.sql}）。 */
    private static final String LEAST_PRIVILEGE_ACCOUNT = "mall_portal";
    private static final String PLACEHOLDER_PASSWORD = "CHANGE_ME";

    private static final Pattern BASELINE_USERNAME = Pattern.compile("(?m)^    username:\\s*(\\S+)\\s*$");
    private static final Pattern BASELINE_PASSWORD = Pattern.compile("(?m)^    password:\\s*(\\S+)");
    private static final Pattern NACOS_USERNAME = Pattern.compile("(?m)^    username:\\s*(\\S+)\\s*$");

    @Test
    void baselineDatasourceAccountIsTheLeastPrivilegeAccount() throws Exception {
        String account = firstGroup(BASELINE_USERNAME, baselineText(), "application.yml 缺 `    username:` 行");
        assertThat(account)
                .as("portal 基线连库账号（application.yml 的 spring.datasource.username）应恒为 %s；"
                        + "现值 %s ⇒ 有人把 R2① 的收口回退了（⛔ 只改本测试常量了事）",
                        LEAST_PRIVILEGE_ACCOUNT, account)
                .isEqualTo(LEAST_PRIVILEGE_ACCOUNT);
    }

    @Test
    void nacosRepoCopyUsesTheSameAccount() throws Exception {
        Path p = findRoot().resolve("config/portal/mall-portal-dev.yaml");
        String account = firstGroup(NACOS_USERNAME, Files.readString(p, StandardCharsets.UTF_8),
                "Nacos 仓库副本缺 `    username:` 行");
        assertThat(account)
                .as("Nacos 仓库副本（%s）的 spring.datasource.username 应与基线档同值 %s；现值 %s",
                        p, LEAST_PRIVILEGE_ACCOUNT, account)
                .isEqualTo(LEAST_PRIVILEGE_ACCOUNT);
    }

    @Test
    void baselinePasswordStaysAPlaceholder() throws Exception {
        String password = firstGroup(BASELINE_PASSWORD, baselineText(), "application.yml 缺 `    password:` 行");
        assertThat(password)
                .as("仓库基线档的连库口令必须是占位 %s（真实口令只在 Nacos ENC / 环境变量）",
                        PLACEHOLDER_PASSWORD)
                .isEqualTo(PLACEHOLDER_PASSWORD);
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

    private static String baselineText() throws Exception {
        return Files.readString(findRoot().resolve("mall-portal/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
    }

    private static String firstGroup(Pattern pattern, String text, String missingMessage) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            fail(missingMessage + " ⇒ 配置形状变了，本闸要跟着改");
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
