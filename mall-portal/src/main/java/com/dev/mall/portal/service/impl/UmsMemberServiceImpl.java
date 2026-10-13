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
 * 会员管理Service实现类
 */
@Service
public class UmsMemberServiceImpl implements UmsMemberService {
    private static final Logger LOGGER = LoggerFactory.getLogger(UmsMemberServiceImpl.class);
    /** 验证码是纯数字，必须用 CSPRNG：new Random() 的序列可由观测到的少量输出推测 */
    private static final SecureRandom AUTH_CODE_RANDOM = new SecureRandom();
    /** reset token 的字节数 = 256bit（06 §3「推荐形态」：不可枚举，所以不靠「错 N 次」兜底） */
    private static final int RESET_TOKEN_BYTES = 32;
    private static final String AUTH_CODE_COUNTER_INTERVAL = "sendInterval";
    private static final String AUTH_CODE_COUNTER_DAILY = "sendDaily";
    private static final String AUTH_CODE_COUNTER_FAIL = "verifyFail";
    /** token 试错计数<b>单独一档</b>，不与 6 位码的 verifyFail 共用 ⇒ 降级路径的试错烧不掉找回的配额 */
    private static final String AUTH_CODE_COUNTER_TOKEN_FAIL = "resetTokenFail";
    /** 当日配额用滚动窗口实现（从第一次发送起算 24h），不是自然日 */
    private static final long AUTH_CODE_DAILY_WINDOW_SECONDS = 24 * 60 * 60L;
    /** 手机号必须是 11 位数字：这条校验同时是<b>Redis 键的输入清洗</b>（键里会拼进这个串） */
    private static final Pattern TELEPHONE = Pattern.compile("\\d{11}");
    /** 资料编辑的列宽（09-28 批54 现读 information_schema：nickname/city 64、job 100、signature 200、icon 500） */
    private static final int NICKNAME_MAX = 64;
    private static final int CITY_MAX = 64;
    private static final int JOB_MAX = 100;
    private static final int SIGNATURE_MAX = 200;
    private static final int ICON_MAX = 500;
    private static final DateTimeFormatter BIRTHDAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    /**
     * C-3 的<b>唯一</b>失败文案：号不存在、token 不对、token 过期、号与凭据不匹配都回这一句。
     * 🔴 每多一条区分性文案，就多一个枚举面（06 §5）。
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
    /** 投递能力由通道回答，不住在服务里（06 §6，形状照抄 {@code service/refund/RefundChannel}） */
    @Autowired
    private SmsChannel smsChannel;

    // ===== P-35 会员自助注销所需的协作方 =====
    /** 订单：保留不删，只把会员侧收件人信息脱敏 */
    @Autowired
    private OmsOrderMapper orderMapper;
    /** 订单项：保留不删且不改（无 PII）。持有引用是为让「订单项未被触碰」这条判据在 A 档可测 */
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    /** 购物车项：随号删除 */
    @Autowired
    private OmsCartItemMapper cartItemMapper;
    /** 收货地址：随号删除 */
    @Autowired
    private UmsMemberReceiveAddressMapper memberReceiveAddressMapper;
    /** 优惠券领取记录：随号删除（删前先回退券名额） */
    @Autowired
    private SmsCouponHistoryMapper couponHistoryMapper;
    /** 券名额回退（带守卫的 UPDATE） */
    @Autowired
    private PortalCouponDao portalCouponDao;
    /** 商品收藏（Mongo）：随号删除 */
    @Autowired
    private MemberProductCollectionRepository productCollectionRepository;
    /** 浏览历史（Mongo）：随号删除 */
    @Autowired
    private MemberReadHistoryRepository readHistoryRepository;
    /** 会话作废的可注入缝（P-35：把 sa-token 静态调用收成接口，便于 A 档断言；生产语义未改） */
    @Autowired
    private MemberSessionRevoker sessionRevoker;

    /** 注销后 username 重写前缀：改成 {@code deleted_<id>}（唯一索引仍满足，原用户名不再可登录） */
    private static final String CANCELLED_USERNAME_PREFIX = "deleted_";
    /** 会员昵称脱敏占位 */
    private static final String CANCELLED_NICKNAME = "已注销";
    /** 订单收件人信息脱敏占位（用户口径给的三值） */
    private static final String ORDER_MASK_NAME = "已注销";
    private static final String ORDER_MASK_PHONE = "00000000000";
    private static final String ORDER_MASK_ADDRESS = "已注销";
    /**
     * 🔴 软删的落点：{@code ums_member} <b>没有</b> {@code delete_status} 列（information_schema 现读证实）
     * ⇒ 软删只能落到 {@code status}。本仓 {@code status} 语义是「0->禁用 / 1->启用」（列注释），
     * 登录闸门 {@code login()} 也只在 {@code status != 1} 时拒登录 ⇒ 真正「禁用」要写 <b>0</b>。
     * ⚠️ 用户口径文本写的是「置 1（禁用）」，与列语义相反：此处按「禁用」这一意图落 0，
     * 已在交付报告里明写；若要改成字面 1，只需改这一处常量。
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
    /** 找回凭据有效期，契约上限 15 分钟（06 §3「改密凭据 ≤15min」） */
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
        //验证验证码（注册场景；H5 打 /sso/getAuthCode 不传 scene ⇒ 默认就是这个场景）
        if(!verifyAuthCode(authCode,telephone,AuthCodeScene.REGISTER)){
            Asserts.fail("验证码错误");
        }
        //查询是否已有该用户
        UmsMemberExample example = new UmsMemberExample();
        example.createCriteria().andUsernameEqualTo(username);
        example.or(example.createCriteria().andPhoneEqualTo(telephone));
        List<UmsMember> umsMembers = memberMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(umsMembers)) {
            Asserts.fail("该用户已经存在");
        }
        //没有该用户进行添加操作
        UmsMember umsMember = new UmsMember();
        umsMember.setUsername(username);
        umsMember.setPhone(telephone);
        umsMember.setPassword(BCrypt.hashpw(password));
        umsMember.setCreateTime(new Date());
        umsMember.setStatus(1);
        //获取默认会员等级并设置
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
        // 🔴 通道能力排在配额计数之前：否则通道没配时每次点击都在烧这台号当日那 10 次发码机会
        //（与退款侧 RefundStatusGateTest.switchIsCheckedBeforeStatus 同一条根因）
        smsChannel.ensureUsable();
        //先卡最小间隔：incr 后不为 1 说明窗口内已经取过码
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
        // 🔴 存摘要不存明文：任何能读 Redis 的位置（日志、监控、被入侵的从库）都不该拿到可用的码
        memberCacheService.setAuthCode(telephone, codeScene, AuthCodeDigest.of(plainCode, telephone, codeScene));
        // 明文码的唯一出口是通道（dev 走 LoggingSmsChannel 打日志）。🔴 不再返回给 controller，
        // 那个返回值就是 auth-code-echo 那颗雷的喂口（06 §6）
        smsChannel.send(telephone, codeScene, plainCode);
    }

    @Override
    public void requestPasswordReset(String telephone, String clientIp) {
        requireTelephone(telephone);
        // J7：通道缺席 ⇒ 明确失败，且<b>不发码、不产凭据、不烧配额</b>（不是静默成功）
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
            // 🔴 反枚举（J3）：这台号没注册也是「成功」。原因只进内部日志，绝不进响应体（06 §5）
            LOGGER.warn("event=member_password_reset_requested result=no_such_member telephone_suffix={}",
                    telephone.substring(telephone.length() - 4));
            return;
        }
        byte[] tokenBytes = new byte[RESET_TOKEN_BYTES];
        AUTH_CODE_RANDOM.nextBytes(tokenBytes);
        // base64url 无填充：256bit ⇒ 43 个字符，能安全放进链接与短信正文，不会被 URL 编码改掉
        String plainToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        String ipHash = ResetTokenDigest.ofClientIp(clientIp);
        // 一个号同时只有一枚在途凭据（键按手机号派生 ⇒ 重新申请即覆盖旧的）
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
                // 封顶即作废在途凭据并清零计数（下次申请是全新的一枚）
                memberCacheService.delResetToken(telephone);
                memberCacheService.delAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET, AUTH_CODE_COUNTER_TOKEN_FAIL);
                LOGGER.warn("event=member_password_reset_confirm result=token_invalidated_after_fail_caps telephone_suffix={}",
                        telephone.substring(telephone.length() - 4));
            }
            Asserts.fail(RESET_FAILURE_MESSAGE);
        }
        // 值形如 `<64 位摘要>|<memberId>|<ipHash>`，consume 时已在 Redis 侧原子删掉 ⇒ 到这里摘要那段已经被切掉，
        // 剩两部分：parts[0]=memberId、parts[1]=ipHash
        String[] parts = consumed.split("\\|");
        boolean shapeOk = parts.length == 2 && parts[0].matches("\\d+");
        UmsMember member = shapeOk ? getById(Long.valueOf(parts[0])) : null;
        if (member == null || !telephone.equals(member.getPhone())) {
            // 凭据指向的账号与提交的手机号不一致（改过绑定的号、或值被人为改坏）⇒ 同一句失败文案
            LOGGER.warn("event=member_password_reset_confirm result=token_account_mismatch telephone_suffix={}",
                    telephone.substring(telephone.length() - 4));
            Asserts.fail(RESET_FAILURE_MESSAGE);
        }
        // 🔴 弱绑定（06 §3）：IP 变了<b>不拒</b>。现状网关匿名流量共用一个源 IP、`trusted-proxies` 从未配置
        //（同 §9 第二桶判定不做的那条根因）⇒ 按明文 IP 硬绑会把真实用户整批挡死。只留一条 warn 供事后审计。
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
        // 06 §4：B 链路改完密，其它在途凭据（两个场景的 6 位码）一并清掉。
        // ⛔ 这里**不再**多删一次 reset token —— token 的删除只由上面那次 Lua 消费做（原子的那一步）。
        // 多补一句 `delResetToken` 看着更保险，实际效果是把 J5「同一枚凭据不能用两次」的判据遮掉：
        // 就算 Lua 只比较不删，第二次喂同一个 token 也会因为这条 Java 侧删除而失败 ⇒ 断言恒真。
        memberCacheService.delAuthCodeAllScenes(telephone);
        memberCacheService.delAuthCodeCounter(telephone, AuthCodeScene.PWD_RESET, AUTH_CODE_COUNTER_TOKEN_FAIL);
        int revoked = revokeSessions(member.getId(), false);
        LOGGER.info("event=member_password_changed member_id={} scene=B result=success session_revoked={} channel={}",
                member.getId(), revoked, smsChannel.name());
    }

    /** C-2/C-3 与发码共用的入参清洗：空、非 11 位数字都当场拒（这条校验同时守住 Redis 键，不做 trim 以免键漂移） */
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
        // 身份只从会话取 —— 入参里没有 telephone/memberId 可自报（契约 06 §2 C-1，判据 J2）
        UmsMember sessionMember = getCurrentMember();
        // 旧密码比对以库里的散列为准，不吃 Redis 里那份带散列的会员缓存
        UmsMember member = getById(sessionMember.getId());
        if (member == null) {
            Asserts.fail("登录会员不存在，请重新登录");
        }
        if (!BCrypt.checkpw(oldPassword, member.getPassword())) {
            // 失败也要一条审计（06 §8：改密成功与失败各一条，用于事后看撞库）
            LOGGER.warn("event=member_password_changed member_id={} scene=A result=old_password_mismatch", member.getId());
            Asserts.fail("旧密码不正确");
        }
        checkNewPassword(newPassword, oldPassword, member);
        // 只更新 password 一列（updateByPrimaryKeySelective），不整行覆盖 ⇒ 不会碰兄弟字段
        UmsMember record = new UmsMember();
        record.setId(member.getId());
        record.setPassword(BCrypt.hashpw(newPassword));
        memberMapper.updateByPrimaryKeySelective(record);
        memberCacheService.delMember(member.getId());
        // 06 §4：改密之后，这个人手上"上一次的验证码"与"在途的找回凭据"都不该还能用
        if (StrUtil.isNotEmpty(member.getPhone())) {
            memberCacheService.delAuthCodeAllScenes(member.getPhone());
            memberCacheService.delResetToken(member.getPhone());
        }
        int revoked = revokeSessions(member.getId(), Boolean.TRUE.equals(param.getKeepCurrentSession()));
        LOGGER.info("event=member_password_changed member_id={} scene=A result=success session_revoked={}",
                member.getId(), revoked);
    }

    /**
     * 口令强度（06 §7 的下限四条）。🔴 明确**不做**在线泄露口令库查询（HIBP 之类）：
     * 那是外部依赖 + 要把口令前缀出网，属「引入新风险换不确定收益」。
     *
     * @param oldPassword A 链路传旧密码明文（「不能与旧密码相同」这条才有意义）；B 链路没有旧密码，传 {@code null}
     *                    ⇒ 该条自动不适用（{@code equals(null)} 恒假），强度另三条照查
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
     * 作废会话（06 §4）。改密不踢会话等于「改了密码等于没改」——旧 token 在 7 天有效期内照样能用。
     *
     * <p>🔴 为什么必须显式清会话：sa-token 用的是 {@code StpLogicJwtForSimple}（{@link StpMemberUtil}），
     * 签名不参与登录判定 ⇒ 换密钥不会让已发 token 失效，唯一有效动作就是清会话（阶段 0 实测过并推翻过我早先的判断）。
     *
     * @return 被作废的会话条数，进审计日志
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
        // 批30 N-8：BCrypt 散列此前随 /sso/info 整份回显进浏览器。置 null 而不是建 VO，是因为
        // portal 的 ObjectMapper 是 Include.NON_NULL（config/JacksonConfig.java:29）⇒ 这个键整条消失，
        // 而 18 个字段的 VO 只会与实体漂移。改的是**本次反序列化出来的副本**，不动 Redis 里那份。
        member.setPassword(null);
        // 用户 2026-10-03 拍「只遮中间四位」（原 `06` §2 C-1 那条待拍口径）：手机号同样只遮在**展示副本**上，
        // 手法与上面 password 同一处、同一分寸 —— ⛔ 不碰 getCurrentMember()／会话／库，
        // 注册、找回密码（按手机号定位）、P-35 注销拿到的仍是完整号。
        // 遮第 4~7 位 ⇒ 11 位手机号出来是 `199****9751`，与前端 `phoneMask` 逐字同形（双遮幂等）。
        // 空串与 null 原样保留：hutool 的 hide 对空白返回 null，直接调会把 "" 变成 null（序列化形状就变了）。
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
        // 身份只从会话取：入参里没有 memberId，被改的就是当前登录者（与改密口同一套纪律）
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
            // 🔴 与评价 pics、退货 proofPics 同一道闸：只收本账号上传出来的 key，外链/别人的 key/带查询串的 URL 全拒。
            // 清空头像刻意不做（传空串被拒而不是清掉）——误清一次用户没法自己恢复，要开这一格先定产品口径。
            if (!MemberMediaKeys.isOwnedKey(v, member.getId())) {
                Asserts.fail("头像地址不合法：只允许引用本账号上传的图片");
            }
            assertMaxLength("头像地址", v, ICON_MAX);
            record.setIcon(v);
            fields.add("icon");
        }
        if (param.getGender() != null) {
            int g = param.getGender();
            // 值域取自 information_schema 的列注释：0->未知；1->男；2->女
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
        // 只更新传了的那几列（selective）⇒ 没传的兄弟列不动，身份与权益列更是压根没有入口
        memberMapper.updateByPrimaryKeySelective(record);
        // 缓存里那份 member 带 password ⇒ 必须失效，否则 /sso/info 会继续回旧值若干秒
        memberCacheService.delMember(member.getId());
        // 审计只记"改了哪几个字段名"，不记值（值里是个人数据；同 §8 的口径：能查"谁改了什么"，不新建表 = 不触 DDL）
        LOGGER.info("event=member_profile_updated member_id={} fields={}", member.getId(), fields);
    }

    @Override
    public void cancelMember(MemberCancelParam param) {
        // 确认强度①：显式确认（短信通道未配 ⇒ 用请求体的 confirm=true 代替 SMS 二次确认）
        if (param == null || !Boolean.TRUE.equals(param.getConfirm())) {
            Asserts.fail("请确认注销账号");
        }
        // 确认强度②：口令必填
        if (StrUtil.isEmpty(param.getPassword())) {
            Asserts.fail("请输入密码以确认注销");
        }
        // 身份只从会话取 —— 入参里没有 memberId 可自报（与改密/资料口同一套纪律）
        UmsMember sessionMember = getCurrentMember();
        UmsMember member = getById(sessionMember.getId());
        if (member == null) {
            Asserts.fail("登录会员不存在，请重新登录");
        }
        Long memberId = member.getId();
        // 确认强度③：口令再校验（比对库里散列）。错了就拒，且不动任何表（判据的阳性对照）。
        if (StrUtil.isEmpty(member.getPassword()) || !BCrypt.checkpw(param.getPassword(), member.getPassword())) {
            LOGGER.warn("event=member_cancelled member_id={} result=password_mismatch", memberId);
            Asserts.fail("密码不正确");
        }
        // ① 随号删除（删券历史前先回退券名额）
        purgeMemberOwnedData(memberId);
        // ② 订单/订单项保留不删，脱敏：收件人三项 + member_username（批232 用户拍「遮」，member_id 不动）
        maskOrderReceiverInfo(member);
        // ③ 会员行软删 + PII 匿名化
        anonymizeAndDisableMember(member);
        // ④ 缓存失效 + 踢掉该会员全部会话（false = 不保留当前会话）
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

        // 收藏与浏览历史在 Mongo。⚠️ 这里直连 repository（不经 MemberCollectionService / MemberReadHistoryService）：
        // 那两个 service 反向依赖 UmsMemberService，走它们会形成循环依赖。
        productCollectionRepository.deleteAllByMemberId(memberId);
        readHistoryRepository.deleteAllByMemberId(memberId);

        // 🔴 券历史：每删一条就回退对应 sms_coupon 的名额（带守卫的 UPDATE，绝不减成负数），再整批删历史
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

    /** 订单与订单项保留不删（财务/售后凭据），脱敏：收件人三项 + `member_username`（批232，用户拍「遮」）。
     *  `member_id` 刻意不动 —— 订单仍可追溯到已匿名化的会员行（`deleted_<id>`），只是不再留可直接当 PII 读的登录名。 */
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

    /** 批232「遮」：留首字符 + `***`（`alice` → `a***`）；空/缺 → `***`（⛔ 别让 charAt(0) 抛出来）。 */
    static String maskUsername(String username) {
        if (username == null || username.isEmpty()) {
            return "***";
        }
        return username.charAt(0) + "***";
    }

    /** 会员行软删 + 匿名化：username 改写、手机号/头像/昵称/签名/密码散列 置空或占位。 */
    private void anonymizeAndDisableMember(UmsMember member) {
        // 🔴 用 updateByPrimaryKey（整行）而不是 selective：phone 要落成 NULL，而 selective 会跳过 null 列。
        // 实体是 selectByPrimaryKey 出来的，其余列原样回写，值不变。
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

    /** 超长必须先自己判：库里 sql_mode 带 STRICT_TRANS_TABLES ⇒ 交给 MySQL 只会抛一个用户看不懂错。 */
    private static void assertMaxLength(String label, String value, int max) {
        if (value.length() > max) {
            Asserts.fail(label + "最长 " + max + " 字符，当前 " + value.length() + " 字符");
        }
    }

    @Override
    public UmsMember getCurrentMember() {
        UserDto userDto = (UserDto) StpMemberUtil.getSession().get(AuthConstant.STP_MEMBER_INFO);
        if (userDto == null) {
            // T-22：票仍有效但会话里没有会员信息（会话被清 / 换过库）时，旧代码在下一行 userDto.getId() 抛 NPE ⇒ 裸 HTTP 500。
            // 归到「未登录」口径，抛 NotLoginException，由 PortalSaTokenExceptionHandler 转 HTTP 200 + code:401（批104）。
            throw new NotLoginException("会话缺少会员信息", StpMemberUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        UmsMember member = memberCacheService.getMember(userDto.getId());
        if(member!=null){
            return member;
        }else{
            member = getById(userDto.getId());
            if (member == null) {
                //缓存回填路径上 setMember(null) 会直接 NPE，先给可读失败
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
        // 会员没有档位（种子/旧数据里 member_level_id 可能为 null）⇒ 退回 default_status=1 那一档
        UmsMemberLevel current = member.getMemberLevelId() == null
                ? null : memberLevelMapper.selectByPrimaryKey(member.getMemberLevelId());
        if (current == null) {
            UmsMemberLevelExample defaultExample = new UmsMemberLevelExample();
            defaultExample.createCriteria().andDefaultStatusEqualTo(1);
            List<UmsMemberLevel> defaults = memberLevelMapper.selectByExample(defaultExample);
            current = CollectionUtils.isEmpty(defaults) ? null : defaults.get(0);
        }
        if (current == null) {
            // 这是配置缺失（ums_member_level 被清空），不是"这个会员碰巧没等级"
            Asserts.fail("会员等级未配置，请联系管理员");
        }
        // 🔴 「下一档」= 严格高于 max(本档门槛, 我的成长值) 的最小一档。两个数都要比：
        // 只比成长值会出现"下一档就是自己当前档"（后台先给了高档、成长值还没涨上去的种子正是这种），
        // 只比本档门槛会出现 toNext 为负数（成长值早已超本档）。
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
     * P-23（2026-09-30 批79）：支付成功时把本单**挣到**的积分与成长值写回 {@code ums_member}。
     *
     * <p>🔴 幂等**不在这一层**做 —— 唯一闸门是 {@code paySuccess} 的 {@code paymentIdempotentGuard}
     * （只有把订单从「待付款」改成「已支付」的那一次调用能通过）；本方法只被它放行的那一次调用，
     * 重复回调走不到这里。⛔ 别在这里再加第二道"查过没有"的闸（两道闸会互相掩盖：红了分不清哪一道）。
     *
     * <p>⚠️ 秒杀单不入账：{@code SeckillOrderWriter} 建单写 {@code integration=0 / growth=0}
     * （既有设计选择，见卡·P-23 的边界），传进来是两笔 0 ⇒ 不动。**刻意不判分支**，⛔ 不给秒杀单开第二条路。
     */
    @Override
    public void addIntegrationAndGrowth(Long id, Integer integrationDelta, Integer growthDelta) {
        UmsMember current = memberMapper.selectByPrimaryKey(id);
        if (current == null) {
            // 🔴 **这里不许抛**（批76 回归轮改，原为 `Asserts.fail("会员不存在")`）：
            //    本方法是 `paySuccess` 的**副作用**，而它排在 `deductSkuStockForPayment` **之前** ——
            //    抛出去会让「订单已置为已支付」与「库存没扣」分裂，且重复回调会被幂等闸门直接挡回 0，
            //    那一单的库存**再也补不上**（回滚无门）。
            //    口径与同族的 `addGrowthForComment` 对齐：会员（或等级）不存在 ⇒ **空操作**，不是异常。
            LOGGER.warn("P-23 入账跳过：会员不存在 memberId={}", id);
            return;
        }
        // 批345（E 段复核）：算术进 SQL —— 改前是"读现值 → Java 相加 → 覆盖写"，同一会员两笔入账
        // （两个订单并发支付 / 支付与评价两条链）各自读到同一旧值时，后提交的那笔把先提交的整笔覆盖
        // （blind write，丢失更新）。SQL 侧 IFNULL+增量由行锁串行化（UmsMemberDao 的口径注释）。
        umsMemberDao.addIntegrationAndGrowth(id, zeroIfNull(integrationDelta), zeroIfNull(growthDelta));
        // 等级晋升判的是**新成长值**：原子写后回读一次（"原子写 + 回读"，回读只服务晋升判断与日志）
        UmsMember after = memberMapper.selectByPrimaryKey(id);
        promoteMemberLevelIfNeeded(current, after != null ? zeroIfNull(after.getGrowth()) : current.getGrowth());
        memberCacheService.delMember(id);
    }

    @Override
    public void reverseIntegrationAndGrowth(Long id, Integer integration, Integer growth) {
        // D95 第二半：同一入口的负数调用 —— 口径/降级/等级那三件一行都不用重写。
        addIntegrationAndGrowth(id, -zeroIfNull(integration), -zeroIfNull(growth));
    }

    /**
     * P-39：按成长值**补晋升** —— 挂在每次入账之后（{@link #addIntegrationAndGrowth} 是成长值唯一入口，
     * 支付与评价两条链都经它），「够得着的最高档」= {@code growth_point ≤ 新成长值} 里 growth_point 最大的那一档。
     *
     * <p>三条刻意口径：① **只升不降**（种子/后台可能手工给了高档而成长值还没跟上，自动降档属行为变更，⛔ 不做）；
     * ② 会员或等级读不到 ⇒ **空操作**（本方法在 `paySuccess` 的副作用链上，与 P-23 那条「旁路不许抛」同口径）；
     * ③ 没有更高档可升 ⇒ 不写库（省一次 update，也让「没动」这件事可被断言）。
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
     * P-23：评价得成长值 —— 受 {@code ums_member_level.priviledge_comment}（「是否有评论获奖励特权」）门控，
     * 额度取本档的 {@code comment_growth_point}（列注释「每次评价获取的成长值」，种子 `mall.sql:2775` 黄金会员 = 5）。
     *
     * <p>🔴 额度**数据驱动**、⛔ 不是写死的常量：{@code ums_member_level} 本来就有这一列。
     * （另一条候选来源 {@code ums_member_task} 在种子里**一行都没有**，`mall.sql:2933` 段为空 ⇒ 用不了。）
     *
     * @return 实际入账的成长值（0 = 该档不享此特权 / 额度为 0 / 会员或等级不存在）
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
        addIntegrationAndGrowth(memberId, 0, reward);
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
        // 批30 N-9 反枚举：「账号不存在」与「密码不正确」必须同一句文案，否则这条口就是手机号/用户名的枚举器。
        // 内部日志仍分得清原因（别把可观测性一起抹平）。
        if (member == null || !BCrypt.checkpw(password, member.getPassword())) {
            LOGGER.warn("会员登录失败 username={} reason={}", username, member == null ? "no_such_user" : "bad_password");
            Asserts.fail("用户名或密码错误");
        }
        // 状态门放在密码校验之后 ⇒ 只有拿对凭据的人才看到「已禁用」，它不构成额外的存在性泄露
        if(!Integer.valueOf(1).equals(member.getStatus())){
            Asserts.fail("该账号已被禁用！");
        }
        // 登录校验成功后，一行代码实现登录
        StpMemberUtil.login(member.getId());
        UserDto userDto = new UserDto();
        userDto.setId(member.getId());
        userDto.setUsername(member.getUsername());
        userDto.setClientId(AuthConstant.PORTAL_CLIENT_ID);
        // 将用户信息存储到Session中
        StpMemberUtil.getSession().set(AuthConstant.STP_MEMBER_INFO,userDto);
        // 获取当前登录用户Token信息
        return StpMemberUtil.getTokenInfo();
    }

    @Override
    public void logout() {
        //未登录（session 里没有会员信息）时登出应当是幂等的，而不是 NPE 500
        Object memberInfo = StpMemberUtil.getSession().get(AuthConstant.STP_MEMBER_INFO);
        if (memberInfo instanceof UserDto userDto) {
            memberCacheService.delMember(userDto.getId());
        }
        //再调用sa-token的登出方法
        StpMemberUtil.logout();
    }

    //对输入的验证码进行校验（批29 第二步：三参 —— 码 / 手机号 / 场景）
    private boolean verifyAuthCode(String authCode, String telephone, String scene){
        if(StringUtils.isEmpty(authCode) || StringUtils.isEmpty(telephone)){
            return false;
        }
        String codeScene = AuthCodeScene.normalize(scene);
        // 🔴 比较与删除在 Redis 侧一次做完（Lua CAS）：不是"先 GET 再 DEL"，后者在并发下能让同一个码消费两次
        if (memberCacheService.consumeAuthCode(telephone, codeScene,
                AuthCodeDigest.of(authCode, telephone, codeScene))) {
            memberCacheService.delAuthCodeCounter(telephone, codeScene, AUTH_CODE_COUNTER_FAIL);
            return true;
        }
        long failCount = memberCacheService.incrAuthCodeCounter(telephone, codeScene,
                AUTH_CODE_COUNTER_FAIL, AUTH_CODE_EXPIRE_SECONDS);
        if (failCount >= authCodeMaxVerifyFail) {
            //6 位数字只有 1e6 种组合，不限失败次数就能在有效期内跑完
            memberCacheService.delAuthCode(telephone, codeScene);
            memberCacheService.delAuthCodeCounter(telephone, codeScene, AUTH_CODE_COUNTER_FAIL);
            LOGGER.warn("验证码连续校验失败 {} 次，已作废该验证码 telephone_suffix={}", failCount, telephone.substring(telephone.length() - 4));
        }
        return false;
    }

}
