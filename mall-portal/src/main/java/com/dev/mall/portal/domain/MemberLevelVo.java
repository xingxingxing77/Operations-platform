package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 会员等级与权益读取口（批30 N-1，契约 {@code mall-agent-web/plan/pc/PC-01}）。
 *
 * <p>🔴 为什么要这条口：portal 侧只有 {@code ums_member.member_level_id} 这个裸 id，
 * 等级名/成长值上限/六项权益的读取口在后台 {@code UmsMemberLevelController}（要后台登录态）⇒
 * C 端会员中心整块 UI 没有数据源。
 *
 * <p>⚠️ 口径（不是"估的"）：
 * {@code nextLevel}/{@code nextLevelGrowthPoint} 取的是「{@code growth_point} 严格大于当前会员成长值的最小那一档」；
 * 已经到顶时为 {@code null}（前端显示"已是最高等级"，不许显示 0 或空字符串冒充有一档）。
 * 六个 {@code priviledge*} 是库里 {@code 0/1} 转成的布尔，不是本口新造的语义。
 */
@Data
@Schema(title = "MemberLevelVo", description = "当前会员等级 + 下一级 + 六项权益")
public class MemberLevelVo {

    @Schema(title = "当前等级 id")
    private Long levelId;

    @Schema(title = "当前等级名，如 金牌会员")
    private String levelName;

    @Schema(title = "当前会员成长值")
    private Integer growth;

    @Schema(title = "本档升级门槛（当前等级的 growth_point）")
    private Integer levelGrowthPoint;

    @Schema(title = "下一档等级名；已到顶为 null")
    private String nextLevelName;

    @Schema(title = "下一档门槛；已到顶为 null")
    private Integer nextLevelGrowthPoint;

    @Schema(title = "距下一档还差多少成长值；已到顶为 null")
    private Integer growthToNext;

    @Schema(title = "是否享免费运费额度")
    private Boolean priviledgeFreeFreight;

    @Schema(title = "免费运费额度（元）")
    private java.math.BigDecimal freeFreightPoint;

    @Schema(title = "是否享签到送成长值")
    private Boolean priviledgeSignIn;

    @Schema(title = "是否享评价送成长值")
    private Boolean priviledgeComment;

    @Schema(title = "评价送成长值数")
    private Integer commentGrowthPoint;

    @Schema(title = "是否享会员价")
    private Boolean priviledgeMemberPrice;

    @Schema(title = "是否享促销专享")
    private Boolean priviledgePromotion;

    @Schema(title = "是否享生日礼包")
    private Boolean priviledgeBirthday;
}
