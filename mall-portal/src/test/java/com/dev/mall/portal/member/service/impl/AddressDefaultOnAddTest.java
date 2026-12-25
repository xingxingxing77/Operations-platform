package com.dev.mall.portal.member.service.impl;

import com.dev.mall.portal.member.service.impl.UmsMemberReceiveAddressServiceImpl;

import com.dev.mall.mapper.UmsMemberReceiveAddressMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.model.UmsMemberReceiveAddressExample;
import com.dev.mall.portal.member.service.UmsMemberService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 新增收货地址（add）设为默认时必须先清除旧默认的单元测试。
 *
 * <p>缺陷形态：原先只有 update 路径会清旧默认（把原默认行的 default_status 从 1 改回 0），
 * add 直接插入，同一会员可以攒出多行 default_status=1。读取侧 {@code getDefault()} 已做确定化
 * （按 id 升序取第一条），所以不会立刻产生错误数据，但账面会脏。修复前核对过当时的真实库：
 * 15 行地址记录里还没有同一会员多默认的情况，缺陷可达但尚未触发。
 *
 * <p>测试形态与 {@code MemberCancelTest} 相同：用真实的 {@code UmsMemberReceiveAddressServiceImpl}，
 * memberService 与 addressMapper 打 Mockito 桩。设默认那条测试还用 InOrder 断言"先清后插"的
 * 顺序——顺序颠倒会在"插入失败重试"一类场景里丢掉旧默认行的唯一性语义。
 */
class AddressDefaultOnAddTest {

    private static final long MEMBER_ID = 7301L;

    private final UmsMemberReceiveAddressServiceImpl service = new UmsMemberReceiveAddressServiceImpl();

    private UmsMemberReceiveAddressMapper addressMapper;

    @BeforeEach
    void install() {
        UmsMemberService memberService = Mockito.mock(UmsMemberService.class);
        UmsMember me = new UmsMember();
        me.setId(MEMBER_ID);
        when(memberService.getCurrentMember()).thenReturn(me);

        addressMapper = Mockito.mock(UmsMemberReceiveAddressMapper.class);
        ReflectionTestUtils.setField(service, "memberService", memberService);
        ReflectionTestUtils.setField(service, "addressMapper", addressMapper);
    }

    private UmsMemberReceiveAddress address(Integer defaultStatus) {
        UmsMemberReceiveAddress a = new UmsMemberReceiveAddress();
        a.setName("it-name");
        a.setDefaultStatus(defaultStatus);
        return a;
    }

    /** 抓取"清旧默认"那笔 update 的记录与查询条件，并顺带断言记录的 defaultStatus 已写成 0。 */
    private UmsMemberReceiveAddressExample capturedClearExample() {
        ArgumentCaptor<UmsMemberReceiveAddress> rec = ArgumentCaptor.forClass(UmsMemberReceiveAddress.class);
        ArgumentCaptor<UmsMemberReceiveAddressExample> ex = ArgumentCaptor.forClass(UmsMemberReceiveAddressExample.class);
        verify(addressMapper).updateByExampleSelective(rec.capture(), ex.capture());
        assertThat(rec.getValue().getDefaultStatus()).as("清旧默认 = 写成 0").isEqualTo(0);
        return ex.getValue();
    }

    private static List<String> conditions(UmsMemberReceiveAddressExample ex) {
        return ex.getOredCriteria().get(0).getCriteria().stream()
                .map(c -> c.getCondition() + ":" + c.getValue())
                .collect(Collectors.toList());
    }

    @Test
    @DisplayName("批223 判据①（本体）：add 带 default_status=1 ⇒ 先清旧默认（0）再插入，条件钉 member_id 与 default_status=1")
    void addWithDefaultClearsOldDefaultFirst() {
        when(addressMapper.insert(any())).thenReturn(1);

        assertThat(service.add(address(1))).isEqualTo(1);

        assertThat(conditions(capturedClearExample()))
                .contains("member_id =:" + MEMBER_ID, "default_status =:1");
        verify(addressMapper, times(1)).insert(any());
        InOrder order = Mockito.inOrder(addressMapper);
        order.verify(addressMapper).updateByExampleSelective(any(), any());
        order.verify(addressMapper).insert(any());
    }

    @Test
    @DisplayName("批223 判据②（阳性对照的另一半）：add 不带默认 ⇒ 一笔都不清，照样插入")
    void addWithoutDefaultDoesNotTouchOthers() {
        when(addressMapper.insert(any())).thenReturn(1);

        assertThat(service.add(address(0))).isEqualTo(1);

        verify(addressMapper, never()).updateByExampleSelective(any(), any());
        verify(addressMapper, times(1)).insert(any());
    }

    @Test
    @DisplayName("批223 判据③：add 的 default_status 为 null ⇒ null 安全，不清、不抛，照插")
    void addWithNullStatusIsNullSafe() {
        when(addressMapper.insert(any())).thenReturn(1);

        assertThat(service.add(address(null))).isEqualTo(1);

        verify(addressMapper, never()).updateByExampleSelective(any(), any());
        verify(addressMapper, times(1)).insert(any());
    }

    @Test
    @DisplayName("批223 判据④（重构回归）：update 设默认仍先清旧默认再改自己（两笔 updateByExampleSelective，首笔是清）")
    void updateStillClearsOldDefault() {
        service.update(99L, address(1));

        ArgumentCaptor<UmsMemberReceiveAddress> rec = ArgumentCaptor.forClass(UmsMemberReceiveAddress.class);
        verify(addressMapper, times(2)).updateByExampleSelective(rec.capture(), any());
        assertThat(rec.getAllValues().get(0).getDefaultStatus()).as("首笔 = 清旧默认").isEqualTo(0);
    }

    @Test
    @DisplayName("批223 判据⑤：update 不带默认 ⇒ 只改自己，不清（清那笔 zero）")
    void updateWithoutDefaultDoesNotClear() {
        service.update(99L, address(0));

        ArgumentCaptor<UmsMemberReceiveAddress> rec = ArgumentCaptor.forClass(UmsMemberReceiveAddress.class);
        verify(addressMapper, times(1)).updateByExampleSelective(rec.capture(), any());
        assertThat(rec.getValue().getDefaultStatus()).isEqualTo(0);
    }
}
