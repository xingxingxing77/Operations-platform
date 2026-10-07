package com.dev.mall.portal.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.PmsCommentMapper;
import com.dev.mall.model.PmsComment;
import com.dev.mall.model.PmsCommentExample;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dao.PortalCommentDao;
import com.dev.mall.portal.domain.CommentCreateParam;
import com.dev.mall.portal.domain.CommentOrderItem;
import com.dev.mall.portal.domain.CommentSummary;
import com.dev.mall.portal.service.OmsPortalCommentService;
import com.dev.mall.portal.service.CommentAiService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.util.MemberMediaKeys;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;
import java.util.List;

/**
 * 商品评价实现。身份、昵称、头像全部取自登录会员，不接受前端传入；
 * 「一人一单一条」由 pms_comment.uk_order_item 唯一索引兜底，应用层查重只是给个更友好的提示。
 */
@Service
public class OmsPortalCommentServiceImpl implements OmsPortalCommentService {

    @Autowired
    private PmsCommentMapper commentMapper;
    @Autowired
    private PortalCommentDao portalCommentDao;
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private CommentAiService commentAiService;

    @Override
    @Transactional
    public PmsComment create(CommentCreateParam param) {
        UmsMember member = memberService.getCurrentMember();
        CommentOrderItem orderItem = portalCommentDao.selectOrderItemForComment(param.getOrderItemId(), member.getId());
        if (orderItem == null) {
            Asserts.fail("该订单项不可评价：不属于当前会员，或订单未支付/已取消");
        }
        PmsComment comment = new PmsComment();
        comment.setProductId(orderItem.getProductId());
        comment.setMemberId(member.getId());
        comment.setOrderItemId(orderItem.getOrderItemId());
        comment.setProductName(orderItem.getProductName());
        comment.setProductAttribute(orderItem.getProductAttribute());
        comment.setMemberNickName(member.getNickname());
        comment.setMemberIcon(member.getIcon());
        comment.setStar(param.getStar());
        comment.setContent(param.getContent());
        if (param.getPics() != null && !param.getPics().isEmpty()) {
            // 🔴 批29 乙组 Q1-c（不补这道，上传口等于白开）：改前这里就是 String.join 原样入库，
            // 元素塞什么存什么 ⇒ 商详页能被塞进任意外链图/钓鱼链接。现在只收本账号上传出来的对象 key。
            MemberMediaKeys.assertOwnedKeys(param.getPics(), member.getId());
            comment.setPics(String.join(",", param.getPics()));
        }
        comment.setMemberIp(currentIp());
        comment.setCreateTime(new Date());
        comment.setShowStatus(1);
        comment.setCollectCouont(0);
        comment.setReadCount(0);
        comment.setReplayCount(0);
        try {
            commentMapper.insertSelective(comment);
        } catch (DuplicateKeyException e) {
            Asserts.fail("该订单项已评价过");
        }
        // P-23（2026-09-30 批79）：评价得成长值（等级特权 priviledge_comment 那条承诺）。
        // 🔴 幂等由上面那条唯一键给：同一订单项重放会在 insert 抛 DuplicateKey ⇒ 整事务回滚 ⇒ 这行根本走不到。
        memberService.rewardGrowthForComment(member.getId());
        // A5：**提交之后**排队做分析（不阻塞本次提交；失败只留日志/计数，六列保持 NULL）
        commentAiService.analyzeAfterCommit(comment);
        return comment;
    }

    @Override
    public List<PmsComment> listForIndex() {
        PmsCommentExample example = new PmsCommentExample();
        example.createCriteria().andShowStatusEqualTo(1);
        example.setOrderByClause("id asc");
        // content 在 BLOB 列 ⇒ 必须 WithBLOBs，否则正文取不出来（切块就成空块）
        return commentMapper.selectByExampleWithBLOBs(example);
    }

    @Override
    public CommentSummary summary(Long productId) {
        CommentSummary row = portalCommentDao.selectSummary(productId);
        // 🔴 聚合在"零行"时仍会回来一行（COUNT(*)=0、其余列为 NULL）⇒ 必须按条数翻成 null，
        // 否则前端拿到 avgStar=null/0 会渲染成"0 分差评"（判据⑦）
        if (row == null || row.getCommentCount() == null || row.getCommentCount() == 0) {
            return null;
        }
        return row;
    }

    @Override
    public CommonPage<PmsComment> list(Long productId, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        PmsCommentExample example = new PmsCommentExample();
        example.createCriteria().andProductIdEqualTo(productId).andShowStatusEqualTo(1);
        example.setOrderByClause("create_time desc");
        // content 在 MBG 里归到 BLOB 列，必须用 WithBLOBs 才带得出正文
        List<PmsComment> list = commentMapper.selectByExampleWithBLOBs(example);
        return CommonPage.restPage(list);
    }

    /**
     * 批239 · P-42（G-2）：我的评价。走自定义 SQL（MBG 的 {@code PmsCommentExample} 里**没有** member_id 条件——
     * 那一列与 order_item_id 是后加的、Example 没重生成），并且 ⛔ 不回 {@code member_ip}。
     */
    @Override
    public CommonPage<PmsComment> listMine(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        return CommonPage.restPage(portalCommentDao.selectByMember(member.getId()));
    }

    /**
     * 批239 · P-42（G-2）：待评价列表。判据与提交口同源（见 {@code PortalCommentDao.xml} 的 commentablePredicate），
     * Java 侧一行条件都不再抄一遍。
     */
    @Override
    public CommonPage<com.dev.mall.portal.domain.PendingCommentItem> pendingList(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        return CommonPage.restPage(portalCommentDao.selectPendingOrderItems(member.getId()));
    }

    private String currentIp() {
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        return attributes == null ? null : attributes.getRequest().getRemoteAddr();
    }
}
