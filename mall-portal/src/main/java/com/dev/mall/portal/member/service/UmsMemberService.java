package com.dev.mall.portal.member.service;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.member.dto.MemberCancelParam;
import com.dev.mall.portal.member.dto.MemberPasswordResetConfirmParam;
import com.dev.mall.portal.member.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.member.dto.MemberProfileUpdateParam;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会员服务契约：注册登录、验证码、密码找回与修改、资料编辑、自助注销、积分与成长值。
 * 涉及"操作哪个会员"的方法，身份一律由调用方从登录会话取得后传入，不提供可自报的 memberId。
 */
public interface UmsMemberService {
    /**
     * 根据用户名获取会员
     */
    UmsMember getByUsername(String username);

    /**
     * 根据会员编号获取会员
     */
    UmsMember getById(Long id);

    /**
     * 用户注册
     */
    @Transactional
    void register(String username, String password, String telephone, String authCode);

    /**
     * 生成 6 位验证码，按场景存摘要后交给短信通道投递。
     *
     * <p>刻意不返回明文验证码（返回 void）：早期版本由控制器拿着明文码回显在 HTTP 响应里，
     * 等于把凭据印进响应体。验证码只许进投递通道，不回调用方。
     *
     * @param scene {@code register} | {@code pwd-reset}；null/空按 {@code register}（H5 端不传该参数，需保持兼容）
     */
    void sendAuthCode(String telephone, String scene);

    /**
     * 已登录修改密码。被改账号只从会话取，入参里没有手机号等可自报字段。
     * 成功会作废该会员的登录会话（{@code keepCurrentSession=true} 时保留当前设备）。
     */
    @Transactional
    void updatePassword(MemberPasswordUpdateParam param);

    /**
     * 找回密码第一步：生成一次性 token、只存摘要、交给投递通道发送。
     *
     * <p>手机号存不存在都正常返回，不抛异常也不区分文案：
     * 「该账号不存在」这句话本身就是账号枚举器。差异只进内部日志。
     *
     * @param clientIp 仅用于弱绑定审计（入库前已取摘要，明文 IP 不进 Redis）
     */
    void requestPasswordReset(String telephone, String clientIp);

    /**
     * 找回密码第二步：校验并消费 token → 改密 → 全端登出 → 清理在途凭据。
     * 失败原因（账号不存在 / token 不对 / 已过期）在响应层面合并成同一句，内部日志仍分得清。
     */
    @Transactional
    void confirmPasswordReset(MemberPasswordResetConfirmParam param, String clientIp);

    /**
     * 给回显用的当前会员信息：与 {@link #getCurrentMember()} 同形状，但不含密码散列。
     */
    UmsMember getCurrentMemberForDisplay();

    /**
     * 会员资料编辑。只认 {@code MemberProfileUpdateParam} 中的七个字段；身份与权益列（{@code username}/{@code phone}/
     * {@code password}/{@code status}/{@code memberLevelId}/{@code integration}/{@code growth}/{@code sourceType}）
     * 不在入参范围内，被改账号也只从会话取（入参里没有 {@code memberId}）。
     */
    void updateProfile(MemberProfileUpdateParam param);

    /**
     * 会员自助注销。已登录 + 口令再校验 + 显式确认，成功会作废该会员全部会话。
     *
     * <p>数据处置：订单与订单项保留不删（财务/售后凭据），仅把会员侧收件人信息脱敏；
     * 购物车项/收货地址/商品收藏/浏览历史/优惠券领取记录随号删除；删券领取历史时回退券名额；
     * 会员行软删（{@code status} 置禁用）并匿名化个人身份信息。被注销账号只从会话取，入参里没有 memberId。
     */
    @Transactional
    void cancelMember(MemberCancelParam param);

    /**
     * 当前会员的等级与权益。身份只从会话取，入参里没有 memberId。
     *
     * <p>"下一档"的计算规则写死在这里，不让前端自己猜：取严格高于 {@code max(本档门槛, 当前成长值)} 的最小一档；
     * 已到顶返回 {@code null}（不能返回 0 —— 0 会被前端渲染成"再涨 0 点就升级"）。
     */
    com.dev.mall.portal.member.domain.MemberLevelVo getCurrentLevel();

    /**
     * 获取当前登录会员
     */
    UmsMember getCurrentMember();

    /**
     * 根据会员id修改会员积分
     */
    void updateIntegration(Long id,Integer integration);

    /**
     * 奖励入账：一次事务里同时加积分与成长值，并同笔落一行积分明细（P4-2b）。
     *
     * <p>幂等不在这一层保证：唯一闸门是支付成功回调的幂等守卫
     * （只有把订单从「待付款」改成「已支付」的那一次调用能通过）。
     *
     * <p>明细为旁路口径：余额更新成功后落 {@code ums_integration_change_history} 一行，
     * 写失败只记 WARN 不抛（保住「积分副作用不抛异常」的既有契约），缺口由 D5 检测规则与日志可见。
     * 积分增量为 0（纯成长值变动，如评价奖励）不记行。
     *
     * @param sourceType 积分来源（{@link com.dev.mall.portal.shared.constant.IntegrationChangeSource} 常量）
     * @param operateNote 业务上下文（订单号/售后单号等），落 operate_note 列
     */
    void addIntegrationAndGrowth(Long id, Integer integrationDelta, Integer growthDelta,
                                 int sourceType, String operateNote);

    /**
     * 退款成功时的同笔冲销：把本单当初入账的积分/成长值扣回，并同笔落一行负向明细（P4-2b）。
     *
     * <p>语义等价于 {@link #addIntegrationAndGrowth} 的负数调用（同一入口），不是第二套加账路径；
     * 等级只在成长值增加时才重算（只升不降），冲销不会降档。允许冲成负数：
     * 若截到 0，「赚分→花分→退款」会变成净赚。明细口径与入账一致（旁路，失败不抛）。
     *
     * @param integration 本单当初入账的积分（正数），方法内部取负扣回，调用方不要自己传负数
     * @param growth      同上（成长值）
     * @param sourceType  积分来源（应为 {@link com.dev.mall.portal.shared.constant.IntegrationChangeSource#REFUND_REVERSAL}）
     * @param operateNote 业务上下文（售后单号/订单号），落 operate_note 列
     */
    void reverseIntegrationAndGrowth(Long id, Integer integration, Integer growth,
                                     int sourceType, String operateNote);

    /**
     * 评价得成长值，受 {@code ums_member_level.priviledge_comment} 特权门控；
     * 同一评价的幂等由 {@code pms_comment} 的 order_item_id 唯一键保证
     * （重放会抛 DuplicateKey 且整个事务回滚）。
     *
     * @return 实际入账的成长值（0 = 该会员等级不享此特权 / 会员或等级不存在）
     */
    int rewardGrowthForComment(Long memberId);

    /**
     * 登录后获取token
     */
    SaTokenInfo login(String username, String password);

    /**
     * 登出功能
     */
    void logout();
}
