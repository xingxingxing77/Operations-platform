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
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.UmsMemberService;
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
        //验证验证码
        if(!verifyAuthCode(authCode,telephone)){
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
    public String generateAuthCode(String telephone) {
        if (StrUtil.isEmpty(telephone)) {
            Asserts.fail("请输入手机号");
        }
        //先卡最小间隔：incr 后不为 1 说明窗口内已经取过码
        long intervalCount = memberCacheService.incrAuthCodeCounter(telephone,
                AUTH_CODE_COUNTER_INTERVAL, authCodeSendIntervalSeconds);
        if (intervalCount > 1) {
            Asserts.fail("验证码发送过于频繁，请稍后再试");
        }
        long dailyCount = memberCacheService.incrAuthCodeCounter(telephone,
                AUTH_CODE_COUNTER_DAILY, AUTH_CODE_DAILY_WINDOW_SECONDS);
        if (dailyCount > authCodeDailyLimit) {
            Asserts.fail("该手机号获取验证码已达当日上限");
        }
        StringBuilder sb = new StringBuilder();
        for(int i=0;i<6;i++){
            sb.append(AUTH_CODE_RANDOM.nextInt(10));
        }
        memberCacheService.setAuthCode(telephone,sb.toString());
        return sb.toString();
    }

    @Override
    public void updatePassword(String telephone, String password, String authCode) {
        UmsMemberExample example = new UmsMemberExample();
        example.createCriteria().andPhoneEqualTo(telephone);
        List<UmsMember> memberList = memberMapper.selectByExample(example);
        if(CollectionUtils.isEmpty(memberList)){
            Asserts.fail("该账号不存在");
        }
        //验证验证码
        if(!verifyAuthCode(authCode,telephone)){
            Asserts.fail("验证码错误");
        }
        UmsMember umsMember = memberList.get(0);
        umsMember.setPassword(BCrypt.hashpw(password));
        memberMapper.updateByPrimaryKeySelective(umsMember);
        memberCacheService.delMember(umsMember.getId());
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
        if(member==null){
            Asserts.fail("找不到该用户！");
        }
        if (!BCrypt.checkpw(password, member.getPassword())) {
            Asserts.fail("密码不正确！");
        }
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

    //对输入的验证码进行校验
    private boolean verifyAuthCode(String authCode, String telephone){
        if(StringUtils.isEmpty(authCode) || StringUtils.isEmpty(telephone)){
            return false;
        }
        String realAuthCode = memberCacheService.getAuthCode(telephone);
        if (realAuthCode == null) {
            return false;
        }
        if (authCode.equals(realAuthCode)) {
            //一次性消费：不删的话同一个码在有效期内可反复用于重置密码
            memberCacheService.delAuthCode(telephone);
            memberCacheService.delAuthCodeCounter(telephone, AUTH_CODE_COUNTER_FAIL);
            return true;
        }
        long failCount = memberCacheService.incrAuthCodeCounter(telephone,
                AUTH_CODE_COUNTER_FAIL, AUTH_CODE_EXPIRE_SECONDS);
        if (failCount >= authCodeMaxVerifyFail) {
            //6 位数字只有 1e6 种组合，不限失败次数就能在 90s 有效期内跑完
            memberCacheService.delAuthCode(telephone);
            memberCacheService.delAuthCodeCounter(telephone, AUTH_CODE_COUNTER_FAIL);
            LOGGER.warn("验证码连续校验失败 {} 次，已作废该验证码 telephone:{}", failCount, telephone);
        }
        return false;
    }

}
