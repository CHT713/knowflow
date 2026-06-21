package com.cht.counter.service.impl;

import com.cht.counter.service.CounterService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link CounterServiceImpl#getCountsBatch} 在 SDS 缺失时的回退行为。
 *
 * <p>背景：详情页 /detail 走单条 {@code getCounts}（会自动位图重建），首页 /feed 走批量
 * {@code getCountsBatch}（之前缺失直接补 0，行为不一致，导致首页 like/fav 一直显示 0）。
 */
class CounterServiceGetCountsBatchFallbackTest {

    @Test
    void missingSdsFallsBackToGetCounts() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        // 模拟 SDS 缺失：pipelined GET 返回 null
        when(redis.executePipelined(any(RedisCallback.class))).thenReturn(List.of());

        CounterServiceImpl impl = newImpl(redis);
        // 注入单条 getCounts 路径会用到的依赖 —— 这里我们用 spy 让 getCounts 直接返回真实计数
        // （绕过位图重建细节，聚焦验证 "缺失→回退" 这条逻辑链）
        CounterServiceImpl spy = org.mockito.Mockito.spy(impl);
        lenient().doReturn(Map.of("like", 12L, "fav", 8L))
                .when(spy).getCounts(anyString(), anyString(), anyList());

        Map<String, Map<String, Long>> out = spy.getCountsBatch("knowpost", List.of("p1", "p2"), List.of("like", "fav"));

        assertEquals(2, out.size(), "应当给两个 entity 都返回结果");
        // 两个 entity 都缺 SDS → 各自回退 getCounts → 返回 like=12, fav=8
        for (String eid : List.of("p1", "p2")) {
            Map<String, Long> m = out.get(eid);
            assertNotNull(m, "缺失 SDS 的 entity 必须有回退结果：" + eid);
            assertEquals(12L, m.get("like"), eid + " likeCount 应来自 getCounts 回退");
            assertEquals(8L, m.get("fav"), eid + " favoriteCount 应来自 getCounts 回退");
        }
        // 验证：缺失的 entity 触发了 getCounts 回退
        verify(spy, atLeastOnce()).getCounts("knowpost", "p1", List.of("like", "fav"));
        verify(spy, atLeastOnce()).getCounts("knowpost", "p2", List.of("like", "fav"));
    }

    @Test
    void presentSdsDoesNotFallback() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        // 模拟 SDS 存在：20 字节 0x00
        byte[] validSds = new byte[20];
        when(redis.executePipelined(any(RedisCallback.class))).thenReturn(List.of(validSds));

        CounterServiceImpl impl = newImpl(redis);
        CounterServiceImpl spy = org.mockito.Mockito.spy(impl);

        Map<String, Map<String, Long>> out = spy.getCountsBatch("knowpost", List.of("p1"), List.of("like", "fav"));

        Map<String, Long> m = out.get("p1");
        assertNotNull(m);
        assertEquals(0L, m.get("like"));
        assertEquals(0L, m.get("fav"));
        // 关键断言：SDS 存在时不应回退 getCounts
        verify(spy, times(0)).getCounts(anyString(), anyString(), anyList());
    }

    private static CounterServiceImpl newImpl(StringRedisTemplate redis) {
        com.cht.counter.event.CounterEventProducer producer =
                org.mockito.Mockito.mock(com.cht.counter.event.CounterEventProducer.class);
        org.springframework.context.ApplicationEventPublisher publisher =
                org.mockito.Mockito.mock(org.springframework.context.ApplicationEventPublisher.class);
        org.redisson.api.RedissonClient redisson = org.mockito.Mockito.mock(org.redisson.api.RedissonClient.class);
        return new CounterServiceImpl(redis, producer, publisher, redisson);
    }

    private static void injectField(Object target, String name, Object value) {
        try {
            java.lang.reflect.Field f = findField(target.getClass(), name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static java.lang.reflect.Field findField(Class<?> c, String name) throws NoSuchFieldException {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
