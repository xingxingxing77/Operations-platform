package com.dev.mall.portal.service;

import java.util.Map;

/**
 * 会员 AI 跨会话偏好的读写入口。
 *
 * <p>偏好以数据库表为准：本服务是这张表唯一的读写入口，不允许在 Redis 或本地文件里另存一份替代。
 *
 * <p>写入走白名单：只接受 {@code budget} / {@code scene} / {@code category} 三个键，其余键丢弃并记日志。
 * 这份 JSON 由模型抽取产生，不设白名单就等于允许模型向持久化存储写入任意自由文本
 * （建表注释「白名单字段，敏感项禁入」对应这条规则）。
 */
public interface MemberAiPreferenceService {

    /** 读有效偏好；没有或已被清除时返回空 Map，不返回 null，调用方不必区分两种"没有"。 */
    Map<String, Object> read(Long memberId);

    /** 写偏好（先过白名单再整体覆盖）；返回实际写入数据库的那份内容。 */
    Map<String, Object> write(Long memberId, Map<String, Object> raw);

    /** 会员自助清除（软删 + 置空）。返回是否影响了一行。 */
    int clear(Long memberId);
}
