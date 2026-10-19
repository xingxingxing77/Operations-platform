package com.dev.mall.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 评价显示状态的**带守卫写入** DAO（04 §H-4 · 2026-10-19 MO-M2c 实施）。
 *
 * <p>为什么不用 MBG 的 {@code updateByPrimaryKeySelective}：那条生成的 SQL 是
 * {@code UPDATE pms_comment SET show_status = ? WHERE id = ?} —— 而 mall-admin 的 JDBC 驱动
 * （Connector/J 缺省 {@code CLIENT_FOUND_ROWS}）对「值没变」的 UPDATE 回的是**匹配行数（1）**
 * 而不是**变化行数（0））⇒ 重复置同一状态会拿到 count=1，契约的
 * 「{@code count == 0} ⇒ 409 + {@code COMMENT_STATUS_NOT_CHANGED}」第二发（重复置同状态）
 * 永远不成立（实测：改前回 200）。
 *
 * <p>处置 = 把守卫放进 {@code WHERE}（本仓成例：{@code markPaidById} 的 {@code status=0} 闸、
 * {@code OpsOrderCloseDao} 的 {@code expectStatus} CAS、{@code SkuDeleteGuardIT} 的
 * 「先查再删会给并发下单留窗口」注释，全是这一形状）：
 * {@code show_status IS NULL OR show_status <> 目标值} 不成立 ⇒ 0 行 ⇒ 上层 409，且**零写**。
 * 这一条同时覆盖「id 不存在」（WHERE 匹配不到）与「重复置同一状态」两种 0 行，
 * ⛔ 不改驱动配置（{@code useAffectedRows} 一动，全应用所有 {@code count>0} 判据的语义都翻面）。
 */
public interface PmsCommentStatusDao {

    /**
     * 带守卫地改显示状态；返回**变化行数**（0 = id 不存在 / 已是目标值 / 读后写窗口里被改走）。
     *
     * @param id          pms_comment.id
     * @param showStatus  目标显示状态（0 不显示 / 1 显示）
     * @return 0 或 1（守卫不成立或行没了都是 0；⛔ 不会 >1——id 是主键）
     */
    int updateShowStatusIfChanged(@Param("id") Long id, @Param("showStatus") Integer showStatus);
}
