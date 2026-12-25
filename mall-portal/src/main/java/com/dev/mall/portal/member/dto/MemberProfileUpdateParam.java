package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 会员资料编辑入参。
 *
 * <p>白名单只有这七个字段，全部可选（不传 = 不改）。身份与权益列<b>压根没有 setter</b>：
 * {@code username}/{@code phone}/{@code password}/{@code status}/{@code memberLevelId}/
 * {@code integration}/{@code growth}/{@code luckeyCount}/{@code sourceType} ——
 * 多传的字段会被 Jackson 丢掉（`FAIL_ON_UNKNOWN_PROPERTIES` 默认关），而不是"照改"，
 * 这个白名单形状由 {@code MemberProfileUpdateIT} 的越权用例覆盖。
 *
 * <p>与改密口（{@code MemberPasswordUpdateParam}）同一套纪律：被改的账号只从登录会话取，
 * 入参里<b>没有</b> {@code memberId}；长度上限来自 {@code ums_member} 列宽 ——
 * 库的 {@code sql_mode} 带 {@code STRICT_TRANS_TABLES}，超长不是静默截断而是抛错，
 * 服务端必须在写之前自己判并给一句人话。
 */
@Schema(description = "会员资料编辑入参（只允许这七个字段）")
public class MemberProfileUpdateParam {

    @Schema(description = "昵称，≤64")
    private String nickname;

    @Schema(description = "头像对象 key（必须是本账号上传出来的 member/<id>/…，不收外链）")
    private String icon;

    @Schema(description = "性别：0 未知 / 1 男 / 2 女")
    private Integer gender;

    @Schema(description = "生日，严格 yyyy-MM-dd，不许晚于今天")
    private String birthday;

    @Schema(description = "所在城市，≤64")
    private String city;

    @Schema(description = "职业，≤100")
    private String job;

    @Schema(description = "个性签名，≤200")
    private String personalizedSignature;

    public String getNickname() {
        return nickname;
    }

    public void setNickname(String nickname) {
        this.nickname = nickname;
    }

    public String getIcon() {
        return icon;
    }

    public void setIcon(String icon) {
        this.icon = icon;
    }

    public Integer getGender() {
        return gender;
    }

    public void setGender(Integer gender) {
        this.gender = gender;
    }

    public String getBirthday() {
        return birthday;
    }

    public void setBirthday(String birthday) {
        this.birthday = birthday;
    }

    public String getCity() {
        return city;
    }

    public void setCity(String city) {
        this.city = city;
    }

    public String getJob() {
        return job;
    }

    public void setJob(String job) {
        this.job = job;
    }

    public String getPersonalizedSignature() {
        return personalizedSignature;
    }

    public void setPersonalizedSignature(String personalizedSignature) {
        this.personalizedSignature = personalizedSignature;
    }
}
