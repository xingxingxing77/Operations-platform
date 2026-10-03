package com.dev.mall.portal.it;

import com.dev.mall.portal.service.MemberAiPreferenceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-53 那张 {@code ums_member_ai_preference} 的活体判据（批142）。
 *
 * <p>此前它只有两枚 Mockito 桩（{@code AiPreferenceGuardTest}、{@code MemberAiPreferenceWhitelistTest}），
 * 断的是「服务把什么交给 DAO」，⛔ 三件真正会坏的事一件都断不到：
 * <ol>
 *   <li><b>一人一行</b>靠的是库里的 {@code uk_member_id}，不是 Java 里的 if —— 索引没建对，桩测照样绿；</li>
 *   <li><b>清除留痕 + 再写复位</b>：{@code delete_status} 的读侧过滤与 {@code ON DUPLICATE … delete_status = 0}
 *       是<b>两条 SQL 的两端</b>，mock 出来的 DAO 没有这两端；</li>
 *   <li><b>全被拒的那次写不许把已有偏好清掉</b>（服务里那句 {@code kept.isEmpty()} 提前返回）——
 *       桩测顶多断"没调 DAO"，断不到库里那一行还在不在。</li>
 * </ol>
 *
 * <p>夹具口径：本类用的是<b>抽出来的建表段</b> {@code document/sql/it-fixture-member-ai-preference.sql}，
 * ⛔ 不是 DBA 包本体（那包 §4 回滚段带 {@code DROP TABLE IF EXISTS}，整包灌进夹具会"建完就删、表数断言还全绿"，
 * 10-04 批141 现证，记 {@code plan/06} §12）。最后一条判据把"两处成对"钉住，改一边就红。
 */
@Tag("integration")
@SpringJUnitConfig(GuardSqlTestConfig.class)
class MemberAiPreferenceIT {

    private static final long MEMBER_A = 997_701L;
    private static final long MEMBER_B = 997_702L;

    @Autowired
    private MemberAiPreferenceService preferenceService;

    @AfterEach
    void removeFixtures() {
        MallMysqlContainer.update("DELETE FROM ums_member_ai_preference WHERE member_id IN ("
                + MEMBER_A + "," + MEMBER_B + ")");
        assertThat(MallMysqlContainer.scalarLong("SELECT COUNT(*) FROM ums_member_ai_preference"
                + " WHERE member_id IN (" + MEMBER_A + "," + MEMBER_B + ")")).as("夹具行未删净").isZero();
    }

    private Map<String, Object> prefs(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private long rowsOf(long memberId) {
        return MallMysqlContainer.scalarLong(
                "SELECT COUNT(*) FROM ums_member_ai_preference WHERE member_id = " + memberId);
    }

    private long deleteStatusOf(long memberId) {
        return MallMysqlContainer.scalarLong(
                "SELECT delete_status FROM ums_member_ai_preference WHERE member_id = " + memberId);
    }

    /** 库里那份原文（json 列取字符串）。行不存在时 {@code scalarString} 回 null —— 判据里要区分"没行"与"列为 NULL"。 */
    private String storedJson(long memberId) {
        return MallMysqlContainer.scalarString(
                "SELECT CAST(preferences AS CHAR) FROM ums_member_ai_preference WHERE member_id = " + memberId);
    }

    @Test
    @DisplayName("一人一行是真索引：第二次写覆盖同一行，且覆盖不是合并（未再给的键会消失）")
    void secondWriteOverwritesTheSameRowRatherThanMergingIntoIt() {
        preferenceService.write(MEMBER_A, prefs("budget", 1000, "scene", "通勤"));
        assertThat(preferenceService.read(MEMBER_A)).as("前置：两键都要真落库").containsKeys("budget", "scene");

        preferenceService.write(MEMBER_A, prefs("budget", 2000));

        assertThat(rowsOf(MEMBER_A)).as("🔴 uk_member_id 若没建对，这里会是 2 行").isEqualTo(1);
        Map<String, Object> after = preferenceService.read(MEMBER_A);
        assertThat(after).as("新值生效").containsEntry("budget", 2000);
        assertThat(after).as("覆盖不是合并：第二次没给 scene，旧值就该消失").doesNotContainKey("scene");
        assertThat(MallMysqlContainer.scalarLong(
                "SELECT JSON_VALID(preferences) FROM ums_member_ai_preference WHERE member_id = " + MEMBER_A))
                .as("json 列里那份必须是合法 JSON").isEqualTo(1);

        // 🔴 阳性对照：另一个会员写同键不能顺手改到 A 的行（WHERE 写丢就会串）
        preferenceService.write(MEMBER_B, prefs("budget", 1));
        assertThat(preferenceService.read(MEMBER_A)).as("A 的预算不许被 B 的写影响").containsEntry("budget", 2000);
    }

    @Test
    @DisplayName("清除是软删：行留着、读口看不见；再写必须把 delete_status 复位（桩测两端都断不到）")
    void clearKeepsTheRowAndHidesItFromReadWhileTheNextWriteReEnablesIt() {
        preferenceService.write(MEMBER_A, prefs("scene", "出差"));

        assertThat(preferenceService.clear(MEMBER_A)).as("clear 要回真行数").isEqualTo(1);

        assertThat(rowsOf(MEMBER_A)).as("⛔ 不物理删：D43 要「清除这件事本身留痕」").isEqualTo(1);
        assertThat(deleteStatusOf(MEMBER_A)).as("软删位要落 1").isEqualTo(1);
        assertThat(storedJson(MEMBER_A)).as("preferences 置 NULL").isNull();
        // 🔴 读侧过滤（delete_status = 0）：⛔ 光断"读回空"没有牙 —— preferences 本来就是 NULL，
        //    把 SQL 里那句过滤摘掉照样回空（M1 就是这么活下来的，10-04 批142 现证）。
        //    所以必须**自己造出"脏行"**：行留着、preferences 写成非空、delete_status=1 ——
        //    这时还读得到，就说明过滤真的在 SQL 里，而不是靠清除那次把值置空蹭出来的。
        MallMysqlContainer.update("UPDATE ums_member_ai_preference"
                + " SET preferences = CAST('{\"scene\":\"脏行：清除后又被外部写成非空\"}' AS JSON), delete_status = 1"
                + " WHERE member_id = " + MEMBER_A);
        assertThat(deleteStatusOf(MEMBER_A)).as("前置：行是「已清除 + 非空偏好」的脏形状").isEqualTo(1);
        assertThat(storedJson(MEMBER_A)).as("前置：库里那份确实非空（否则下面那条断言恒真）").contains("脏行");
        assertThat(preferenceService.read(MEMBER_A)).as("清除过的行必须被读口挡掉（不是靠 preferences 为 NULL 蹭绿）").isEmpty();

        // 🔴 复位（ON DUPLICATE KEY UPDATE 里那句 delete_status = 0）：摘掉它，下面三条全红
        preferenceService.write(MEMBER_A, prefs("category", "耳机"));
        assertThat(deleteStatusOf(MEMBER_A)).as("会员重新产生偏好 ⇒ 行必须重新有效").isZero();
        assertThat(preferenceService.read(MEMBER_A)).as("复位后读口要能看见新偏好").containsEntry("category", "耳机");
        assertThat(storedJson(MEMBER_A)).as("库里那份含新值").contains("耳机");
    }

    @Test
    @DisplayName("全被拒的那一次写，⛔ 不许把已有偏好覆盖成空（服务那句 kept.isEmpty() 提前返回的活体判据）")
    void aWriteWhereEverythingIsRejectedLeavesTheExistingRowUntouched() {
        preferenceService.write(MEMBER_A, prefs("budget", 1000));

        Map<String, Object> result = preferenceService.write(MEMBER_A,
                prefs("phone", "13800001234", "budget", 0, "scene", "   "));

        assertThat(result).as("三个键都不合法：敏感键、非正整数、空白文本 ⇒ 全丢").isEmpty();
        assertThat(rowsOf(MEMBER_A)).as("行不许被这次写清掉").isEqualTo(1);
        assertThat(deleteStatusOf(MEMBER_A)).as("也不许被改成软删").isZero();
        assertThat(storedJson(MEMBER_A)).as("🔴 已有偏好原样还在（摘掉早退就会看见它被覆盖）").contains("1000");
        assertThat(storedJson(MEMBER_A)).as("敏感键一次都没进库").doesNotContain("phone");
    }

    @Test
    @DisplayName("白名单是唯一入口：三枚正键落库，名单外的键连列里都不出现")
    void onlyWhitelistedKeysEverReachTheRow() {
        Map<String, Object> kept = preferenceService.write(MEMBER_A,
                prefs("budget", 500, "scene", "送礼", "category", "耳机",
                        "phone", "13800001234", "nickname", "张三", "gender", 1));

        assertThat(kept).as("返回的就是实际落库的内容").hasSize(3)
                .containsEntry("budget", 500).containsEntry("scene", "送礼").containsEntry("category", "耳机");
        String json = storedJson(MEMBER_A);
        assertThat(json).as("三枚正键都在").contains("budget").contains("送礼").contains("耳机");
        assertThat(json).as("🔴 敏感键不进 json 列（D43 红线：白名单外禁入）").doesNotContain("phone");
        assertThat(json).doesNotContain("nickname").doesNotContain("张三").doesNotContain("gender");
    }

    @Test
    @DisplayName("两个会员互不清除：A 的自助清除只动 A 那一行")
    void oneMembersClearCannotTouchAnotherMembersRow() {
        preferenceService.write(MEMBER_A, prefs("budget", 111));
        preferenceService.write(MEMBER_B, prefs("budget", 222));

        assertThat(preferenceService.clear(MEMBER_A)).isEqualTo(1);

        assertThat(deleteStatusOf(MEMBER_A)).as("A 被清除").isEqualTo(1);
        assertThat(deleteStatusOf(MEMBER_B)).as("🔴 B 的行必须仍是有效位（WHERE 写丢就全员连坐）").isZero();
        assertThat(preferenceService.read(MEMBER_B)).as("B 的偏好读得到").containsEntry("budget", 222);
        assertThat(preferenceService.read(MEMBER_A)).as("A 读回空").isEmpty();
    }

    /**
     * 🔴 夹具与 DBA 包必须<b>成对</b>：本类用的是抽出来的建表段脚本，而生产/dev 的真迁移是那份 DBA 包。
     * 只要有人改了包 §2 的列形状而忘了改夹具，判据就会在一张<b>与生产不同形</b>的表上跑绿 —— 这条判据把它钉住。
     * （口径照 {@code UnmigratedSchemaGuardIT}：判据读产品真正会跑的那份文本，⛔ 不手抄当第二份知识。）
     */
    @Test
    @DisplayName("夹具脚本与 DBA 包的 §2 建表段逐字成对（改一边就红）")
    void dbaPackageAndFixtureAreAPairedCopy() throws IOException {
        String pkg = readRepoFile("document/sql/upgrade-member-ai-preference.sql");
        String fixture = readRepoFile("document/sql/it-fixture-member-ai-preference.sql");
        String fromPkg = createBlock(pkg);
        String fromFixture = createBlock(fixture);
        assertThat(fromPkg).as("DBA 包 §2 里要能抠出 CREATE TABLE 段（抠不到就是那段改了形，判据会恒真）").isNotEmpty();
        assertThat(fromFixture).as("夹具脚本同理").isNotEmpty();
        assertThat(fromFixture).as("🔴 夹具那份必须与包 §2 逐字一致（空白折叠后比）").isEqualTo(fromPkg);
    }

    /** 抠出 {@code CREATE TABLE `ums_member_ai_preference` … ;} 那一段；两处都用同一条规则，⛔ 不各自发明 */
    private static String createBlock(String text) {
        int start = text.indexOf("CREATE TABLE `ums_member_ai_preference`");
        if (start < 0) {
            return "";
        }
        int end = text.indexOf(';', start);
        return end < 0 ? "" : text.substring(start, end + 1).replaceAll("\\s+", " ").trim();
    }

    private static String readRepoFile(String rel) throws IOException {
        for (Path dir : List.of(Paths.get(".."), Paths.get("."))) {
            Path p = dir.resolve(rel);
            if (Files.isRegularFile(p)) {
                return Files.readString(p, StandardCharsets.UTF_8);
            }
        }
        throw new IOException("找不到 " + rel + "（surefire 的工作目录是模块目录还是仓库根？）");
    }
}
