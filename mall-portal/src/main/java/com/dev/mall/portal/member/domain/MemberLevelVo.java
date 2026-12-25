package com.dev.mall.portal.member.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 会员等级视图：当前会员的等级信息、下一档目标与六项会员权益。
 *
 * <p>为什么要单独一个视图：portal 侧只拿得到 {@code ums_member.member_level_id} 这个裸 id，
 * 等级名、成长值门槛与六项权益的读取接口原本只在后台 {@code UmsMemberLevelController}（需要后台登录态），
 * C 端会员中心整块界面没有数据源。
 *
 * <p>取值约定：{@code nextLevel}/{@code nextLevelGrowthPoint} 取「成长值严格大于当前会员成长值的最小那一档」，
 * 已到顶时为 {@code null}（前端据此显示"已是最高等级"，不要用 0 或空字符串冒充还有下一档）。
 * 六个 {@code priviledge*} 字段是数据库 {@code 0/1} 转成的布尔值，不是这里新造的语义。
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
