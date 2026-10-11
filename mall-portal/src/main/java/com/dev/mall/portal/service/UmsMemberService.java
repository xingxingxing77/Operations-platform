package com.dev.mall.portal.service;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dto.MemberCancelParam;
import com.dev.mall.portal.dto.MemberPasswordResetConfirmParam;
import com.dev.mall.portal.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.dto.MemberProfileUpdateParam;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会员管理Service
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
     * 生成 6 位验证码、<b>按场景存摘要</b>后<b>交给短信通道投递</b>（批29 第二步带 scene；第三步接上通道）。
     *
     * <p>🔴 返回值不再是明文码（改成 void）是本批刻意破的一次形状：改前控制器拿着明文码去回显，
     * 那颗雷（{@code mall.member.auth-code-echo}）就是被这个返回值喂出来的。凭据只许进通道，不许回 caller。
     *
     * @param scene {@code register} | {@code pwd-reset}；null/空按 {@code register}（H5 现在不传，必须照旧能跑）
     */
    void sendAuthCode(String telephone, String scene);

    /**
     * 已登录改密（批29 甲组 C-1）。被改账号**只从会话取**，入参里没有手机号可自报。
     * 成功会作废该会员的登录会话（{@code keepCurrentSession=true} 时保留当前设备）。
     */
    @Transactional
    void updatePassword(MemberPasswordUpdateParam param);

    /**
     * 找回密码第一步（批29 第三步 C-2）：产一枚 256bit 一次性 token、只存摘要、交通道投递。
     *
     * <p>🔴 <b>手机号存不存在都正常返回</b>，不抛异常也不区分文案（06 §5 / 判据 J3）：
     * 「该账号不存在」这句话本身就是账号枚举器。差异只进内部日志。
     *
     * @param clientIp 仅用于弱绑定审计（落库前已取摘要，明文 IP 不进 Redis）
     */
    void requestPasswordReset(String telephone, String clientIp);

    /**
     * 找回密码第二步（批29 第三步 C-3）：消费 token → 改密 → 全端登出 → 清在途凭据。
     * 失败原因（号不存在 / token 不对 / 已过期）在响应层面<b>合一成一句</b>，内部日志仍分得清。
     */
    @Transactional
    void confirmPasswordReset(MemberPasswordResetConfirmParam param, String clientIp);

    /**
     * 给回显用的当前会员信息（批30 N-8）：与 {@link #getCurrentMember()} 同形状，但**不含密码散列**。
     */
    UmsMember getCurrentMemberForDisplay();

    /**
     * 会员资料编辑（前端仓 `E:\java-agent\mall-agent-web\plan\04` 的 <b>P-20</b>，09-28 批54）。
     *
     * <p>🔴 只认 {@code MemberProfileUpdateParam} 那七个字段；身份与权益列（{@code username}/{@code phone}/
     * {@code password}/{@code status}/{@code memberLevelId}/{@code integration}/{@code growth}/{@code sourceType}）
     * <b>没有入参位置</b>，被改账号也只从会话取（入参里不许有 {@code memberId}）。
     */
    void updateProfile(MemberProfileUpdateParam param);

    /**
     * 会员自助注销（产品卡 <b>P-35</b>）。已登录 + 口令再校验 + 显式确认，成功会作废该会员全部会话。
     *
     * <p>口径（用户已拍）：订单与订单项<b>保留不删</b>（财务/售后凭据），仅把会员侧收件人信息脱敏；
     * 购物车项/收货地址/商品收藏/浏览历史/优惠券领取记录<b>随号删除</b>；删券历史时回退券名额；
     * 会员行<b>软删</b>（{@code status} 置禁用）并匿名化 PII。🔴 被注销账号只从会话取，入参里没有 memberId。
     */
    @Transactional
    void cancelMember(MemberCancelParam param);

    /**
     * 当前会员的等级与权益（批30 N-1）。身份只从会话取，入参里没有 memberId 可自报。
     *
     * <p>「下一档」的口径写死在这里，别让前端猜：取严格高于 {@code max(本档门槛, 我的成长值)} 的最小一档；
     * 已到顶回 {@code null}（不是 0 —— 0 会被渲染成"再涨 0 点就升级"）。
     */
    com.dev.mall.portal.domain.MemberLevelVo getCurrentLevel();

    /**
     * 获取当前登录会员
     */
    UmsMember getCurrentMember();

    /**
     * 根据会员id修改会员积分
     */
    void updateIntegration(Long id,Integer integration);

    /**
     * P-23（2026-09-30 批79）：**赚**的那一侧 —— 一次事务里同时加积分与成长值。
     *
     * <p>🔴 幂等不在这一层：唯一闸门是 {@code paySuccess} 的 {@code paymentIdempotentGuard}
     * （只有把订单从「待付款」改成「已支付」的那一次调用能通过）。
     */
    void addIntegrationAndGrowth(Long id, Integer integrationDelta, Integer growthDelta);

    /**
     * D95 第二半 · **退款成功时的同笔冲销**：把本单当初入账的积分/成长值扣回。
     *
     * @param integration 本单当初入账的**积分（正数）** —— 方法内部取负扣回，⛔ 调用方别自己传负
     * @param growth      同上（成长值）
     *                    <p>🔴 语义 = {@link #addIntegrationAndGrowth} 的负数调用（**同一入口、同一口径**），
     *                    ⛔ 不是第二套加账路径；等级那条只在成长值**增加**时才动（只升不降）⇒ 冲销不会降档。
     *                    <p>⚠️ **允许冲成负数**（2026-10-11 代定待认可）：截零会让「赚分→花分→退款」变成净赚。</p>
     */
    void reverseIntegrationAndGrowth(Long id, Integer integration, Integer growth);

    /**
     * P-23：评价得成长值，受 {@code ums_member_level.priviledge_comment} 门控；
     * 同一评价的幂等由 {@code pms_comment} 的 order_item_id 唯一键给（重放会 DuplicateKey 整事务回滚）。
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
