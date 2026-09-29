package com.dev.mall.portal.service.impl;

import com.dev.mall.portal.dao.MemberAiPreferenceDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会员 AI 偏好的**写侧口径**（白名单 / 归一化 / 空则不写）。
 *
 * <p>🔴 为什么这道白名单是要命的：`preferences` 那一列装的是**模型抽出来的 JSON**。
 * 没有白名单，模型往里头写什么就存什么 —— 而它是**持久化存储**（表注释里那句「白名单字段，敏感项禁入」
 * 就是这条）。所以下面这几条判据断的不是"能不能存"，而是"**不该存的存不进去**"。
 */
class MemberAiPreferenceWhitelistTest {

    private static final long MEMBER = 12L;

    private MemberAiPreferenceDao dao;
    private MemberAiPreferenceServiceImpl service;

    @BeforeEach
    void setUp() {
        dao = Mockito.mock(MemberAiPreferenceDao.class);
        service = new MemberAiPreferenceServiceImpl();
        ReflectionTestUtils.setField(service, "preferenceDao", dao);
    }

    private String capturedJson() {
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        Mockito.verify(dao).upsertPreferences(Mockito.eq(MEMBER), captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("白名单外的键（含姓名/手机这种敏感项）不进库，也不出现在落库的 JSON 里")
    void whitelistDropsEverythingElse() {
        Map<String, Object> kept = service.write(MEMBER, Map.of(
                "budget", 500, "scene", "通勤", "category", "耳机",
                "name", "张三", "phone", "13800000000", "address", "某某路 1 号"));

        assertThat(kept).containsOnlyKeys("budget", "scene", "category");
        String json = capturedJson();
        assertThat(json).contains("budget").doesNotContain("张三").doesNotContain("138").doesNotContain("某某路");
    }

    @Test
    @DisplayName("budget 必须是正整数：0 / 负数 / 非数字一律丢（语音里用户说'便宜点'抽成 0 的情况真会发生）")
    void budgetMustBePositiveInteger() {
        assertThat(service.write(MEMBER, Map.of("budget", 0))).isEmpty();
        assertThat(service.write(MEMBER, Map.of("budget", -3))).isEmpty();
        assertThat(service.write(MEMBER, Map.of("budget", "abc"))).isEmpty();
        assertThat(service.write(MEMBER, Map.of("budget", "500"))).containsEntry("budget", 500);
    }

    @Test
    @DisplayName("短文本项：空白与超长都丢")
    void textFieldsAreBounded() {
        assertThat(service.write(MEMBER, Map.of("scene", "   "))).isEmpty();
        assertThat(service.write(MEMBER, Map.of("scene", "x".repeat(33)))).isEmpty();
        assertThat(service.write(MEMBER, Map.of("scene", "通勤"))).containsEntry("scene", "通勤");
    }

    @Test
    @DisplayName("空值 = 去掉这个键（⛔ 不是存一个 null —— 否则'改了口径'与'没抽到'在读侧分不开）")
    void nullValueDropsTheKey() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("budget", 500);
        raw.put("scene", null);
        assertThat(service.write(MEMBER, raw)).containsOnlyKeys("budget");
    }

    @Test
    @DisplayName("一个可用的字段都没有 ⇒ **不碰库**（别拿空对象把已有偏好覆盖成空）")
    void nothingUsableMeansNoWrite() {
        assertThat(service.write(MEMBER, Map.of("nope", 1))).isEmpty();
        assertThat(service.write(MEMBER, new HashMap<>())).isEmpty();
        Mockito.verifyNoInteractions(dao);
    }

    @Test
    @DisplayName("读：没有行 / 已清除 ⇒ 空 Map；库里那份不是合法 JSON 也回空 Map（不抛）")
    void readNeverThrows() {
        Mockito.when(dao.selectPreferences(MEMBER)).thenReturn(null);
        assertThat(service.read(MEMBER)).isEmpty();
        Mockito.when(dao.selectPreferences(MEMBER)).thenReturn("   ");
        assertThat(service.read(MEMBER)).isEmpty();
        Mockito.when(dao.selectPreferences(MEMBER)).thenReturn("{not json");
        assertThat(service.read(MEMBER)).isEmpty();
        Mockito.when(dao.selectPreferences(MEMBER)).thenReturn("{\"budget\":500}");
        assertThat(service.read(MEMBER)).containsEntry("budget", 500);
    }

    @Test
    @DisplayName("清除走软删那条 SQL（⛔ 不是 DELETE —— 表是真相，清除这件事本身要留痕）")
    void clearUsesSoftDelete() {
        Mockito.when(dao.clearPreferences(MEMBER)).thenReturn(1);
        assertThat(service.clear(MEMBER)).isEqualTo(1);
        Mockito.verify(dao).clearPreferences(MEMBER);
        Mockito.verify(dao, Mockito.never()).upsertPreferences(Mockito.any(), Mockito.any());
    }
}
