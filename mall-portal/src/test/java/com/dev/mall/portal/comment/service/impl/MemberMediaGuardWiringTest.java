package com.dev.mall.portal.comment.service.impl;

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
import com.dev.mall.portal.comment.dao.PortalCommentDao;
import com.dev.mall.portal.comment.dto.CommentCreateParam;
import com.dev.mall.portal.comment.dto.CommentOrderItem;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnApplyParam;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.comment.service.impl.OmsPortalCommentServiceImpl;
import com.dev.mall.portal.aftersale.service.impl.OmsPortalOrderReturnApplyServiceImpl;
import com.dev.mall.portal.shared.util.MemberMediaKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import com.dev.mall.portal.comment.service.CommentAiService;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证图片地址守卫真的接在入库步骤之前。
 *
 * <p>{@code MemberMediaKeys} 的校验规则再严格，只要调用点没接上守卫、或守卫接在 insert 之后，
 * 评价/退货接口就仍然什么字符串都收。这种「规则存在不等于规则生效」的缺口，
 * 靠 {@code MemberMediaKeys} 本身的单测看不出来，因此在这里对着真实调用链断言：
 * 被拒时 mapper 一次都不被调用（而不是「报了错却也写进了库」）。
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
            // 评价提交后会触发 AI 分析；本测试只关心图片 key 守卫，这里注入一个什么都不做的替身
            // （生产环境由 Spring 注入真实 bean，不为了方便测试给生产代码加判空）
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
            // L1b 事实记录器默认关闭（mock.isEnabled()=false）
            ReflectionTestUtils.setField(service, "tradeFactRecorder",
                    Mockito.mock(com.dev.mall.portal.ops.component.TradeFactRecorder.class));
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
