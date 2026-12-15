package com.dev.mall.common.config;

import cn.dev33.satoken.json.SaJsonTemplate;
import cn.dev33.satoken.session.SaSession;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据（R-P4-7 第 (j) 步）：sa-token 的 Jackson 模板收紧后——
 * ① 类名指向项目外的假数据（java.io.File，两种携带形式）必须报错或读成空，不能还原成对象；
 * ② 阳性对照：真实的 SaSession + 项目内对象仍能完整写读（会话序列化不被误杀）。
 */
class SaTokenJsonGuardTest {

    /** 项目内普通类（非 final），模拟会话里存的 UserDto 一类载荷。 */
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

    private static SaJsonTemplate template() {
        return new SaTokenJsonGuardConfig().saJsonTemplate();
    }

    private static boolean rejected(String payload) {
        try {
            Object out = template().jsonToObject(payload);
            return out == null;
        } catch (RuntimeException e) {
            return true;
        }
    }

    @Test
    @DisplayName("① 项目外类名 java.io.File 必须被拒绝（数组写法 / @class 属性写法都不能还原成对象）")
    void foreignTypeInSessionJsonIsRejected() {
        assertThat(rejected("[\"java.io.File\",\"/tmp/evil\"]"))
                .as("数组写法的 java.io.File 被还原成功 = 类型白名单没生效").isTrue();
        assertThat(rejected("{\"@class\":\"java.io.File\",\"path\":\"/tmp/evil\"}"))
                .as("@class 属性写法的 java.io.File 被还原成功 = 类型白名单没生效").isTrue();
    }

    @Test
    @DisplayName("② 阳性对照：真实 SaSession（含项目内对象与 List）能写出再读回，类型与内容都在")
    void saSessionRoundTripsWithAllowedTypes() {
        SaSession session = new SaSession("sess-1");
        session.set("user", new AllowedPayload("ok"));
        session.set("list", List.of("a", "b"));

        SaJsonTemplate t = template();
        String json = t.objectToJson(session);
        Object back = t.jsonToObject(json);

        assertThat(back).isInstanceOf(SaSession.class);
        SaSession restored = (SaSession) back;
        assertThat(restored.getId()).isEqualTo("sess-1");
        assertThat(restored.get("user")).isInstanceOf(AllowedPayload.class);
        assertThat(((AllowedPayload) restored.get("user")).getName()).isEqualTo("ok");
        assertThat(String.valueOf(restored.get("list"))).isEqualTo("[a, b]");
    }
}
