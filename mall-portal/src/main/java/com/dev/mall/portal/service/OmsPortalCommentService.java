package com.dev.mall.portal.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.domain.CommentCreateParam;
import com.dev.mall.portal.domain.CommentSummary;

import java.util.List;

/**
 * 商品评价服务
 */
public interface OmsPortalCommentService {

    /**
     * 提交评价。会员身份、昵称、头像一律服务端取
     */
    PmsComment create(CommentCreateParam param);

    /**
     * 按商品分页查看已通过审核的评价
     */
    CommonPage<PmsComment> list(Long productId, Integer pageSize, Integer pageNum);

    /**
     * 商品评价聚合（批30 N-2）：条数 / 均分 / 好评率 / 带图数，只算 {@code show_status=1}。
     * 🔴 没有可展示评价时回 {@code null} 而不是 0（契约判据⑦：0 分与"没人评过"是两回事）。
     */
    CommentSummary summary(Long productId);

    /**
     * 批239 · P-42（G-2 第一把读口）：**我发过的评价**，含尚未过审（{@code show_status=0}）的行 ——
     * 商详页那条只回过审的，买家看不见自己那条去哪了，这里刻意补上"审核中"这格。
     * 🔴 memberId 只取自登录态（{@code getCurrentMember()} 未登录会抛 NotLoginException ⇒ HTTP 200 + code:401），
     * ⛔ 不接受任何"传别人 id"的入口。
     */
    CommonPage<PmsComment> listMine(Integer pageSize, Integer pageNum);

    /**
     * 批239 · P-42（G-2 第二把读口）：**待评价**的订单商品行（分页）。
     * 🔴 "能不能评价"只有一份定义：与提交口共用 {@code PortalCommentDao.xml} 的 {@code commentablePredicate}，
     *    再叠"这条订单项还没评过"。⇒ 列表里出现的每一行，提交口必定放行；不出现的行提交必定拒。
     */
    CommonPage<com.dev.mall.portal.domain.PendingCommentItem> pendingList(Integer pageSize, Integer pageNum);

    /**
     * 🔴 **给向量索引对齐用的只读全量**（`show_status=1`，按 id 升序，不分页）。
     * comment 面的源就在这：对齐作业是**服务间**调用（`/internal/**` 内部凭据，D41），
     * 而 C 端那份 `GET /comment/list/{productId}` 是**按商品**分的、还要匿名可达，都不适合当全量源。
     */
    List<PmsComment> listForIndex();
}
