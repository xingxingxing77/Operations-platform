package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 会员 AI 跨会话偏好的读写口（§3.4 记忆接缝 · D43 第 5 条）。
 *
 * <p>为什么手写而不是 MBG：`ums_member_ai_preference` 是后加的表（`docs/database/schema-changes.md` 第 9 行，
 * dev 库 09-29 17:3x 执行 ⇒ D71），`mall-mbg` 生成时它不存在。
 *
 * <p>🔴 **一人一行、永不物理删**：`uk_member_id` 唯一键 + `delete_status` 软删位 ——
 * 会员自助清除走 UPDATE（`delete_status=1` + `preferences=NULL`），不是 DELETE。
 * 这样"清除过"这件事本身留在库里（可审计），而"有效偏好"只看 `delete_status=0` 那一侧。
 */
public interface MemberAiPreferenceDao {

    /** 读有效偏好（`delete_status=0`）。没有行 / 已清除 ⇒ 回 null。 */
    String selectPreferences(@Param("memberId") Long memberId);

    /**
     * 写偏好。`uk_member_id` 撞上就覆盖，并把 `delete_status` 复位成 0
     * —— 会员清除之后再产生新偏好，应当重新变成有效，而不是永远读不到。
     */
    int upsertPreferences(@Param("memberId") Long memberId, @Param("preferences") String preferencesJson);

    /** 会员自助清除：置空 + 软删位 + 时间戳。⛔ 不是物理删除。 */
    int clearPreferences(@Param("memberId") Long memberId);
}
