package com.dev.mall.admin.auth.service.impl;

import com.dev.mall.admin.auth.service.impl.UmsResourceServiceImpl;

import com.dev.mall.mapper.UmsResourceMapper;
import com.dev.mall.model.UmsResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * 回归测试：后台权限规则在 Redis 中重建时，不得出现「先清空整表、再写入」的空窗。
 *
 * <p>修复前实现是 {@code del(key)} 之后再 {@code hSetAll(...)}，两次调用之间规则表是空的，
 * 所有已登记路径都不做权限校验。这类缺陷用时序断言（如高频轮询 hlen 恒大于 0）验证不可靠，
 * 因此本测试改用调用顺序断言：重建必须先读旧表（hGetAll）、写入新表（hSetAll）、最后删过期
 * 字段（hDel），且整条重建路径不得出现清空整表的 {@code del}。
 */
class ResourceRebuildOrderTest {

    private static final String KEY = "auth:pathResourceMap";
    private static final String KEEP_FIELD = "/mall-admin/brand/list";
    private static final String STALE_FIELD = "/mall-admin/legacy/gone";

    private List<String> calls;
    private List<Object> deletedFields;
    private StringRedisTemplate stringRedisTemplate;
    private UmsResourceServiceImpl service;

    @BeforeEach
    void setUp() {
        Map<Object, Object> oldRules = new LinkedHashMap<>();
        oldRules.put(KEEP_FIELD, "5:品牌列表");
        oldRules.put(STALE_FIELD, "9:已删除的资源");

        calls = new ArrayList<>();
        deletedFields = new ArrayList<>();
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOperations = Mockito.mock(HashOperations.class);
        stringRedisTemplate = Mockito.mock(StringRedisTemplate.class);
        Mockito.when(stringRedisTemplate.opsForHash()).thenReturn(hashOperations);
        Mockito.when(hashOperations.entries(KEY)).thenAnswer(inv -> {
            calls.add("entries");
            return new LinkedHashMap<>(oldRules);
        });
        Mockito.doAnswer(inv -> {
            calls.add("putAll");
            return null;
        }).when(hashOperations).putAll(Mockito.eq(KEY), Mockito.anyMap());
        Mockito.doAnswer(inv -> {
            calls.add("delete");
            Object[] args = inv.getArguments();
            deletedFields.addAll(Arrays.asList(args).subList(1, args.length));
            return 1L;
        }).when(hashOperations).delete(Mockito.eq(KEY), Mockito.any());

        UmsResourceMapper resourceMapper = Mockito.mock(UmsResourceMapper.class);
        Mockito.when(resourceMapper.selectByExample(any())).thenReturn(List.of(resource(5L, "品牌列表", "/brand/list")));

        service = new UmsResourceServiceImpl();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(service, "resourceMapper", resourceMapper);
        ReflectionTestUtils.setField(service, "applicationName", "mall-admin");
    }

    private UmsResource resource(Long id, String name, String url) {
        UmsResource umsResource = new UmsResource();
        umsResource.setId(id);
        umsResource.setName(name);
        umsResource.setUrl(url);
        return umsResource;
    }

    @Test
    @DisplayName("T-14 反证：重建顺序是 hGetAll → hSetAll → hDel，全程不出现清空整表的 del")
    void rebuildOverwritesBeforeDeletingStaleFields() {
        Map<String, String> rebuilt = service.initPathResourceMap();

        assertThat(calls).containsExactly("entries", "putAll", "delete");
        assertThat(rebuilt).containsEntry(KEEP_FIELD, "5:品牌列表");
        Mockito.verify(stringRedisTemplate, Mockito.never()).delete(Mockito.anyString());
    }

    @Test
    @DisplayName("T-14 阳性对照：多余 field 确实被删掉，且只删那一条（否则上面的顺序断言是空转）")
    void onlyTheStaleFieldIsRemoved() {
        service.initPathResourceMap();

        assertThat(deletedFields).containsExactly((Object) STALE_FIELD);
        assertThat(deletedFields).doesNotContain(KEEP_FIELD);
    }
}
