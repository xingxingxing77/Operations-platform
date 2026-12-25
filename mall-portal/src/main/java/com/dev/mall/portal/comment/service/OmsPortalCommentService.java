package com.dev.mall.portal.comment.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.dto.CommentCreateParam;
import com.dev.mall.portal.comment.dto.CommentSummary;

import java.util.List;

/**
 * 商品评价服务
 */
public interface OmsPortalCommentService {

    /**
     * 提交评价。会员身份、昵称、头像一律由服务端获取，不取自入参
     */
    PmsComment create(CommentCreateParam param);

    /**
     * 按商品分页查看已通过审核的评价
     */
    CommonPage<PmsComment> list(Long productId, Integer pageSize, Integer pageNum);

    /**
     * 商品评价聚合：条数 / 均分 / 好评率 / 带图数，只算 {@code show_status=1}。
     * 没有可展示评价时返回 {@code null} 而不是 0（0 分与"没人评过"是两回事）。
     */
    CommentSummary summary(Long productId);

    /**
     * 我发过的评价，含尚未过审（{@code show_status=0}）的行——
     * 商详页那份只回过审的，买家看不见自己那条去哪了，这里刻意补上"审核中"。
     * memberId 只取自登录态（{@code getCurrentMember()} 未登录会抛 NotLoginException，表现为 HTTP 200 + code:401），
     * 不接受任何"传别人 id"的入口。
     */
    CommonPage<PmsComment> listMine(Integer pageSize, Integer pageNum);

    /**
     * 待评价的订单商品行（分页）。
     * "能不能评价"只有一份定义：与提交口共用 {@code PortalCommentDao.xml} 的 {@code commentablePredicate}，
     * 再叠"这条订单项还没评过"。列表里出现的每一行，提交口必定放行；不出现的行提交必定拒。
     */
    CommonPage<com.dev.mall.portal.comment.dto.PendingCommentItem> pendingList(Integer pageSize, Integer pageNum);

    /**
     * 给向量索引对齐用的只读全量（{@code show_status=1}，按 id 升序，不分页）。
     * 评价数据的服务间全量源就在这：对齐作业走服务间调用（{@code /internal/**} 内部凭据），
     * 而 C 端那份 {@code GET /comment/list/{productId}} 按商品分页、且匿名可达，都不适合当全量源。
     */
    List<PmsComment> listForIndex();
}
