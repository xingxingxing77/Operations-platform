package com.dev.mall.mbg;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源码级守卫：2026-12-12 删掉的 23 个查询条件类不许再被代码生成器带回来。
 *
 * <p>为什么要有这道闸：{@code mall-mbg/src/main/resources/generatorConfig.xml} 的表配置是
 * {@code <table tableName="%">}（所有表），重跑生成器会把这 23 个类连同实体、接口、映射 XML 一起重新生成。
 * 生成器要连数据库、平时不会跑，所以只靠"没人提交"挡不住；这道测试在门禁里点名它们，回来了就红。
 *
 * <p>为什么不查"有没有被引用"：类文件都不存在时，引用会直接编译失败，比测试更早拦住。这里只查文件在不在，
 * 判定简单、没有假阴性。
 */
class RemovedExampleGuardTest {

    /** 23 个已确认无人使用的查询条件类，2026-12-12 随实体类、接口、映射 XML 一起删掉。 */
    private static final List<String> REMOVED = List.of(
            "CmsMemberReport",
            "CmsSubjectCategory",
            "CmsSubjectComment",
            "CmsTopic",
            "CmsTopicCategory",
            "CmsTopicComment",
            "PmsAlbum",
            "PmsAlbumPic",
            "PmsCommentReplay",
            "PmsFeightTemplate",
            "SmsFlashPromotionLog",
            "UmsAdminPermissionRelation",
            "UmsGrowthChangeHistory",
            "UmsIntegrationChangeHistory",
            "UmsMemberLoginLog",
            "UmsMemberMemberTagRelation",
            "UmsMemberProductCategoryRelation",
            "UmsMemberRuleSetting",
            "UmsMemberStatisticsInfo",
            "UmsMemberTag",
            "UmsMemberTask",
            "UmsPermission",
            "UmsRolePermissionRelation");

    @Test
    void removedExamplesStayRemoved() throws IOException {
        Path modelDir = repoRoot().resolve("mall-mbg/src/main/java/com/dev/mall/model");
        assertThat(modelDir).as("先证扫对了目录：%s", modelDir).isDirectory();

        List<String> back = new ArrayList<>();
        for (String name : REMOVED) {
            if (Files.exists(modelDir.resolve(name + "Example.java"))) {
                back.add(name + "Example");
            }
        }
        assertThat(back)
                .as("这些查询条件类已确认没人用、2026-12-12 已删；重跑代码生成器会带回来，请把它们加回排除清单或确认后重新评审")
                .isEmpty();

        // 阳性对照：目录里还剩 51 个仍在用的 Example，证明上面的检查不是扫了个空目录
        try (var stream = Files.list(modelDir)) {
            long remaining = stream.filter(p -> p.getFileName().toString().endsWith("Example.java")).count();
            assertThat(remaining).as("仍在用的查询条件类应当还在（证明扫描路径有效）").isGreaterThan(0);
        }
    }

    /** 测试的工作目录是模块目录（mall-admin），往上找到同时有 mall-mbg 和 mall-admin 的那一层。 */
    private static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            if (Files.isDirectory(p.resolve("mall-mbg")) && Files.isDirectory(p.resolve("mall-admin"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException("找不到仓库根（从 " + Paths.get("").toAbsolutePath() + " 往上找 mall-mbg 与 mall-admin）");
    }
}
