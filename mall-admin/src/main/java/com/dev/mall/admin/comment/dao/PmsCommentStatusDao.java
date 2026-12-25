package com.dev.mall.admin.comment.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 评价显示状态的带守卫写入 DAO。
 *
 * <p>不用 MBG 生成的 {@code updateByPrimaryKeySelective}，因为它的 SQL 是
 * {@code UPDATE pms_comment SET show_status = ? WHERE id = ?}，而 mall-admin 的 JDBC 驱动
 * （Connector/J 缺省 {@code CLIENT_FOUND_ROWS}）对「值没变」的 UPDATE 返回的是匹配行数（1）
 * 而非变化行数（0），重复设置同一状态也会拿到 count=1，上层
 * 「{@code count == 0} ⇒ 409 + {@code COMMENT_STATUS_NOT_CHANGED}」的契约对
 * 「重复置同状态」这一情形永远不成立（修复前实测返回 200）。
 *
 * <p>做法是把守卫放进 {@code WHERE}（库里已有同形状的写法：{@code markPaidById} 的
 * {@code status=0} 条件、{@code OpsOrderCloseDao} 的 {@code expectStatus} CAS）：
 * {@code show_status IS NULL OR show_status <> 目标值} 条件不成立即 0 行，上层返回 409，且数据库零写入。
 * 这一个 0 行同时覆盖「id 不存在」（WHERE 匹配不到）与「重复置同一状态」两种情况。
 * 不要改用驱动配置 {@code useAffectedRows} 来解决：它一改，全应用所有按 {@code count>0} 判断的 SQL 语义都会变。
 */
public interface PmsCommentStatusDao {

    /**
     * 带守卫地更新显示状态；返回变化行数（0 = id 不存在 / 已是目标值 / 并发窗口里被其他请求改走）。
     *
     * @param id          pms_comment.id
     * @param showStatus  目标显示状态（0 不显示 / 1 显示）
     * @return 0 或 1（守卫不成立或行不存在都是 0；id 是主键，不会大于 1）
     */
    int updateShowStatusIfChanged(@Param("id") Long id, @Param("showStatus") Integer showStatus);
}
