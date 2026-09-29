package com.dev.mall.portal.service;

import java.util.Map;

/**
 * 会员 AI 跨会话偏好（§3.4 记忆接缝）。
 *
 * <p>🔴 **表是真相**：本服务是它唯一的读写入口；Redis/本地文件都不许当它的替身（D43 第 5 条红线）。
 * <p>🔴 **白名单**：只收 {@code budget} / {@code scene} / {@code category} 三件，其余键**丢弃并记日志**
 * —— 这个 JSON 是模型抽出来的，不设白名单就等于让模型往持久化存储里写自由文本（表注释里那句
 * 「白名单字段，敏感项禁入」就是这条）。
 */
public interface MemberAiPreferenceService {

    /** 读有效偏好；没有 / 已清除 ⇒ 空 Map（⛔ 不回 null，调用方不必分两种"没有"）。 */
    Map<String, Object> read(Long memberId);

    /** 写偏好（白名单过滤后覆盖）；返回**实际落库**的那份。 */
    Map<String, Object> write(Long memberId, Map<String, Object> raw);

    /** 会员自助清除（软删 + 置空）。返回是否影响了一行。 */
    int clear(Long memberId);
}
