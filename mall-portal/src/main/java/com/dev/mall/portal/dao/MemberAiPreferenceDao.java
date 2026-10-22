package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 会员 AI 跨会话偏好的读写口，对应表 {@code ums_member_ai_preference}。
 *
 * <p>手写 SQL 而不是用 mall-mbg 生成：这张表是后加的，mall-mbg 生成代码时它还不存在。
 *
 * <p>一人一行、永不物理删：靠 {@code uk_member_id} 唯一键 + {@code delete_status} 软删位实现。
 * 会员自助清除走 UPDATE（{@code delete_status=1} 且 {@code preferences=NULL}），不是 DELETE，
 * 这样"清除过"这件事本身留在库里（可审计），而有效偏好只看 {@code delete_status=0} 那一侧。
 */
public interface MemberAiPreferenceDao {

    /** 读有效偏好（{@code delete_status=0}）。没有记录或已清除时返回 null。 */
    String selectPreferences(@Param("memberId") Long memberId);

    /**
     * 写偏好。{@code uk_member_id} 唯一键冲突时覆盖旧值，并把 {@code delete_status} 复位成 0
     * —— 会员清除之后再产生新偏好，应当重新变成有效，而不是永远读不到。
     */
    int upsertPreferences(@Param("memberId") Long memberId, @Param("preferences") String preferencesJson);

    /** 会员自助清除：置空偏好 + 置软删位 + 记时间戳。是 UPDATE，不做物理删除。 */
    int clearPreferences(@Param("memberId") Long memberId);
}
