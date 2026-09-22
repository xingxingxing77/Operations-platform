package com.dev.mall.service.impl;

import com.dev.mall.common.service.RedisService;
import com.dev.mall.mapper.UmsResourceMapper;
import com.dev.mall.model.UmsResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * BUG-B2 的 T-14（规则重建清空 MAP）进回归网。
 *
 * 改前是 {@code del(key)} 后 {@code hSetAll(...)}，中间那一刻规则表是空的、所有已登记路径都不做权限校验；
 * 该缺陷的原始判据是「以 5ms 间隔轮询 hlen 全程 > 0」，本质是时序断言（`docs/testing.md` §8 已否决在测试里赌时序），
 * 所以这里按 §8 的处置建议改写成**调用顺序断言**：先用后删、且整条重建路径不出现 {@code del}。
 */
class ResourceRebuildOrderTest {

    private static final String KEY = "auth:pathResourceMap";
    private static final String KEEP_FIELD = "/mall-admin/brand/list";
    private static final String STALE_FIELD = "/mall-admin/legacy/gone";

    private List<String> calls;
    private List<Object> deletedFields;
    private RedisService redisService;
    private UmsResourceServiceImpl service;

    @BeforeEach
    void setUp() {
        Map<Object, Object> oldRules = new LinkedHashMap<>();
        oldRules.put(KEEP_FIELD, "5:品牌列表");
        oldRules.put(STALE_FIELD, "9:已删除的资源");

        calls = new ArrayList<>();
        deletedFields = new ArrayList<>();
        redisService = Mockito.mock(RedisService.class, invocation -> {
            String method = invocation.getMethod().getName();
            if (!"toString".equals(method) && !"hashCode".equals(method) && !"equals".equals(method)) {
                calls.add(method);
            }
            if ("hGetAll".equals(method)) {
                return new LinkedHashMap<>(oldRules);
            }
            if ("hDel".equals(method)) {
                Object[] args = invocation.getArguments();
                deletedFields.addAll(Arrays.asList(args).subList(1, args.length));
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        });

        UmsResourceMapper resourceMapper = Mockito.mock(UmsResourceMapper.class);
        Mockito.when(resourceMapper.selectByExample(any())).thenReturn(List.of(resource(5L, "品牌列表", "/brand/list")));

        service = new UmsResourceServiceImpl();
        ReflectionTestUtils.setField(service, "redisService", redisService);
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

        assertThat(calls).containsExactly("hGetAll", "hSetAll", "hDel");
        assertThat(rebuilt).containsEntry(KEEP_FIELD, "5:品牌列表");
    }

    @Test
    @DisplayName("T-14 阳性对照：多余 field 确实被删掉，且只删那一条（否则上面的顺序断言是空转）")
    void onlyTheStaleFieldIsRemoved() {
        service.initPathResourceMap();

        assertThat(deletedFields).containsExactly((Object) STALE_FIELD);
        assertThat(deletedFields).doesNotContain(KEEP_FIELD);
    }
}
