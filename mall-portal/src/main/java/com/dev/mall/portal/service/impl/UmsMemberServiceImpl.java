package com.dev.mall.portal.service.impl;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.UmsMemberLevelMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberExample;
import com.dev.mall.model.UmsMemberLevel;
import com.dev.mall.model.UmsMemberLevelExample;
import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.dto.MemberPasswordUpdateParam;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.util.AuthCodeDigest;
import com.dev.mall.portal.util.StpMemberUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.util.Date;
import java.util.List;

/**
 * 会员管理Service实现类
 */
@Service
public class UmsMemberServiceImpl implements UmsMemberService {
    private static final Logger LOGGER = LoggerFactory.getLogger(UmsMemberServiceImpl.class);
    /** 验证码是纯数字，必须用 CSPRNG：new Random() 的序列可由观测到的少量输出推测 */
    private static final SecureRandom AUTH_CODE_RANDOM = new SecureRandom();
    private static final String AUTH_CODE_COUNTER_INTERVAL = "sendInterval";
    private static final String AUTH_CODE_COUNTER_DAILY = "sendDaily";
    private static final String AUTH_CODE_COUNTER_FAIL = "verifyFail";
    /** 当日配额用滚动窗口实现（从第一次发送起算 24h），不是自然日 */
    private static final long AUTH_CODE_DAILY_WINDOW_SECONDS = 24 * 60 * 60L;
    @Autowired
    private UmsMemberMapper memberMapper;
    @Autowired
    private UmsMemberLevelMapper memberLevelMapper;
    @Autowired
    private UmsMemberCacheService memberCacheService;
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
    public String generateAuthCode(String telephone, String scene) {
        if (StrUtil.isEmpty(telephone)) {
            Asserts.fail("请输入手机号");
        }
        String codeScene = AuthCodeScene.normalize(scene);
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
        return plainCode;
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
        // 06 §4：改密之后，这个人手上"上一次的验证码"也不该还能用 ⇒ 全场景在途凭据一次清掉
        if (StrUtil.isNotEmpty(member.getPhone())) {
            memberCacheService.delAuthCodeAllScenes(member.getPhone());
        }
        int revoked = revokeSessions(member.getId(), Boolean.TRUE.equals(param.getKeepCurrentSession()));
        LOGGER.info("event=member_password_changed member_id={} scene=A result=success session_revoked={}",
                member.getId(), revoked);
    }

    /**
     * 口令强度（06 §7 的下限四条）。🔴 明确**不做**在线泄露口令库查询（HIBP 之类）：
     * 那是外部依赖 + 要把口令前缀出网，属「引入新风险换不确定收益」。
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
        List<String> tokens = StpMemberUtil.getTokenValueListByLoginId(memberId);
        if (CollectionUtils.isEmpty(tokens)) {
            return 0;
        }
        if (!keepCurrentSession) {
            int count = tokens.size();
            StpMemberUtil.logout(memberId);
            return count;
        }
        String current = StpMemberUtil.getTokenValue();
        int count = 0;
        for (String token : tokens) {
            if (token.equals(current)) {
                continue;
            }
            StpMemberUtil.logoutByTokenValue(token);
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
        return member;
    }

    @Override
    public UmsMember getCurrentMember() {
        UserDto userDto = (UserDto) StpMemberUtil.getSession().get(AuthConstant.STP_MEMBER_INFO);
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
    public void updateIntegration(Long id, Integer integration) {
        UmsMember record=new UmsMember();
        record.setId(id);
        record.setIntegration(integration);
        memberMapper.updateByPrimaryKeySelective(record);
        memberCacheService.delMember(id);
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
            LOGGER.warn("验证码连续校验失败 {} 次，已作废该验证码 telephone:{}", failCount, telephone);
        }
        return false;
    }

}
