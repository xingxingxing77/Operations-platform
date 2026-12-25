package com.dev.mall.portal.comment.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.PmsCommentMapper;
import com.dev.mall.model.PmsComment;
import com.dev.mall.model.PmsCommentExample;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.comment.dao.PortalCommentDao;
import com.dev.mall.portal.comment.dto.CommentCreateParam;
import com.dev.mall.portal.comment.dto.CommentOrderItem;
import com.dev.mall.portal.comment.dto.CommentSummary;
import com.dev.mall.portal.comment.service.OmsPortalCommentService;
import com.dev.mall.portal.comment.service.CommentAiService;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.shared.util.MemberMediaKeys;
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
            // 图片只收本账号上传出来的对象 key：若把入参原样 join 入库，
            // 商详页可能被塞进任意外链图/钓鱼链接。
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
        // 评价得成长值（等级特权 priviledge_comment）。幂等由上面那条唯一键保证：
        // 同一订单项重放会在 insert 抛 DuplicateKey，整个事务回滚，根本走不到这一行。
        memberService.rewardGrowthForComment(member.getId());
        // 评价入库提交之后再排队做 AI 分析（不阻塞本次提交；失败只留日志/计数，分析结果各列保持 NULL）
        commentAiService.analyzeAfterCommit(comment);
        return comment;
    }

    @Override
    public List<PmsComment> listForIndex() {
        PmsCommentExample example = new PmsCommentExample();
        example.createCriteria().andShowStatusEqualTo(1);
        example.setOrderByClause("id asc");
        // content 列在 MBG 里归到 BLOB，必须用 WithBLOBs 查询才带得出正文（否则正文为空，后续切块就成空块）
        return commentMapper.selectByExampleWithBLOBs(example);
    }

    @Override
    public CommentSummary summary(Long productId) {
        CommentSummary row = portalCommentDao.selectSummary(productId);
        // 聚合查询在没有任何评价时仍会返回一行（COUNT(*)=0、其余列为 NULL），必须按条数归一成 null，
        // 否则前端拿到 avgStar=null/0 会渲染成"0 分差评"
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
        // content 列在 MBG 里归到 BLOB，必须用 WithBLOBs 查询才带得出正文
        List<PmsComment> list = commentMapper.selectByExampleWithBLOBs(example);
        return CommonPage.restPage(list);
    }

    /**
     * 我的评价列表。走自定义 SQL（MBG 的 {@code PmsCommentExample} 没有 member_id 条件——
     * 该列与 order_item_id 是后来补加的，Example 未重新生成），并且不返回 {@code member_ip}。
     */
    @Override
    public CommonPage<PmsComment> listMine(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        return CommonPage.restPage(portalCommentDao.selectByMember(member.getId()));
    }

    /**
     * 待评价列表。可评价的判断条件与提交入口共用同一段 SQL（见 {@code PortalCommentDao.xml} 的
     * commentablePredicate），Java 侧不再重复实现一遍条件。
     */
    @Override
    public CommonPage<com.dev.mall.portal.comment.dto.PendingCommentItem> pendingList(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        return CommonPage.restPage(portalCommentDao.selectPendingOrderItems(member.getId()));
    }

    private String currentIp() {
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        return attributes == null ? null : attributes.getRequest().getRemoteAddr();
    }
}
