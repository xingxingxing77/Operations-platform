package com.dev.mall.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据（R-P4-7 第 (g)(i) 步）：公共 Redis 序列化器只允许还原 {@code com.dev.mall} 包下的类，
 * 类名指向项目外的假数据（如 {@code java.io.File}）读出来必须是报错或空，不能还原成功。
 *
 * <p>变异：把校验器换回 {@code LaissezFaireSubTypeValidator}（对任意类放行）时，本条必须变红。
 */
class RedisSerializerGuardTest {

    /** 项目内的普通类（非 final，带一个可序列化字段），做阳性对照。 */
    static class AllowedPayload {
        private String name;

        public AllowedPayload() {
        }

        AllowedPayload(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    private static RedisSerializer<Object> serializer() {
        return new BaseRedisConfig().redisSerializer();
    }

    @Test
    @DisplayName("① 项目外类名（java.io.File）必须被拒绝：报错或返回空，不能还原成对象")
    void foreignClassNameIsRejected() {
        byte[] payload = "[\"java.io.File\",\"/tmp/evil\"]".getBytes(StandardCharsets.UTF_8);

        boolean rejected = false;
        try {
            Object out = serializer().deserialize(payload);
            rejected = (out == null);
        } catch (RuntimeException e) {
            rejected = true;
        }

        assertThat(rejected)
                .as("项目外类型被还原成功 = 任意类可反序列化（LaissezFaire 没换掉时的表现）")
                .isTrue();
    }

    @Test
    @DisplayName("② 阳性对照：项目内类（com.dev.mall 包下）仍能正常写读，不是把所有类型都拒了")
    void projectOwnClassStillRoundTrips() {
        RedisSerializer<Object> serializer = serializer();
        AllowedPayload original = new AllowedPayload("ok");

        byte[] bytes = serializer.serialize(original);
        Object back = serializer.deserialize(bytes);

        assertThat(back).isInstanceOf(AllowedPayload.class);
        assertThat(((AllowedPayload) back).getName()).isEqualTo("ok");
    }
}
