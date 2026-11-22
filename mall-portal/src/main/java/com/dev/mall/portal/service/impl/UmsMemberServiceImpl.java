package com.dev.mall.portal.service.impl;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.mapper.UmsMemberReceiveAddressMapper;
import com.dev.mall.model.OmsCartItemExample;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.SmsCouponHistory;
import com.dev.mall.model.SmsCouponHistoryExample;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberExample;
import com.dev.mall.model.UmsMemberLevel;
import com.dev.mall.model.UmsMemberLevelExample;
import com.dev.mall.model.UmsMemberReceiveAddressExample;
import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.dao.PortalCouponDao;
import com.dev.mall.portal.dao.UmsMemberDao;
import com.dev.mall.portal.constant.IntegrationChangeSource;
import com.dev.mall.portal.dto.MemberCancelParam;
import com.dev.mall.portal.dto.MemberPasswordResetConfirmParam;
import com.dev.mall.portal.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.dto.MemberProfileUpdateParam;
import com.dev.mall.portal.domain.MemberLevelVo;
import com.dev.mall.portal.repository.MemberProductCollectionRepository;
import com.dev.mall.portal.repository.MemberReadHistoryRepository;
import com.dev.mall.portal.service.MemberSessionRevoker;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.service.sms.SmsChannel;
import com.dev.mall.portal.util.MemberMediaKeys;
import com.dev.mall.portal.util.AuthCodeDigest;
import com.dev.mall.portal.util.ResetTokenDigest;
import com.dev.mall.portal.util.StpMemberUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 会员服务的核心实现：注册、登录与登出、验证码、密码修改与找回、资料维护、等级与成长值、积分入账、账号注销。
 *
 * <p>所有写操作的身份都取自登录会话，接口入参中没有可自报的会员 ID；密码只以 BCrypt 散列保存，
 * 相关写入完成后立即失效 {@link UmsMemberCacheService} 中的会员缓存。
 *
 * <p>账号安全相关的路径（验证码、找回凭据、改密、注销）统一使用固定失败文案，
 * 避免通过响应差异枚举手机号或用户名。
 */
@Service
public class UmsMemberServiceImpl implements UmsMemberService {
    private static final Logger LOGGER = LoggerFactory.getLogger(UmsMemberServiceImpl.class);
    /** 验证码是纯数字，必须用安全随机数：普通 Random 的输出序列可从少量样本推测 */
    private static final SecureRandom AUTH_CODE_RANDOM = new SecureRandom();
    /** 找回凭据的随机字节数（256 位），不可枚举，因此不依赖限制试错次数来兜底 */
    private static final int RESET_TOKEN_BYTES = 32;
    private static final String AUTH_CODE_COUNTER_INTERVAL = "sendInterval";
    private static final String AUTH_CODE_COUNTER_DAILY = "sendDaily";
    private static final String AUTH_CODE_COUNTER_FAIL = "verifyFail";
    /** 找回凭据的试错计数独立统计，不与 6 位验证码的失败计数共用，试错不会消耗验证码配额 */
    private static final String AUTH_CODE_COUNTER_TOKEN_FAIL = "resetTokenFail";
    /** 每日发送配额按滚动 24 小时计算（从当天第一次发送起算），不是自然日 */
    private static final long AUTH_CODE_DAILY_WINDOW_SECONDS = 24 * 60 * 60L;
    /** 手机号必须是 11 位数字：同一份校验也负责清洗拼进 Redis 键的手机号 */
    private static final Pattern TELEPHONE = Pattern.compile("\\d{11}");
    /** 资料编辑各字段的最大长度，与数据库列宽一致：昵称、城市 64，职业 100，个性签名 200，头像地址 500 */
    private static final int NICKNAME_MAX = 64;
    private static final int CITY_MAX = 64;
    private static final int JOB_MAX = 100;
    private static final int SIGNATURE_MAX = 200;
    private static final int ICON_MAX = 500;
    private static final DateTimeFormatter BIRTHDAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    /**
     * 找回密码的统一失败文案：手机号不存在、凭据错误、凭据过期、凭据与手机号不匹配都返回这一句。
     * 任何区分原因的文案都会变成枚举账号的入口。
     */
    private static final String RESET_FAILURE_MESSAGE = "重置凭据无效或已过期，请重新申请";
    @Autowired
    private UmsMemberMapper memberMapper;
    @Autowired
    private UmsMemberDao umsMemberDao;
    @Autowired
    private UmsMemberLevelMapper memberLevelMapper;
    @Autowired
    private UmsMemberCacheService memberCacheService;
    /** 短信发送通道，决定验证码与找回凭据如何投递 */
    @Autowired
    private SmsChannel smsChannel;

    // ===== 会员自助注销所需的协作方 =====
    /** 订单：保留不删，只脱敏收件人信息 */
    @Autowired
    private OmsOrderMapper orderMapper;
    /** 订单项：保留不删也不修改，其中不含个人信息；注册此依赖便于确认注销不会触碰订单项 */
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    /** 购物车项：随账号删除 */
    @Autowired
    private OmsCartItemMapper cartItemMapper;
    /** 收货地址：随账号删除 */
    @Autowired
    private UmsMemberReceiveAddressMapper memberReceiveAddressMapper;
    /** 优惠券领取记录：随账号删除，删除前先回退已领数量 */
    @Autowired
    private SmsCouponHistoryMapper couponHistoryMapper;
    /** 回退优惠券已领数量，使用带条件的 UPDATE，数量不会减成负数 */
    @Autowired
    private PortalCouponDao portalCouponDao;
    /** 商品收藏（MongoDB）：随账号删除 */
    @Autowired
    private MemberProductCollectionRepository productCollectionRepository;
    /** 浏览历史（MongoDB）：随账号删除 */
    @Autowired
    private MemberReadHistoryRepository readHistoryRepository;
    /** 会话作废接口：把 sa-token 的静态调用收成可注入依赖，便于测试替换，生产语义不变 */
    @Autowired
    private MemberSessionRevoker sessionRevoker;

    /** 注销后用户名改写成 {@code deleted_<id>}：唯一索引仍然满足，原用户名不再可用于登录 */
    private static final String CANCELLED_USERNAME_PREFIX = "deleted_";
    /** 注销后昵称的占位值 */
    private static final String CANCELLED_NICKNAME = "已注销";
    /** 注销后订单收件人姓名、电话、地址的占位值 */
    private static final String ORDER_MASK_NAME = "已注销";
    private static final String ORDER_MASK_PHONE = "00000000000";
    private static final String ORDER_MASK_ADDRESS = "已注销";
    /**
     * 注销时写入 {@code ums_member.status} 的值。
     *
     * <p>该表没有独立的删除标记列，软删除只能落在 {@code status} 上。列语义与 {@code login()} 的校验
     * 都以 1 表示启用，因此表示禁用要写 0；这里按「禁用」的意图取值，而不是按字面写 1。
     */
    private static final int CANCELLED_STATUS_DISABLED = 0;
    @Value("${redis.key.authCode}")
    private String REDIS_KEY_PREFIX_AUTH_CODE;
    @Value("${redis.expire.authCode}")
    private Long AUTH_CODE_EXPIRE_SECONDS;
    @Value("${mall.member.auth-code-send-interval-seconds:60}")
    private long authCodeSendIntervalSeconds;
    @Value("${mall.member.auth-code-daily-limit:10}")
    private int authCodeDailyLimit;
    @Value("${mall.member.auth-code-max-verify-fail:5}")
    private int authCodeMaxVerifyFail;
    /** 找回凭据的有效期，上限为 15 分钟 */
    @Value("${mall.member.reset-token-ttl-seconds:900}")
    private long resetTokenTtlSeconds;

    @Override
    public UmsMember getByUsername(String username) {
        UmsMemberExample example = new UmsMemberExample();
        example.createCriteria().andUsernameEqualTo(username);
        List<UmsMember> memberList = memberMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(memberList)) {
            return memberList.get(0);
        }
        return null;
    }

    @Override
    public UmsMember getById(Long id) {
        return memberMapper.selectByPrimaryKey(id);
    }

    @Override
    public void register(String username, String password, String telephone, String authCode) {
        // 注册场景校验验证码；前端请求 /sso/getAuthCode 不传 scene 时也落在该场景
        if(!verifyAuthCode(authCode,telephone,AuthCodeScene.REGISTER)){
            Asserts.fail("验证码错误");
        }
        // 用户名与手机号任一已存在即视为重复注册
        UmsMemberExample example = new UmsMemberExample();
        example.createCriteria().andUsernameEqualTo(username);
        example.or(example.createCriteria().andPhoneEqualTo(telephone));
        List<UmsMember> umsMembers = memberMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(umsMembers)) {
            Asserts.fail("该用户已经存在");
        }
        // 新会员默认启用，密码只保存散列
        UmsMember umsMember = new UmsMember();
        umsMember.setUsername(username);
        umsMember.setPhone(telephone);
        umsMember.setPassword(BCrypt.hashpw(password));
        umsMember.setCreateTime(new Date());
        umsMember.setStatus(1);
        // 落到默认会员等级（default_status = 1 的那一档）
        UmsMemberLevelExample levelExample = new UmsMemberLevelExample();
        levelExample.createCriteria().andDefaultStatusEqualTo(1);
        List<UmsMemberLevel> memberLevelList = memberLevelMapper.selectByExample(levelExample);
        if (!CollectionUtils.isEmpty(memberLevelList)) {
            umsMember.setMemberLevelId(memberLevelList.get(0).getId());
        }
        memberMapper.insert(umsMember);
        umsMember.setPassword(null);
    }

    @Override
    public void sendAuthCode(String telephone, String scene) {
        String codeScene = requireTelephoneAndScene(telephone, scene);
        // 先确认短信通道可用再计数：否则通道未配置时，用户每点一次都会白耗当天 10 次发码额度
        smsChannel.ensureUsable();
        // 先校验最小发送间隔：计数自增后不为 1 说明间隔窗口内已经发过
        long intervalCount = memberCacheService.incrAuthCodeCounter(telephone, codeScene,
                AUTH_CODE_COUNTER_INTERVAL, authCodeSendIntervalSeconds);
        if (intervalCount > 1) {
            Asserts.fail("验证码发送过于频繁，请稍后再试");
        }
        long dailyCount = memberCacheService.incrAuthCodeCounter(telephone, codeScene,
                AUTH_CODE_COUNTER_DAILY, AUTH_CODE_DAILY_WINDOW_SECONDS);
        if (dailyCount > authCodeDailyLimit) {
            Asserts.fail("该手机号获取验证码已达当日上限");
        }
        StringBuilder sb = new StringBuilder();
        for(int i=0;i<6;i++){
            sb.append(AUTH_CODE_RANDOM.nextInt(10));
        }
        String plainCode = sb.toString();
        // 只存摘要不存明文：能读到 Redis 的位置（日志、监控、只读从库）都不应拿到可用的验证码
        memberCacheService.setAuthCode(telephone, codeScene, AuthCodeDigest.of(plainCode, telephone, codeScene));
        // 明文验证码只交给短信通道（开发环境由 LoggingSmsChannel 打印日志），不返回给调用方，
        // 避免明文经接口回显
        smsChannel.send(telephone, codeScene, plainCode);
    }

    @Override
    public void requestPasswordReset(String telephone, String clientIp) {
        requireTelephone(telephone);
        // 短信通道不可用时直接失败：不发码、不生成凭据、不消耗配额，也不伪装成功
        smsChannel.ensureUsable();
        long intervalCount = memberCacheService.incrAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET,
                AUTH_CODE_COUNTER_INTERVAL, authCodeSendIntervalSeconds);
        if (intervalCount > 1) {
            Asserts.fail("找回请求过于频繁，请稍后再试");
        }
        long dailyCount = memberCacheService.incrAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET,
                AUTH_CODE_COUNTER_DAILY, AUTH_CODE_DAILY_WINDOW_SECONDS);
        if (dailyCount > authCodeDailyLimit) {
            Asserts.fail("该手机号今日找回次数已达上限");
        }
        UmsMember member = getByTelephone(telephone);
        if (member == null) {
            // 防枚举：手机号未注册同样返回成功，原因只写内部日志，不体现在响应中
            LOGGER.warn("event=member_password_reset_requested result=no_such_member telephone_suffix={}",
                    telephone.substring(telephone.length() - 4));
            return;
        }
        byte[] tokenBytes = new byte[RESET_TOKEN_BYTES];
        AUTH_CODE_RANDOM.nextBytes(tokenBytes);
        // base64url 无填充：256bit ⇒ 43 个字符，能安全放进链接与短信正文，不会被 URL 编码改掉
        String plainToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        String ipHash = ResetTokenDigest.ofClientIp(clientIp);
        // 同一手机号同时只有一枚有效凭据：键按手机号派生，重新申请会覆盖旧的
        memberCacheService.setResetToken(telephone,
                ResetTokenDigest.ofToken(plainToken) + "|" + member.getId() + "|" + ipHash, resetTokenTtlSeconds);
        smsChannel.send(telephone, AuthCodeScene.PWD_RESET, plainToken);
        LOGGER.info("event=member_password_reset_requested result=issued member_id={} scene=B token_ttl_seconds={}",
                member.getId(), resetTokenTtlSeconds);
    }

    @Override
    public void confirmPasswordReset(MemberPasswordResetConfirmParam param, String clientIp) {
        String telephone = param == null ? null : param.getTelephone();
        String plainToken = param == null ? null : param.getResetToken();
        String newPassword = param == null ? null : param.getNewPassword();
        requireTelephone(telephone);
        if (StrUtil.isEmpty(plainToken) || StrUtil.isEmpty(newPassword)) {
            Asserts.fail(RESET_FAILURE_MESSAGE);
        }
        String consumed = memberCacheService.consumeResetToken(telephone, ResetTokenDigest.ofToken(plainToken));
        if (consumed == null) {
            long failCount = memberCacheService.incrAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET,
                    AUTH_CODE_COUNTER_TOKEN_FAIL, AUTH_CODE_EXPIRE_SECONDS);
            if (failCount >= authCodeMaxVerifyFail) {
                // 达到上限即作废在途凭据并清零计数，下次申请会得到全新的一枚
                memberCacheService.delResetToken(telephone);
                memberCacheService.delAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET, AUTH_CODE_COUNTER_TOKEN_FAIL);
                LOGGER.warn("event=member_password_reset_confirm result=token_invalidated_after_fail_caps telephone_suffix={}",
                        telephone.substring(telephone.length() - 4));
            }
            Asserts.fail(RESET_FAILURE_MESSAGE);
        }
        // 值形如 `<64 位摘要>|<memberId>|<ipHash>`；消费时已在 Redis 侧原子删除，因此摘要段已被切掉，
        // 这里只剩两部分：parts[0] 是 memberId，parts[1] 是签发时的 IP 摘要
        String[] parts = consumed.split("\\|");
        boolean shapeOk = parts.length == 2 && parts[0].matches("\\d+");
        UmsMember member = shapeOk ? getById(Long.valueOf(parts[0])) : null;
        if (member == null || !telephone.equals(member.getPhone())) {
            // 凭据指向的账号与提交的手机号不一致（换过绑定的号码或值被篡改），仍返回同一句失败文案
            LOGGER.warn("event=member_password_reset_confirm result=token_account_mismatch telephone_suffix={}",
                    telephone.substring(telephone.length() - 4));
            Asserts.fail(RESET_FAILURE_MESSAGE);
        }
        // IP 变化不拒绝：网关的匿名流量共用一个源 IP，且未配置 trusted-proxies，
        // 按 IP 硬绑定会误挡大量真实用户；这里只记一条警告供事后审计。
        if (!parts[1].equals(ResetTokenDigest.ofClientIp(clientIp))) {
            LOGGER.warn("event=member_password_reset_confirm result=ip_hash_mismatch member_id={} issued_ip_hash={} current_ip_hash={}",
                    member.getId(), parts[1], ResetTokenDigest.ofClientIp(clientIp));
        }
        checkNewPassword(newPassword, null, member);
        UmsMember record = new UmsMember();
        record.setId(member.getId());
        record.setPassword(BCrypt.hashpw(newPassword));
        memberMapper.updateByPrimaryKeySelective(record);
        memberCacheService.delMember(member.getId());
        // 找回方向改密成功后，其它在途凭据（两个场景的 6 位验证码）一并清掉。
        // 这里不再补删一次找回凭据：凭据只由上面那次原子消费删除。
        // 若在此补删，消费逻辑即使只比较不删除，第二次提交同一凭据也会失败，测试就失去意义。
        memberCacheService.delAuthCodeAllScenes(telephone);
        memberCacheService.delAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET, AUTH_CODE_COUNTER_TOKEN_FAIL);
        int revoked = revokeSessions(member.getId(), false);
        LOGGER.info("event=member_password_changed member_id={} scene=B result=success session_revoked={} channel={}",
                member.getId(), revoked, smsChannel.name());
    }

    /** 发码、申请找回、确认找回共用的手机号校验：为空或不是 11 位数字立即拒绝。不做 trim，避免同一号码拼出不同的 Redis 键。 */
    private void requireTelephone(String telephone) {
        if (telephone == null || !TELEPHONE.matcher(telephone).matches()) {
            Asserts.fail("请输入正确的手机号");
        }
    }

    private String requireTelephoneAndScene(String telephone, String scene) {
        if (StrUtil.isEmpty(telephone)) {
            Asserts.fail("请输入手机号");
        }
        return AuthCodeScene.normalize(scene);
    }

    private UmsMember getByTelephone(String telephone) {
        UmsMemberExample example = new UmsMemberExample();
        example.createCriteria().andPhoneEqualTo(telephone);
        List<UmsMember> members = memberMapper.selectByExample(example);
        return CollectionUtils.isEmpty(members) ? null : members.get(0);
    }

    @Override
    public void updatePassword(MemberPasswordUpdateParam param) {
        String oldPassword = param == null ? null : param.getOldPassword();
        String newPassword = param == null ? null : param.getNewPassword();
        if (StrUtil.isEmpty(oldPassword) || StrUtil.isEmpty(newPassword)) {
            Asserts.fail("旧密码与新密码都不能为空");
        }
        // 身份只从会话取：入参里没有手机号或会员 ID，无法操作他人账号
        UmsMember sessionMember = getCurrentMember();
        // 旧密码以数据库中的散列为准，不使用缓存里的会员对象（缓存可能落后）
        UmsMember member = getById(sessionMember.getId());
        if (member == null) {
            Asserts.fail("登录会员不存在，请重新登录");
        }
        if (!BCrypt.checkpw(oldPassword, member.getPassword())) {
            // 失败也记一条审计日志：成功与失败都留痕，便于事后发现撞库尝试
            LOGGER.warn("event=member_password_changed member_id={} scene=A result=old_password_mismatch", member.getId());
            Asserts.fail("旧密码不正确");
        }
        checkNewPassword(newPassword, oldPassword, member);
        // 只更新 password 一列，不整行覆盖，避免顺带改写其它字段
        UmsMember record = new UmsMember();
        record.setId(member.getId());
        record.setPassword(BCrypt.hashpw(newPassword));
        memberMapper.updateByPrimaryKeySelective(record);
        memberCacheService.delMember(member.getId());
        // 改密后，此人手上未使用的验证码与在途的找回凭据都必须立即失效
        if (StrUtil.isNotEmpty(member.getPhone())) {
            memberCacheService.delAuthCodeAllScenes(member.getPhone());
            memberCacheService.delResetToken(member.getPhone());
        }
        int revoked = revokeSessions(member.getId(), Boolean.TRUE.equals(param.getKeepCurrentSession()));
        LOGGER.info("event=member_password_changed member_id={} scene=A result=success session_revoked={}",
                member.getId(), revoked);
    }

    /**
     * 校验新密码强度：至少 8 位、不能是纯数字、不能与旧密码相同，也不能等于或包含用户名/手机号。
     *
     * <p>刻意不接入在线泄露口令库查询：那会引入外部依赖，还要把口令片段发到公网。
     *
     * @param oldPassword 已知旧密码的修改密码流程传旧密码明文，用于「不能与旧密码相同」的比对；
     *                    找回密码流程没有旧密码，传 {@code null}，该条自动不适用
     */
    private void checkNewPassword(String newPassword, String oldPassword, UmsMember member) {
        if (newPassword.length() < 8) {
            Asserts.fail("新密码至少 8 位");
        }
        if (newPassword.chars().allMatch(Character::isDigit)) {
            Asserts.fail("新密码不能是纯数字");
        }
        String username = member.getUsername();
        String phone = member.getPhone();
        // 比的是明文旧密码；`member.getPassword()` 是 BCrypt 散列，拿明文去 equals 它恒为假
        if (newPassword.equals(oldPassword)
                || (StrUtil.isNotEmpty(username) && (newPassword.equals(username) || newPassword.contains(username)))
                || (StrUtil.isNotEmpty(phone) && (newPassword.equals(phone) || newPassword.contains(phone)))) {
            Asserts.fail("新密码不能与旧密码相同，也不能等于或包含用户名/手机号");
        }
    }

    /**
     * 作废该会员的登录会话。改密后不踢掉旧会话，旧令牌在有效期内仍然可用，改密就失去意义。
     *
     * <p>必须显式清会话：登录鉴权使用 {@code StpLogicJwtForSimple}（见 {@link StpMemberUtil}），
     * 签名不参与登录判定，换密钥不会让已签发的令牌失效，唯一有效的动作是删除服务端会话。
     *
     * @param keepCurrentSession 为 true 时保留当前请求使用的令牌，只踢其它设备
     * @return 被作废的会话数量，写入审计日志
     */
    private int revokeSessions(Long memberId, boolean keepCurrentSession) {
        List<String> tokens = sessionRevoker.tokensOf(memberId);
        if (CollectionUtils.isEmpty(tokens)) {
            return 0;
        }
        if (!keepCurrentSession) {
            int count = tokens.size();
            sessionRevoker.revokeAll(memberId);
            return count;
        }
        String current = sessionRevoker.currentToken();
        int count = 0;
        for (String token : tokens) {
            if (token.equals(current)) {
                continue;
            }
            sessionRevoker.revokeByToken(token);
            count++;
        }
        return count;
    }

    @Override
    public UmsMember getCurrentMemberForDisplay() {
        UmsMember member = getCurrentMember();
        // 置 null 而不是新建 VO：序列化配置为 Include.NON_NULL（config/JacksonConfig.java:29），
        // 该字段会整条消失，VO 也不会随实体字段变化而漂移。只修改本次查出的副本，缓存中的对象不受影响。
        member.setPassword(null);
        // 手机号同样只在展示副本上遮住中间四位，不碰缓存、会话与数据库，
        // 注册、找回密码、注销等流程拿到的仍是完整号码。
        // 遮第 4~7 位，11 位手机号返回形如 199****9751，与前端 phoneMask 的展示一致。
        // 空串与 null 原样保留：hutool 的 hide 对空白返回 null，直接调用会把 "" 变成 null，改变序列化结果。
        String phone = member.getPhone();
        if (StrUtil.isNotEmpty(phone)) {
            member.setPhone(StrUtil.hide(phone, 3, 7));
        }
        return member;
    }

    @Override
    public void updateProfile(MemberProfileUpdateParam param) {
        if (param == null) {
            Asserts.fail("没有要修改的资料项");
        }
        // 身份只从会话取：入参里没有会员 ID，被改的始终是当前登录者
        UmsMember session = getCurrentMember();
        UmsMember member = getById(session.getId());
        if (member == null) {
            Asserts.fail("登录会员不存在，请重新登录");
        }
        List<String> fields = new ArrayList<>();
        UmsMember record = new UmsMember();
        record.setId(member.getId());

        if (param.getNickname() != null) {
            String v = param.getNickname().trim();
            if (v.isEmpty()) {
                Asserts.fail("昵称不能为空");
            }
            assertMaxLength("昵称", v, NICKNAME_MAX);
            record.setNickname(v);
            fields.add("nickname");
        }
        if (param.getIcon() != null) {
            String v = param.getIcon().trim();
            // 头像只接受本账号上传产生的对象键，外链、他人的对象键和带查询串的 URL 一律拒绝。
            // 刻意不支持清空头像：传空串会被拒绝而不是清掉，误清后用户无法自行恢复。
            if (!MemberMediaKeys.isOwnedKey(v, member.getId())) {
                Asserts.fail("头像地址不合法：只允许引用本账号上传的图片");
            }
            assertMaxLength("头像地址", v, ICON_MAX);
            record.setIcon(v);
            fields.add("icon");
        }
        if (param.getGender() != null) {
            int g = param.getGender();
            // 取值来自数据库列注释：0 未知、1 男、2 女
            if (g < 0 || g > 2) {
                Asserts.fail("性别只能是 0（未知）、1（男）、2（女）");
            }
            record.setGender(g);
            fields.add("gender");
        }
        if (param.getBirthday() != null) {
            String v = param.getBirthday().trim();
            LocalDate day;
            try {
                day = LocalDate.parse(v, BIRTHDAY_FORMAT);
            } catch (DateTimeParseException e) {
                Asserts.fail("生日格式不对，要 yyyy-MM-dd");
                return;
            }
            if (day.isAfter(LocalDate.now())) {
                Asserts.fail("生日不能晚于今天");
            }
            record.setBirthday(Date.from(day.atStartOfDay(ZoneId.systemDefault()).toInstant()));
            fields.add("birthday");
        }
        if (param.getCity() != null) {
            String v = param.getCity().trim();
            assertMaxLength("所在城市", v, CITY_MAX);
            record.setCity(v);
            fields.add("city");
        }
        if (param.getJob() != null) {
            String v = param.getJob().trim();
            assertMaxLength("职业", v, JOB_MAX);
            record.setJob(v);
            fields.add("job");
        }
        if (param.getPersonalizedSignature() != null) {
            String v = param.getPersonalizedSignature().trim();
            assertMaxLength("个性签名", v, SIGNATURE_MAX);
            record.setPersonalizedSignature(v);
            fields.add("personalizedSignature");
        }

        if (fields.isEmpty()) {
            Asserts.fail("没有要修改的资料项");
        }
        // 只更新传入的列，其余列保持原值；身份与权益字段没有编辑入口
        memberMapper.updateByPrimaryKeySelective(record);
        // 缓存中的会员对象带密码散列，必须失效，否则资料接口会继续返回旧值
        memberCacheService.delMember(member.getId());
        // 审计只记改了哪几个字段名，不记字段值（值属于个人数据）；因此也无需为此新建表
        LOGGER.info("event=member_profile_updated member_id={} fields={}", member.getId(), fields);
    }

    @Override
    public void cancelMember(MemberCancelParam param) {
        // 二次确认：短信通道未配置，改用请求体中的 confirm=true 代替短信验证码
        if (param == null || !Boolean.TRUE.equals(param.getConfirm())) {
            Asserts.fail("请确认注销账号");
        }
        // 必须重新输入密码
        if (StrUtil.isEmpty(param.getPassword())) {
            Asserts.fail("请输入密码以确认注销");
        }
        // 身份只从会话取：入参里没有会员 ID，不能注销他人账号
        UmsMember sessionMember = getCurrentMember();
        UmsMember member = getById(sessionMember.getId());
        if (member == null) {
            Asserts.fail("登录会员不存在，请重新登录");
        }
        Long memberId = member.getId();
        // 再次校验密码（与库中散列比对）。不通过就拒绝，不改动任何数据。
        if (StrUtil.isEmpty(member.getPassword()) || !BCrypt.checkpw(param.getPassword(), member.getPassword())) {
            LOGGER.warn("event=member_cancelled member_id={} result=password_mismatch", memberId);
            Asserts.fail("密码不正确");
        }
        // 1. 删除随账号存在的数据，删优惠券领取记录前先回退已领数量
        purgeMemberOwnedData(memberId);
        // 2. 订单与订单项保留（财务与售后凭据），只脱敏收件人三项与下单用户名，会员 ID 保留
        maskOrderReceiverInfo(member);
        // 3. 会员行改为禁用并匿名化个人信息
        anonymizeAndDisableMember(member);
        // 4. 清缓存并踢掉该会员的全部会话，当前会话也不保留
        memberCacheService.delMember(memberId);
        int revoked = revokeSessions(memberId, false);
        LOGGER.info("event=member_cancelled member_id={} result=success session_revoked={}", memberId, revoked);
    }

    /** 随号删除：购物车项、收货地址、商品收藏、浏览历史、优惠券领取记录（删券历史前回退券名额）。 */
    private void purgeMemberOwnedData(Long memberId) {
        OmsCartItemExample cartExample = new OmsCartItemExample();
        cartExample.createCriteria().andMemberIdEqualTo(memberId);
        cartItemMapper.deleteByExample(cartExample);

        UmsMemberReceiveAddressExample addressExample = new UmsMemberReceiveAddressExample();
        addressExample.createCriteria().andMemberIdEqualTo(memberId);
        memberReceiveAddressMapper.deleteByExample(addressExample);

        // 收藏与浏览历史存在 MongoDB。这里直接使用 repository，不经过 MemberCollectionService / MemberReadHistoryService，
        // 因为那两个服务反向依赖本服务，会形成循环依赖。
        productCollectionRepository.deleteAllByMemberId(memberId);
        readHistoryRepository.deleteAllByMemberId(memberId);

        // 优惠券领取记录：每条先回退 sms_coupon 上对应的已领数量（带条件的 UPDATE，不会减成负数），再整批删除记录
        SmsCouponHistoryExample historyExample = new SmsCouponHistoryExample();
        historyExample.createCriteria().andMemberIdEqualTo(memberId);
        List<SmsCouponHistory> histories = couponHistoryMapper.selectByExample(historyExample);
        if (!CollectionUtils.isEmpty(histories)) {
            for (SmsCouponHistory history : histories) {
                if (history.getCouponId() != null) {
                    portalCouponDao.rollbackCountsOnHistoryDelete(history.getCouponId());
                }
            }
        }
        couponHistoryMapper.deleteByExample(historyExample);
    }

    /**
     * 脱敏该会员的历史订单：收件人姓名、电话、地址改成占位值，下单用户名只留首字符。
     *
     * <p>订单本身保留，会员 ID 不改，因此订单仍可关联到已匿名化的会员行（{@code deleted_<id>}），
     * 只是不再保留可直接当作个人信息读取的登录名。
     */
    private void maskOrderReceiverInfo(UmsMember member) {
        OmsOrder masked = new OmsOrder();
        masked.setReceiverName(ORDER_MASK_NAME);
        masked.setReceiverPhone(ORDER_MASK_PHONE);
        masked.setReceiverDetailAddress(ORDER_MASK_ADDRESS);
        masked.setMemberUsername(maskUsername(member.getUsername()));
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andMemberIdEqualTo(member.getId());
        orderMapper.updateByExampleSelective(masked, example);
    }

    /** 用户名脱敏：保留首字符后接 `***`（alice 变成 a***）；空值返回 `***`，避免 charAt(0) 抛异常。 */
    static String maskUsername(String username) {
        if (username == null || username.isEmpty()) {
            return "***";
        }
        return username.charAt(0) + "***";
    }

    /** 会员行软删 + 匿名化：username 改写、手机号/头像/昵称/签名/密码散列 置空或占位。 */
    private void anonymizeAndDisableMember(UmsMember member) {
        // 用 updateByPrimaryKey 整行更新而不是 selective：phone 必须写成 NULL，而 selective 会跳过 null 列。
        // 实体由 selectByPrimaryKey 读出，其余列原样写回，值不变。
        member.setUsername(CANCELLED_USERNAME_PREFIX + member.getId());
        // 手机号置 NULL（不能置空串）：phone 上有唯一索引，多个空串会撞唯一键，而 NULL 不参与唯一性
        member.setPhone(null);
        member.setIcon(null);
        member.setNickname(CANCELLED_NICKNAME);
        member.setPersonalizedSignature(null);
        // 密码散列占位成随机不可用值（不是 null）：让之后的 checkpw 走正常失败分支而不是抛异常
        member.setPassword(BCrypt.hashpw(randomPasswordPlaceholder()));
        member.setStatus(CANCELLED_STATUS_DISABLED);
        memberMapper.updateByPrimaryKey(member);
    }

    /** 注销占位口令：CSPRNG 16 字节 base64url，只是让 password 列躺一个永不可用的散列。 */
    private static String randomPasswordPlaceholder() {
        byte[] bytes = new byte[16];
        AUTH_CODE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 长度超限必须先在应用层判断：数据库开启了 STRICT_TRANS_TABLES，直接交给 MySQL 只会抛出用户看不懂的错误。 */
    private static void assertMaxLength(String label, String value, int max) {
        if (value.length() > max) {
            Asserts.fail(label + "最长 " + max + " 字符，当前 " + value.length() + " 字符");
        }
    }

    @Override
    public UmsMember getCurrentMember() {
        UserDto userDto = (UserDto) StpMemberUtil.getSession().get(AuthConstant.STP_MEMBER_INFO);
        if (userDto == null) {
            // 令牌仍有效但会话里没有会员信息（会话被清或数据被迁移）时，直接取 id 会抛空指针并变成 HTTP 500；
            // 这里按「未登录」处理，抛 NotLoginException，由 PortalSaTokenExceptionHandler 转成 HTTP 200 + code:401。
            throw new NotLoginException("会话缺少会员信息", StpMemberUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        UmsMember member = memberCacheService.getMember(userDto.getId());
        if(member!=null){
            return member;
        }else{
            member = getById(userDto.getId());
            if (member == null) {
                // 缓存回填时写入 null 会触发空指针，先给出可读的失败提示
                Asserts.fail("登录会员不存在，请重新登录");
            }
            memberCacheService.setMember(member);
            return member;
        }
    }

    @Override
    public MemberLevelVo getCurrentLevel() {
        UmsMember member = getCurrentMember();
        int growth = member.getGrowth() == null ? 0 : member.getGrowth();
        // 会员没有档位（历史数据里 member_level_id 可能为 null）时，退回 default_status = 1 的那一档
        UmsMemberLevel current = member.getMemberLevelId() == null
                ? null : memberLevelMapper.selectByPrimaryKey(member.getMemberLevelId());
        if (current == null) {
            UmsMemberLevelExample defaultExample = new UmsMemberLevelExample();
            defaultExample.createCriteria().andDefaultStatusEqualTo(1);
            List<UmsMemberLevel> defaults = memberLevelMapper.selectByExample(defaultExample);
            current = CollectionUtils.isEmpty(defaults) ? null : defaults.get(0);
        }
        if (current == null) {
            // 这是等级配置缺失（ums_member_level 为空），而不是这个会员碰巧没有等级
            Asserts.fail("会员等级未配置，请联系管理员");
        }
        // 下一档取成长值门槛严格高于 max(当前等级门槛, 当前成长值) 的最小一档。
        // 两个数都要比较：只比成长值会把当前档当成下一档；只比当前等级门槛会让距下一档的差值为负数。
        int threshold = Math.max(growth, current.getGrowthPoint() == null ? 0 : current.getGrowthPoint());
        UmsMemberLevelExample nextExample = new UmsMemberLevelExample();
        nextExample.createCriteria().andGrowthPointGreaterThan(threshold);
        nextExample.setOrderByClause("growth_point asc");
        List<UmsMemberLevel> nexts = memberLevelMapper.selectByExample(nextExample);
        UmsMemberLevel next = CollectionUtils.isEmpty(nexts) ? null : nexts.get(0);

        MemberLevelVo vo = new MemberLevelVo();
        vo.setLevelId(current.getId());
        vo.setLevelName(current.getName());
        vo.setGrowth(growth);
        vo.setLevelGrowthPoint(current.getGrowthPoint());
        vo.setFreeFreightPoint(current.getFreeFreightPoint());
        vo.setCommentGrowthPoint(current.getCommentGrowthPoint());
        vo.setPriviledgeFreeFreight(toBool(current.getPriviledgeFreeFreight()));
        vo.setPriviledgeSignIn(toBool(current.getPriviledgeSignIn()));
        vo.setPriviledgeComment(toBool(current.getPriviledgeComment()));
        vo.setPriviledgeMemberPrice(toBool(current.getPriviledgeMemberPrice()));
        vo.setPriviledgePromotion(toBool(current.getPriviledgePromotion()));
        vo.setPriviledgeBirthday(toBool(current.getPriviledgeBirthday()));
        if (next != null) {
            vo.setNextLevelName(next.getName());
            vo.setNextLevelGrowthPoint(next.getGrowthPoint());
            vo.setGrowthToNext(next.getGrowthPoint() - growth);
        }
        return vo;
    }

    private static Boolean toBool(Integer flag) {
        return flag != null && flag == 1;
    }

    @Override
    public void updateIntegration(Long id, Integer integration) {
        UmsMember record=new UmsMember();
        record.setId(id);
        record.setIntegration(integration);
        memberMapper.updateByPrimaryKeySelective(record);
        memberCacheService.delMember(id);
    }

    /**
     * 支付成功时把本单获得的积分与成长值写回 {@code ums_member}。
     *
     * <p>幂等由调用方保证：唯一校验点是 {@code paySuccess} 中的 {@code paymentIdempotentGuard}，
     * 只有把订单从「待付款」改成「已支付」的那一次调用能进入本方法，重复回调走不到这里。
     * 不要在此再加第二道「是否已入账」的判断，两处判断会互相掩盖问题。
     *
     * <p>秒杀订单下单时积分与成长值都写 0，传进来是两个 0，因此不会产生写入；本方法不为秒杀单单独分支。
     */
    @Override
    public void addIntegrationAndGrowth(Long id, Integer integrationDelta, Integer growthDelta,
                                        int sourceType, String operateNote) {
        UmsMember current = memberMapper.selectByPrimaryKey(id);
        if (current == null) {
            // 这里不能抛异常：本方法是支付成功的副作用，且执行在扣减库存之前。
            // 抛出会让「订单已置为已支付」与「库存未扣减」两个状态分裂，而重复回调会被幂等校验拦下，
            // 这一单的库存再也补不回来。会员不存在时按空操作处理，与评价奖励的处理保持一致。
            LOGGER.warn("P-23 入账跳过：会员不存在 memberId={}", id);
            return;
        }
        // 增量在 SQL 里累加：先读现值、在 Java 中相加再覆盖写，会在并发入账时丢失更新
        // （同一会员的两笔入账读到同一旧值，后提交的覆盖先提交的）。SQL 侧的 IFNULL 加增量由行锁串行化。
        umsMemberDao.addIntegrationAndGrowth(id, zeroIfNull(integrationDelta), zeroIfNull(growthDelta));
        writeIntegrationChangeHistory(id, zeroIfNull(integrationDelta), sourceType, operateNote);
        // 等级晋升依据写入后的新成长值，因此原子写之后回读一次；这次回读只用于晋升判断
        UmsMember after = memberMapper.selectByPrimaryKey(id);
        promoteMemberLevelIfNeeded(current, after != null ? zeroIfNull(after.getGrowth()) : current.getGrowth());
        memberCacheService.delMember(id);
    }

    /**
     * 落一行积分明细（P4-2b，旁路口径）：紧跟余额原子更新之后执行。
     *
     * <p>为什么是旁路而不是同事务强一致：本方法位于支付成功副作用链上，抛异常会让
     * 「订单已置为已支付」与「库存未扣减」分裂——为明细行引入新的失败面不值当；
     * 明细写失败只留 WARN，缺口由 D5 检测规则（积分有值无明细）与日志可见。
     * 已知边界：同一会员首行写成功、后续行失败时 D5 不再命中（它只看「有值但零明细」），
     * 这类零星缺口靠 WARN 日志发现——不为此把写入升级成强一致，是拍板时的取舍。
     */
    private void writeIntegrationChangeHistory(Long id, int integrationDelta,
                                               int sourceType, String operateNote) {
        if (integrationDelta == 0) {
            return; // 纯成长值变动（如评价奖励）不记积分明细：明细账只记积分维度
        }
        try {
            umsMemberDao.insertIntegrationChangeHistory(id,
                    integrationDelta < 0 ? 1 : 0, Math.abs(integrationDelta),
                    "mall-portal", operateNote, sourceType);
        } catch (Exception ex) {
            LOGGER.warn("P4-2b 积分明细写失败（余额已更新，缺口由 D5 可见）memberId={} delta={} source={}",
                    id, integrationDelta, sourceType, ex);
        }
    }

    @Override
    public void reverseIntegrationAndGrowth(Long id, Integer integration, Integer growth,
                                            int sourceType, String operateNote) {
        // 回退以负数调用同一入口：幂等、空操作与等级晋升的规则完全复用，无需另行实现。
        addIntegrationAndGrowth(id, -zeroIfNull(integration), -zeroIfNull(growth), sourceType, operateNote);
    }

    /**
     * 按成长值补做等级晋升，挂在每次成长值入账之后（{@link #addIntegrationAndGrowth} 是成长值的唯一入口，
     * 支付与评价两条链路都经过它）。目标等级是成长值门槛不高于新成长值的最高一档。
     *
     * <p>三条固定规则：只升不降（后台可能手工给了更高档而成长值尚未跟上，自动降档属于行为变更）；
     * 会员或等级读不到时按空操作处理（本方法位于支付成功的副作用链路上，不能抛异常）；
     * 没有更高档位时不写库，既省一次更新，也让「没有变化」可以被观察到。
     */
    private void promoteMemberLevelIfNeeded(UmsMember current, int newGrowth) {
        UmsMemberLevelExample reachableExample = new UmsMemberLevelExample();
        reachableExample.createCriteria().andGrowthPointLessThanOrEqualTo(newGrowth);
        reachableExample.setOrderByClause("growth_point desc");
        List<UmsMemberLevel> reachable = memberLevelMapper.selectByExample(reachableExample);
        if (CollectionUtils.isEmpty(reachable)) {
            return;
        }
        UmsMemberLevel target = reachable.get(0);
        if (target.getId().equals(current.getMemberLevelId())) {
            return;
        }
        UmsMemberLevel currentLevel = current.getMemberLevelId() == null ? null
                : memberLevelMapper.selectByPrimaryKey(current.getMemberLevelId());
        if (currentLevel != null && zeroIfNull(target.getGrowthPoint()) <= zeroIfNull(currentLevel.getGrowthPoint())) {
            return;
        }
        UmsMember levelRecord = new UmsMember();
        levelRecord.setId(current.getId());
        levelRecord.setMemberLevelId(target.getId());
        memberMapper.updateByPrimaryKeySelective(levelRecord);
    }

    /**
     * 评价成功后发放成长值：是否发放由会员等级的 {@code priviledge_comment}（是否有评论奖励特权）决定，
     * 额度取同一档位的 {@code comment_growth_point}（每次评价获得的成长值）。
     *
     * <p>额度来自数据配置而不是写死的常量：{@code ums_member_level} 本身已有该列，
     * 调整发放数量无需修改代码。
     *
     * @return 实际入账的成长值；0 表示该档不享此特权、额度为 0，或会员与等级不存在
     */
    @Override
    public int rewardGrowthForComment(Long memberId) {
        UmsMember member = memberMapper.selectByPrimaryKey(memberId);
        if (member == null || member.getMemberLevelId() == null) {
            return 0;
        }
        UmsMemberLevel level = memberLevelMapper.selectByPrimaryKey(member.getMemberLevelId());
        if (level == null || !Boolean.TRUE.equals(toBool(level.getPriviledgeComment()))) {
            return 0;
        }
        int reward = zeroIfNull(level.getCommentGrowthPoint());
        if (reward == 0) {
            return 0;
        }
        addIntegrationAndGrowth(memberId, 0, reward,
                IntegrationChangeSource.REVIEW_REWARD, "评价奖励");
        return reward;
    }

    private static int zeroIfNull(Integer v) {
        return v == null ? 0 : v;
    }

    @Override
    public SaTokenInfo login(String username, String password) {
        if(StrUtil.isEmpty(username)||StrUtil.isEmpty(password)){
            Asserts.fail("用户名或密码不能为空！");
        }
        UmsMember member = getByUsername(username);
        // 防枚举：账号不存在与密码错误必须返回同一句提示，否则这个接口会成为用户名/手机号探测器。
        // 内部日志仍区分两种原因，便于排查。
        if (member == null || !BCrypt.checkpw(password, member.getPassword())) {
            LOGGER.warn("会员登录失败 username={} reason={}", username, member == null ? "no_such_user" : "bad_password");
            Asserts.fail("用户名或密码错误");
        }
        // 状态校验放在密码校验之后：只有凭据正确的人才会看到「已禁用」，不额外泄露账号是否存在
        if(!Integer.valueOf(1).equals(member.getStatus())){
            Asserts.fail("该账号已被禁用！");
        }
        // 登录成功后把会员 ID 写入登录会话
        StpMemberUtil.login(member.getId());
        UserDto userDto = new UserDto();
        userDto.setId(member.getId());
        userDto.setUsername(member.getUsername());
        userDto.setClientId(AuthConstant.PORTAL_CLIENT_ID);
        // 会话中保存最小化的会员信息，后续接口从这里取当前会员
        StpMemberUtil.getSession().set(AuthConstant.STP_MEMBER_INFO,userDto);
        // 返回令牌信息给前端
        return StpMemberUtil.getTokenInfo();
    }

    @Override
    public void logout() {
        // 未登录时登出也应当成功：会话里没有会员信息就跳过缓存清理，而不是抛空指针变成 500
        Object memberInfo = StpMemberUtil.getSession().get(AuthConstant.STP_MEMBER_INFO);
        if (memberInfo instanceof UserDto userDto) {
            memberCacheService.delMember(userDto.getId());
        }
        //再调用sa-token的登出方法
        StpMemberUtil.logout();
    }

    // 校验验证码：码、手机号与场景三者共同决定 Redis 中的键
    private boolean verifyAuthCode(String authCode, String telephone, String scene){
        if(StringUtils.isEmpty(authCode) || StringUtils.isEmpty(telephone)){
            return false;
        }
        String codeScene = AuthCodeScene.normalize(scene);
        // 比较与删除在 Redis 侧一次原子完成（Lua 脚本）：拆成先读再删时，并发请求可能让同一个验证码被消费两次
        if (memberCacheService.consumeAuthCode(telephone, codeScene,
                AuthCodeDigest.of(authCode, telephone, codeScene))) {
            memberCacheService.delAuthCodeCounter(telephone, codeScene, AUTH_CODE_COUNTER_FAIL);
            return true;
        }
        long failCount = memberCacheService.incrAuthCodeCounter(telephone, codeScene,
                AUTH_CODE_COUNTER_FAIL, AUTH_CODE_EXPIRE_SECONDS);
        if (failCount >= authCodeMaxVerifyFail) {
            // 6 位数字只有一百万种组合，不限失败次数就能在有效期内穷举
            memberCacheService.delAuthCode(telephone, codeScene);
            memberCacheService.delAuthCodeCounter(telephone, codeScene, AUTH_CODE_COUNTER_FAIL);
            LOGGER.warn("验证码连续校验失败 {} 次，已作废该验证码 telephone_suffix={}", failCount, telephone.substring(telephone.length() - 4));
        }
        return false;
    }

}
