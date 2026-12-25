package com.dev.mall.portal.member.service.impl;

import com.dev.mall.portal.member.service.impl.UmsMemberServiceImpl;

import cn.dev33.satoken.exception.NotLoginException;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import com.dev.mall.mapper.UmsMemberMapper;
import com.dev.mall.mapper.UmsMemberReceiveAddressMapper;
import com.dev.mall.model.OmsCartItemExample;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.SmsCouponHistory;
import com.dev.mall.model.SmsCouponHistoryExample;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddressExample;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.member.dto.MemberCancelParam;
import com.dev.mall.portal.member.repository.MemberProductCollectionRepository;
import com.dev.mall.portal.member.repository.MemberReadHistoryRepository;
import com.dev.mall.portal.member.service.MemberSessionRevoker;
import com.dev.mall.portal.member.service.UmsMemberCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 会员自助注销（{@code UmsMemberServiceImpl.cancelMember}）的行为测试：纯 Mockito 单测，不启动 Spring，不连数据库。
 *
 * <p>测试形态与 {@code CancelOrderMemberFilterTest} 相同：使用真实的 {@code UmsMemberServiceImpl}，把全部
 * Mapper/DAO/缓存依赖替换为 Mockito 桩。唯一被替换的逻辑是「获取当前会员」——生产代码里它来自 sa-token
 * 会话（{@code getCurrentMember()} 内部走 {@code StpMemberUtil.getSession()}，纯单测没有该上下文），
 * 因此用测试子类把它固定成一个固定会员（或模拟未登录），其余逻辑全部走真实现。
 * 注销后「踢掉会话」经可注入的 {@link MemberSessionRevoker} 断言，生产语义未改。
 *
 * <p>每个否定路径都配有对应的肯定对照：口令错时不动任何表，而口令正确的用例证明口令对时确实写入；
 * 订单删除入口零调用，而订单收件人脱敏的 UPDATE 确实发生。
 */
class MemberCancelTest {

    private static final long MEMBER_ID = 7001L;
    private static final String SEED_PASSWORD = "seedPass-1";
    private static final String SEED_PHONE = "13800000000";

    /** 只重写「获取当前会员」：返回固定会员，{@code loggedIn=false} 时抛未登录异常；其余方法走真实现。 */
    private static final class FixedIdentityService extends UmsMemberServiceImpl {
        private final UmsMember me;
        private final boolean loggedIn;

        FixedIdentityService(UmsMember me, boolean loggedIn) {
            this.me = me;
            this.loggedIn = loggedIn;
        }

        @Override
        public UmsMember getCurrentMember() {
            if (!loggedIn) {
                throw new NotLoginException("会话缺少会员信息", "memberLogin", NotLoginException.INVALID_TOKEN);
            }
            return me;
        }
    }

    private UmsMember member;
    private String originalHash;
    private UmsMemberMapper memberMapper;
    private OmsOrderMapper orderMapper;
    private OmsOrderItemMapper orderItemMapper;
    private OmsCartItemMapper cartItemMapper;
    private UmsMemberReceiveAddressMapper addressMapper;
    private SmsCouponHistoryMapper couponHistoryMapper;
    private PortalCouponDao portalCouponDao;
    private MemberProductCollectionRepository productCollectionRepository;
    private MemberReadHistoryRepository readHistoryRepository;
    private MemberSessionRevoker sessionRevoker;
    private UmsMemberCacheService cacheService;

    @BeforeEach
    void install() {
        member = new UmsMember();
        member.setId(MEMBER_ID);
        member.setUsername("alice");
        member.setPhone(SEED_PHONE);
        member.setNickname("Alice");
        member.setIcon("https://localhost:9000/mall/icon/alice.png");
        member.setPersonalizedSignature("hi");
        member.setPassword(BCrypt.hashpw(SEED_PASSWORD));
        member.setStatus(1);
        originalHash = member.getPassword();

        memberMapper = Mockito.mock(UmsMemberMapper.class);
        orderMapper = Mockito.mock(OmsOrderMapper.class);
        orderItemMapper = Mockito.mock(OmsOrderItemMapper.class);
        cartItemMapper = Mockito.mock(OmsCartItemMapper.class);
        addressMapper = Mockito.mock(UmsMemberReceiveAddressMapper.class);
        couponHistoryMapper = Mockito.mock(SmsCouponHistoryMapper.class);
        portalCouponDao = Mockito.mock(PortalCouponDao.class);
        productCollectionRepository = Mockito.mock(MemberProductCollectionRepository.class);
        readHistoryRepository = Mockito.mock(MemberReadHistoryRepository.class);
        sessionRevoker = Mockito.mock(MemberSessionRevoker.class);
        cacheService = Mockito.mock(UmsMemberCacheService.class);

        when(memberMapper.selectByPrimaryKey(MEMBER_ID)).thenReturn(member);
        when(couponHistoryMapper.selectByExample(any())).thenReturn(List.of());
        when(sessionRevoker.tokensOf(MEMBER_ID)).thenReturn(List.of("token-a", "token-b"));
    }

    private UmsMemberServiceImpl service(boolean loggedIn) {
        UmsMemberServiceImpl svc = new FixedIdentityService(member, loggedIn);
        ReflectionTestUtils.setField(svc, "memberMapper", memberMapper);
        ReflectionTestUtils.setField(svc, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(svc, "orderItemMapper", orderItemMapper);
        ReflectionTestUtils.setField(svc, "cartItemMapper", cartItemMapper);
        ReflectionTestUtils.setField(svc, "memberReceiveAddressMapper", addressMapper);
        ReflectionTestUtils.setField(svc, "couponHistoryMapper", couponHistoryMapper);
        ReflectionTestUtils.setField(svc, "portalCouponDao", portalCouponDao);
        ReflectionTestUtils.setField(svc, "productCollectionRepository", productCollectionRepository);
        ReflectionTestUtils.setField(svc, "readHistoryRepository", readHistoryRepository);
        ReflectionTestUtils.setField(svc, "sessionRevoker", sessionRevoker);
        ReflectionTestUtils.setField(svc, "memberCacheService", cacheService);
        return svc;
    }

    private static MemberCancelParam param(String password, Boolean confirm) {
        MemberCancelParam p = new MemberCancelParam();
        p.setPassword(password);
        p.setConfirm(confirm);
        return p;
    }

    // ===== 确认强度 =====

    @Test
    @DisplayName("confirm 非 true ⇒ 拒（短信通道未配时的显式确认），且不动任何表")
    void missingConfirmIsRejected() {
        assertThatThrownBy(() -> service(true).cancelMember(param(SEED_PASSWORD, null)))
                .isInstanceOf(ApiException.class).hasMessage("请确认注销账号");
        assertThatThrownBy(() -> service(true).cancelMember(param(SEED_PASSWORD, Boolean.FALSE)))
                .isInstanceOf(ApiException.class).hasMessage("请确认注销账号");
        assertNothingTouched();
    }

    @Test
    @DisplayName("口令为空 ⇒ 拒，且不动任何表")
    void blankPasswordIsRejected() {
        assertThatThrownBy(() -> service(true).cancelMember(param(null, Boolean.TRUE)))
                .isInstanceOf(ApiException.class).hasMessage("请输入密码以确认注销");
        assertNothingTouched();
    }

    @Test
    @DisplayName("口令错 ⇒ 拒，且不动任何表（阳性对照见 correctPassword…：口令对才动）")
    void wrongPasswordIsRejectedWithoutTouchingAnything() {
        assertThatThrownBy(() -> service(true).cancelMember(param("not-the-password", Boolean.TRUE)))
                .isInstanceOf(ApiException.class).hasMessage("密码不正确");
        assertNothingTouched();
    }

    @Test
    @DisplayName("无登录态（会话取不到会员）⇒ 拒，且不动任何表")
    void noLoginStateIsRejected() {
        assertThatThrownBy(() -> service(false).cancelMember(param(SEED_PASSWORD, Boolean.TRUE)))
                .isInstanceOf(NotLoginException.class);
        verify(memberMapper, never()).updateByPrimaryKey(any());
        assertNothingTouched();
    }

    // ===== 口令对：软删 + 匿名化 =====

    @Test
    @DisplayName("口令对 ⇒ 会员行软删（status 置禁用）+ PII 匿名化（username/phone/nickname/icon/signature/password）")
    void correctPasswordSoftDeletesAndAnonymizes() {
        service(true).cancelMember(param(SEED_PASSWORD, Boolean.TRUE));

        ArgumentCaptor<UmsMember> captor = ArgumentCaptor.forClass(UmsMember.class);
        verify(memberMapper).updateByPrimaryKey(captor.capture());
        UmsMember written = captor.getValue();

        assertThat(written.getId()).isEqualTo(MEMBER_ID);
        assertThat(written.getUsername()).as("username 改写为 deleted_<id>").isEqualTo("deleted_" + MEMBER_ID);
        assertThat(written.getPhone()).as("🔴 手机号必须落 NULL —— 不在库里可读").isNull();
        assertThat(written.getIcon()).isNull();
        assertThat(written.getPersonalizedSignature()).isNull();
        assertThat(written.getNickname()).isEqualTo("已注销");
        assertThat(written.getStatus())
                .as("🔴 0 = 禁用（本仓 status 语义 0->禁用/1->启用）；口径文本写「置 1」是启用，见交付报告")
                .isEqualTo(0);
        assertThat(written.getPassword()).as("散列被换成新的不可用占位").isNotEqualTo(originalHash);
        assertThat(BCrypt.checkpw(SEED_PASSWORD, written.getPassword())).as("原密码再也验不过").isFalse();
    }

    @Test
    @DisplayName("订单表未被触碰（两个 delete 入口零调用 + 订单项零交互）；仅脱敏收件人三字段（UPDATE 真发生）")
    void orderTablesAreKeptAndOnlyReceiverIsMasked() {
        service(true).cancelMember(param(SEED_PASSWORD, Boolean.TRUE));

        // 订单的两个删除入口一次都不许被调用，订单项 Mapper 不允许有任何交互
        verify(orderMapper, never()).deleteByPrimaryKey(any());
        verify(orderMapper, never()).deleteByExample(any());
        verifyNoInteractions(orderItemMapper);

        // 肯定对照：脱敏确实发生（是 UPDATE 而不是 DELETE），收件人三字段都被置成占位值
        ArgumentCaptor<OmsOrder> rowCaptor = ArgumentCaptor.forClass(OmsOrder.class);
        ArgumentCaptor<OmsOrderExample> exCaptor = ArgumentCaptor.forClass(OmsOrderExample.class);
        verify(orderMapper).updateByExampleSelective(rowCaptor.capture(), exCaptor.capture());
        assertThat(rowCaptor.getValue().getReceiverName()).isEqualTo("已注销");
        assertThat(rowCaptor.getValue().getReceiverPhone()).isEqualTo("00000000000");
        assertThat(rowCaptor.getValue().getReceiverDetailAddress()).isEqualTo("已注销");
        assertThat(rowCaptor.getValue().getMemberUsername())
                .as("批232：member_username 一并遮（alice → a***），member_id 不动").isEqualTo("a***");
        assertThat(memberIdOfOrderExample(exCaptor.getValue()))
                .as("脱敏只许打到本人订单 ⇒ 条件必须带 member_id").isEqualTo(MEMBER_ID);
    }

    // ===== 随号删除 + 券回退 =====

    @Test
    @DisplayName("随号数据各删一次（购物车/地址/收藏/历史/券历史）；券名额按每条历史各回退一次")
    void cascadeDeletesAndRollsBackCouponCounts() {
        // 同一张券（10）领了两张，另一张券（20）一张 —— 回退次数必须按 history 条数计
        SmsCouponHistory h1 = history(1L, 10L);
        SmsCouponHistory h2 = history(2L, 10L);
        SmsCouponHistory h3 = history(3L, 20L);
        when(couponHistoryMapper.selectByExample(any())).thenReturn(List.of(h1, h2, h3));

        service(true).cancelMember(param(SEED_PASSWORD, Boolean.TRUE));

        verify(cartItemMapper, times(1)).deleteByExample(any());
        verify(addressMapper, times(1)).deleteByExample(any());
        verify(productCollectionRepository, times(1)).deleteAllByMemberId(MEMBER_ID);
        verify(readHistoryRepository, times(1)).deleteAllByMemberId(MEMBER_ID);
        verify(couponHistoryMapper, times(1)).deleteByExample(any());

        verify(portalCouponDao, times(2)).rollbackCountsOnHistoryDelete(10L);
        verify(portalCouponDao, times(1)).rollbackCountsOnHistoryDelete(20L);

        // 删除条件必须带 member_id（否则会删到别人的行）
        ArgumentCaptor<OmsCartItemExample> cartCaptor = ArgumentCaptor.forClass(OmsCartItemExample.class);
        verify(cartItemMapper).deleteByExample(cartCaptor.capture());
        assertThat(memberIdOfCartExample(cartCaptor.getValue())).isEqualTo(MEMBER_ID);

        ArgumentCaptor<UmsMemberReceiveAddressExample> addrCaptor =
                ArgumentCaptor.forClass(UmsMemberReceiveAddressExample.class);
        verify(addressMapper).deleteByExample(addrCaptor.capture());
        assertThat(memberIdOfAddressExample(addrCaptor.getValue())).isEqualTo(MEMBER_ID);

        ArgumentCaptor<SmsCouponHistoryExample> historyCaptor =
                ArgumentCaptor.forClass(SmsCouponHistoryExample.class);
        verify(couponHistoryMapper).deleteByExample(historyCaptor.capture());
        assertThat(memberIdOfHistoryExample(historyCaptor.getValue())).isEqualTo(MEMBER_ID);
    }

    // ===== 会话 =====

    @Test
    @DisplayName("注销成功后：会员缓存失效 + 踢掉该会员全部会话（不保留当前会话）")
    void sessionIsRevokedAndCacheInvalidated() {
        service(true).cancelMember(param(SEED_PASSWORD, Boolean.TRUE));

        verify(cacheService).delMember(MEMBER_ID);
        verify(sessionRevoker).revokeAll(MEMBER_ID);
        verify(sessionRevoker, never()).revokeByToken(any());
    }

    // ===== 辅助方法 =====

    private static SmsCouponHistory history(Long id, Long couponId) {
        SmsCouponHistory h = new SmsCouponHistory();
        h.setId(id);
        h.setMemberId(MEMBER_ID);
        h.setCouponId(couponId);
        return h;
    }

    /** 用户名遮罩的边界：保留首字符补 ***，单字符也保留；空串与 null 返回 ***，不允许抛出异常。 */
    @Test
    @DisplayName("批232：「遮」的边 —— 留首字符 + ***；空/缺回 ***（charAt 不许抛出）")
    void usernameMaskEdges() {
        assertThat(UmsMemberServiceImpl.maskUsername("alice")).isEqualTo("a***");
        assertThat(UmsMemberServiceImpl.maskUsername("b1probea")).isEqualTo("b***");
        assertThat(UmsMemberServiceImpl.maskUsername("a")).isEqualTo("a***");
        assertThat(UmsMemberServiceImpl.maskUsername("")).isEqualTo("***");
        assertThat(UmsMemberServiceImpl.maskUsername(null)).isEqualTo("***");
    }

    /** 被拒绝路径的公共断言：会员行不做整行回写，且所有下游协作方零交互（memberMapper 的读不在此列；对它的写回已在未登录用例中单独断言 never）。 */
    private void assertNothingTouched() {
        verify(memberMapper, never()).updateByPrimaryKey(any());
        verifyNoInteractions(orderMapper, orderItemMapper, cartItemMapper, addressMapper, couponHistoryMapper,
                portalCouponDao, productCollectionRepository, readHistoryRepository, sessionRevoker, cacheService);
    }

    private static List<String> conditionsOf(OmsOrderExample example) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getCriteria().stream())
                .map(OmsOrderExample.Criterion::getCondition)
                .collect(Collectors.toList());
    }

    private static Object valueOf(OmsOrderExample example, String condition) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getCriteria().stream())
                .filter(cr -> condition.equals(cr.getCondition()))
                .map(OmsOrderExample.Criterion::getValue)
                .findFirst().orElse(null);
    }

    private static Long memberIdOfOrderExample(OmsOrderExample example) {
        assertThat(conditionsOf(example)).contains("member_id =");
        return (Long) valueOf(example, "member_id =");
    }

    private static Long memberIdOfCartExample(OmsCartItemExample example) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getCriteria().stream())
                .filter(cr -> "member_id =".equals(cr.getCondition()))
                .map(cr -> (Long) cr.getValue())
                .findFirst().orElse(null);
    }

    private static Long memberIdOfAddressExample(UmsMemberReceiveAddressExample example) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getCriteria().stream())
                .filter(cr -> "member_id =".equals(cr.getCondition()))
                .map(cr -> (Long) cr.getValue())
                .findFirst().orElse(null);
    }

    private static Long memberIdOfHistoryExample(SmsCouponHistoryExample example) {
        return example.getOredCriteria().stream()
                .flatMap(c -> c.getCriteria().stream())
                .filter(cr -> "member_id =".equals(cr.getCondition()))
                .map(cr -> (Long) cr.getValue())
                .findFirst().orElse(null);
    }
}
