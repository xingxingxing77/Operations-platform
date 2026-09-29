package com.dev.mall.portal;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.PmsCommentMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.PmsComment;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dao.PortalCommentDao;
import com.dev.mall.portal.domain.CommentCreateParam;
import com.dev.mall.portal.domain.CommentOrderItem;
import com.dev.mall.portal.domain.OmsOrderReturnApplyParam;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.service.impl.OmsPortalCommentServiceImpl;
import com.dev.mall.portal.service.impl.OmsPortalOrderReturnApplyServiceImpl;
import com.dev.mall.portal.util.MemberMediaKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import com.dev.mall.portal.service.CommentAiService;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 证明守卫<b>真的接在入库那一步之前</b>（批29 乙组 Q1-c）。
 *
 * <p>🔴 为什么单独立一份：{@code MemberMediaKeys} 的规则再严，只要调用点没接上或接在 insert 之后，
 * 评价/退货接口就仍然"什么字符串都收"。这类"规则存在 ≠ 规则生效"的缺口，靠读 util 的单测是看不见的。
 * 两个用例各自断一次：<b>被拒时 mapper 一次都没被调用</b>（不是"拒了但也写进去了"）。
 */
class MemberMediaGuardWiringTest {

    private static final long MEMBER_ID = 8801L;
    private static final String BAD_URL = "http://evil.example.com/phishing.png";

    private static UmsMember member() {
        UmsMember m = new UmsMember();
        m.setId(MEMBER_ID);
        m.setUsername("it_media_user");
        m.setNickname("it_media_user");
        return m;
    }

    private static String ownKey() {
        return MemberMediaKeys.objectName(MEMBER_ID, "png");
    }

    @Nested
    @DisplayName("评价 pics（OmsPortalCommentServiceImpl.create）")
    class CommentPics {

        private PmsCommentMapper commentMapper;
        private OmsPortalCommentServiceImpl service;

        private OmsPortalCommentServiceImpl givenService() {
            UmsMemberService memberService = Mockito.mock(UmsMemberService.class);
            Mockito.when(memberService.getCurrentMember()).thenReturn(member());
            PortalCommentDao dao = Mockito.mock(PortalCommentDao.class);
            CommentOrderItem item = new CommentOrderItem();
            item.setOrderItemId(7001L);
            item.setProductId(70L);
            item.setProductName("it product");
            item.setProductAttribute("黑色");
            Mockito.when(dao.selectOrderItemForComment(7001L, MEMBER_ID)).thenReturn(item);
            commentMapper = Mockito.mock(PmsCommentMapper.class);

            service = new OmsPortalCommentServiceImpl();
            ReflectionTestUtils.setField(service, "memberService", memberService);
            ReflectionTestUtils.setField(service, "portalCommentDao", dao);
            ReflectionTestUtils.setField(service, "commentMapper", commentMapper);
            // A5：评价提交后会触发分析 ⇒ 这个单测只关心「图片 key 守卫」，给一个什么都不做的替身
            // （production 里它是 Spring 注入的真 bean；⛔ 不给生产代码加防身判空来迁就测试）
            ReflectionTestUtils.setField(service, "commentAiService", new CommentAiService(null, "", "", 1, 1, 1));
            return service;
        }

        private CommentCreateParam param(List<String> pics) {
            CommentCreateParam p = new CommentCreateParam();
            p.setOrderItemId(7001L);
            p.setStar(5);
            p.setContent("好用");
            p.setPics(pics);
            return p;
        }

        @Test
        @DisplayName("塞任意外链 ⇒ 拒，且 insertSelective 一次都没被调用（改前这里 String.join 原样入库）")
        void foreignUrlIsRejectedBeforeInsert() {
            assertThatThrownBy(() -> givenService().create(param(List.of(ownKey(), BAD_URL))))
                    .isInstanceOf(ApiException.class)
                    .hasMessage("图片地址不合法：只允许引用本账号上传的图片");
            Mockito.verify(commentMapper, Mockito.never()).insertSelective(Mockito.any());
        }

        @Test
        @DisplayName("别人的同形状 key ⇒ 同样拒（光看前缀像不像挡不住）")
        void otherMembersKeyIsRejected() {
            assertThatThrownBy(() -> givenService().create(param(List.of(MemberMediaKeys.objectName(9999L, "png")))))
                    .isInstanceOf(ApiException.class);
            Mockito.verify(commentMapper, Mockito.never()).insertSelective(Mockito.any());
        }

        @Test
        @DisplayName("阳性对照：自己的 key 放行，且入库值是逗号拼接的 key（不是 URL —— Q1-d）")
        void ownKeysAreStoredAsCsvOfKeys() {
            String first = MemberMediaKeys.objectName(MEMBER_ID, "png");
            String second = MemberMediaKeys.objectName(MEMBER_ID, "jpg");
            givenService().create(param(List.of(first, second)));

            ArgumentCaptor<PmsComment> captor = ArgumentCaptor.forClass(PmsComment.class);
            Mockito.verify(commentMapper).insertSelective(captor.capture());
            assertThat(captor.getValue().getPics()).isEqualTo(first + "," + second);
            assertThat(captor.getValue().getPics()).doesNotContain("http");
        }

        @Test
        @DisplayName("不带图的评价照旧能发（守卫不能把主流程挡死）")
        void nullAndEmptyPicsStillCreateComment() {
            OmsPortalCommentServiceImpl svc = givenService(); // 只装配一次：两次调用要落在同一个 mock 上才数得清
            svc.create(param(null));
            svc.create(param(List.of()));
            Mockito.verify(commentMapper, Mockito.times(2)).insertSelective(Mockito.any());
        }
    }

    @Nested
    @DisplayName("退货凭证 proofPics（OmsPortalOrderReturnApplyServiceImpl.create）")
    class ReturnProof {

        private OmsOrderReturnApplyMapper returnApplyMapper;
        private OmsPortalOrderReturnApplyServiceImpl service;

        private OmsPortalOrderReturnApplyServiceImpl givenService() {
            UmsMemberService memberService = Mockito.mock(UmsMemberService.class);
            Mockito.when(memberService.getCurrentMember()).thenReturn(member());

            OmsOrder order = new OmsOrder();
            order.setId(9001L);
            order.setMemberId(MEMBER_ID);
            order.setOrderSn("it-media-sn");
            order.setStatus(2);
            order.setDeleteStatus(0);
            order.setPayAmount(new BigDecimal("19.90"));
            OmsOrderMapper orderMapper = Mockito.mock(OmsOrderMapper.class);
            Mockito.when(orderMapper.selectByPrimaryKey(9001L)).thenReturn(order);

            OmsOrderItem item = new OmsOrderItem();
            item.setId(9101L);
            item.setProductId(70L);
            item.setProductName("it product");
            item.setProductQuantity(1);
            item.setProductPrice(new BigDecimal("19.90"));
            item.setRealAmount(new BigDecimal("19.90"));
            OmsOrderItemMapper orderItemMapper = Mockito.mock(OmsOrderItemMapper.class);
            Mockito.when(orderItemMapper.selectByExample(Mockito.any())).thenReturn(List.of(item));

            returnApplyMapper = Mockito.mock(OmsOrderReturnApplyMapper.class);
            Mockito.when(returnApplyMapper.countByExample(Mockito.any())).thenReturn(0L);

            service = new OmsPortalOrderReturnApplyServiceImpl();
            ReflectionTestUtils.setField(service, "memberService", memberService);
            ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
            ReflectionTestUtils.setField(service, "orderItemMapper", orderItemMapper);
            ReflectionTestUtils.setField(service, "returnApplyMapper", returnApplyMapper);
            return service;
        }

        private OmsOrderReturnApplyParam param(String proofPics) {
            OmsOrderReturnApplyParam p = new OmsOrderReturnApplyParam();
            p.setOrderId(9001L);
            p.setProductId(70L);
            p.setReturnName("张三");
            p.setReturnPhone("19900007777");
            p.setReason("质量问题");
            p.setDescription("角被压坏");
            p.setProofPics(proofPics);
            return p;
        }

        @Test
        @DisplayName("凭证串里有一个外链 ⇒ 整条申请被拒，且 insert 没发生")
        void foreignProofUrlIsRejectedBeforeInsert() {
            assertThatThrownBy(() -> givenService().create(param(ownKey() + "," + BAD_URL)))
                    .isInstanceOf(ApiException.class)
                    .hasMessage("图片地址不合法：只允许引用本账号上传的图片");
            Mockito.verify(returnApplyMapper, Mockito.never()).insert(Mockito.any());
        }

        @Test
        @DisplayName("阳性对照：自己的 key 原样入库；没传凭证也照旧能申请")
        void ownKeysAreStored() {
            OmsPortalOrderReturnApplyServiceImpl svc = givenService(); // 同上：两次 create 要落在同一个 mock 上
            String key = ownKey();
            svc.create(param(key));
            ArgumentCaptor<OmsOrderReturnApply> captor = ArgumentCaptor.forClass(OmsOrderReturnApply.class);
            Mockito.verify(returnApplyMapper).insert(captor.capture());
            assertThat(captor.getValue().getProofPics()).isEqualTo(key);

            svc.create(param(""));
            Mockito.verify(returnApplyMapper, Mockito.times(2)).insert(Mockito.any());
        }
    }
}
