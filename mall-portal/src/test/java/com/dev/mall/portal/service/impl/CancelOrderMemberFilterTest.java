package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.portal.dao.PortalOrderDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 批125 · `docs/testing.md` §6 末最后一条挂账：`cancelOrder` 的**第二层（memberId 过滤）**。
 *
 * <p>两层模型：第一层 = HTTP 入口 `cancelUserOrder` 先 `checkOrderOwner`（本人校验，`OwnershipGuardIT` 已在网）；
 * 第二层 = {@code OmsPortalOrderServiceImpl:473-484} —— 即使有人绕过/将来新增入口，二参签名仍把 memberId
 * 并进 `OmsOrderExample` 的查询条件；查询命中空集就<b>提前返回</b>，库存/券/积分一律不动。
 *
 * <p>🔴 为什么只能单测直调：二参签名没有对外入口 —— HTTP 入口永远传「当前会员」，MQ 入口（`CancelOrderReceiver:22`）
 * 传 null ⇒ 黑盒构造不出「显式传一个不匹配的 memberId」这一输入（黑盒只能验第一层，见 `docs/testing.md` §6 末）。
 *
 * <p>形态：**零 Spring、零 DB、零 Docker**（A 档），真 `OmsPortalOrderServiceImpl` + 桩三个 DAO。
 * ⚠️ 本类钉的是「查询条件怎么拼 + 查询为空/并发抢输怎么收手」；SQL 本身（WHERE 由 MyBatis 按 Example 生成）
 * 是框架保证，不是本层被测物。
 */
class CancelOrderMemberFilterTest {

    private static final long ORDER_ID = 5021L;
    private static final long OWNER_MEMBER_ID = 111L;
    private static final long OTHER_MEMBER_ID = 999L;

    private final OmsPortalOrderServiceImpl service = new OmsPortalOrderServiceImpl();

    private OmsOrderMapper orderMapper;
    private OmsOrderItemMapper orderItemMapper;
    private PortalOrderDao portalOrderDao;

    @BeforeEach
    void install() {
        orderMapper = Mockito.mock(OmsOrderMapper.class);
        orderItemMapper = Mockito.mock(OmsOrderItemMapper.class);
        portalOrderDao = Mockito.mock(PortalOrderDao.class);
        ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "orderItemMapper", orderItemMapper);
        ReflectionTestUtils.setField(service, "portalOrderDao", portalOrderDao);
    }

    @Test
    @DisplayName("批125 判据①：显式传 memberId ⇒ 必须并进查询条件（第二层归属过滤真在拼）")
    void explicitMemberIdIsComposedIntoTheQuery() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of());

        service.cancelOrder(ORDER_ID, OTHER_MEMBER_ID);

        OmsOrderExample example = capturedQuery();
        assertThat(conditions(example))
                .as("四个条件：id + 待付款 + 未删除 + member_id")
                .containsExactlyInAnyOrder("id =", "status =", "delete_status =", "member_id =");
        assertThat(valueOf(example, "member_id ="))
                .as("传进来的 memberId 原样落进条件（不看会话、不做别的解释）")
                .isEqualTo(OTHER_MEMBER_ID);
    }

    @Test
    @DisplayName("批125 判据②（判据①的配对对照）：memberId=null（系统/MQ 路径）⇒ 条件里不得出现 member_id")
    void systemPathWithNullMemberIdKeepsQueryUnscoped() {
        when(orderMapper.selectByExample(any())).thenReturn(List.of());

        service.cancelOrder(ORDER_ID, null);

        OmsOrderExample example = capturedQuery();
        assertThat(conditions(example))
                .as("判据①能看见 member_id、这里看不见 ⇒ 捕获机制不是恒瞎；MQ 取消不能被锁死到某个会员")
                .containsExactlyInAnyOrder("id =", "status =", "delete_status =");
    }

    @Test
    @DisplayName("批125 判据③：查询空集 ⇒ 提前返回什么都不动；命中 ⇒ 只尝试状态 CAS，拿 0 行即收手")
    void emptyQueryShortCircuits_andMatchedOrderStopsAtMissedCas() {
        // ① 错会员被第二层过滤掉后，真实 SQL 的结局就是空集 ⇒ 连状态 CAS 都不许尝试
        when(orderMapper.selectByExample(any())).thenReturn(List.of());

        service.cancelOrder(ORDER_ID, OTHER_MEMBER_ID);

        verify(orderMapper, never()).updateByExampleSelective(any(), any());
        verifyNoInteractions(orderItemMapper, portalOrderDao);

        // ② 正向对照：查询命中（本人取消）⇒ 会尝试把状态 CAS 到 4；CAS 拿 0 行（并发已取消/已支付）则立刻收手
        OmsOrder hit = new OmsOrder();
        hit.setId(ORDER_ID);
        hit.setMemberId(OWNER_MEMBER_ID);
        hit.setStatus(0);
        when(orderMapper.selectByExample(any())).thenReturn(List.of(hit));
        when(orderMapper.updateByExampleSelective(any(), any())).thenReturn(0);

        service.cancelOrder(ORDER_ID, OWNER_MEMBER_ID);

        ArgumentCaptor<OmsOrder> record = ArgumentCaptor.forClass(OmsOrder.class);
        verify(orderMapper).updateByExampleSelective(record.capture(), any());
        assertThat(record.getValue().getStatus()).as("CAS 目标状态 = 4（已关闭）").isEqualTo(4);
        verifyNoInteractions(orderItemMapper, portalOrderDao);
    }

    private OmsOrderExample capturedQuery() {
        ArgumentCaptor<OmsOrderExample> captor = ArgumentCaptor.forClass(OmsOrderExample.class);
        verify(orderMapper).selectByExample(captor.capture());
        return captor.getValue();
    }

    private List<String> conditions(OmsOrderExample example) {
        return example.getOredCriteria().stream()
                .flatMap(criteria -> criteria.getCriteria().stream())
                .map(OmsOrderExample.Criterion::getCondition)
                .collect(Collectors.toList());
    }

    private Object valueOf(OmsOrderExample example, String condition) {
        return example.getOredCriteria().stream()
                .flatMap(criteria -> criteria.getCriteria().stream())
                .filter(criterion -> condition.equals(criterion.getCondition()))
                .map(OmsOrderExample.Criterion::getValue)
                .findFirst()
                .orElse(null);
    }
}