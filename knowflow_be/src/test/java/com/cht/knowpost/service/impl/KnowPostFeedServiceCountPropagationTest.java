package com.cht.knowpost.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.cht.cache.hotkey.HotKeyDetector;
import com.cht.counter.service.CounterService;
import com.cht.knowpost.api.dto.FeedItemResponse;
import com.cht.knowpost.api.dto.FeedPageResponse;
import com.cht.knowpost.api.dto.FeedScene;
import com.cht.knowpost.mapper.KnowPostMapper;
import com.cht.knowpost.model.KnowPostFeedRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 端到端 mock 测试：模拟 4 个 scene 真实查 mapper + counterService，
 * 验证 service 最终塞进 FeedItemResponse 的 likeCount/favoriteCount 是不是真的来自 counterService。
 *
 * <p>背景：详情页 /detail/{id} 能正常显示点赞/收藏数，但首页 /feed/{scene} 返回的 items[].likeCount=0。
 * 怀疑方向：service 是否真的把 counterService 拿到的值塞进 FeedItemResponse。
 */
class KnowPostFeedServiceCountPropagationTest {

    private KnowPostMapper mapper;
    private CounterService counterService;
    private KnowPostFeedServiceImpl service;
    private ObjectMapper om = new ObjectMapper().registerModule(new JavaTimeModule());

    @BeforeEach
    void setup() {
        mapper = mock(KnowPostMapper.class);
        counterService = mock(CounterService.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HotKeyDetector hotKey = mock(HotKeyDetector.class);

        // 模拟 public cache
        Cache<String, FeedPageResponse> pubCache = Caffeine.newBuilder().build();
        Cache<String, FeedPageResponse> mineCache = Caffeine.newBuilder().build();

        service = new KnowPostFeedServiceImpl(
                mapper, redis, om, counterService, pubCache, mineCache, hotKey);

        // 默认行为：counterService 返回 0 计数（首页症状）
        Map<String, Map<String, Long>> empty = new LinkedHashMap<>();
        lenient().when(counterService.getCountsBatch(anyString(), anyList(), anyList())).thenReturn(empty);
        lenient().when(counterService.getCounts(anyString(), anyString(), anyList())).thenReturn(Map.of("like", 0L, "fav", 0L));
        lenient().when(counterService.isLiked(anyString(), anyString(), anyLong())).thenReturn(false);
        lenient().when(counterService.isFaved(anyString(), anyString(), anyLong())).thenReturn(false);

        // mapper 默认返回一行
        KnowPostFeedRow row = new KnowPostFeedRow();
        row.setId(123L);
        row.setTitle("hello");
        row.setDescription("desc");
        row.setTags("[\"a\"]");
        row.setImgUrls("[]");
        row.setAuthorAvatar("avatar");
        row.setAuthorNickname("nick");
        row.setAuthorTagJson("[]");
        row.setPublishTime(Instant.now());
        row.setIsTop(false);
        row.setVisible("public");
        row.setCreatorId(7L);
        lenient().when(mapper.listFeedLatest(anyInt(), anyInt())).thenReturn(List.of(row));
        lenient().when(mapper.listFeedPopular(anyInt(), anyInt())).thenReturn(List.of(row));
        lenient().when(mapper.listFeedFollowing(anyLong(), anyInt(), anyInt())).thenReturn(List.of(row));
        lenient().when(mapper.listFeedRecommendPool(anyInt(), anyInt())).thenReturn(List.of(row));
        lenient().when(mapper.listFeedPublic(anyInt(), anyInt())).thenReturn(List.of(row));
    }

    /**
     * 关键测试：counterService 真的返回 like=12 / fav=8 时，service 是否如实塞进 FeedItemResponse。
     * 同时记录实际 JSON 字符串以便排查。
     */
    @Test
    void popularFeedPropagatesLikeAndFavoriteCountFromCounterService() throws Exception {
        AtomicLong hits = new AtomicLong();
        // 模拟 SDS 命中：like=12, fav=8
        when(counterService.getCountsBatch(anyString(), anyList(), anyList())).thenAnswer(inv -> {
            Map<String, Map<String, Long>> m = new LinkedHashMap<>();
            m.put("123", Map.of("like", 12L, "fav", 8L));
            hits.incrementAndGet();
            return m;
        });

        FeedPageResponse resp = service.getFeed(FeedScene.POPULAR, 1, 9, null);
        List<FeedItemResponse> items = resp.items();
        assertNotNull(items);
        assertEquals(1, items.size());

        FeedItemResponse item = items.get(0);
        String json = om.writeValueAsString(item);
        System.out.println("[TEST] POPULAR JSON = " + json);

        assertEquals(12L, item.likeCount(), "popular: likeCount 没从 counterService 透传");
        assertEquals(8L, item.favoriteCount(), "popular: favoriteCount 没从 counterService 透传");
        assertTrue(json.contains("\"likeCount\":12"), "JSON 缺 likeCount=12: " + json);
        assertTrue(json.contains("\"favoriteCount\":8"), "JSON 缺 favoriteCount=8: " + json);
        assertTrue(hits.get() >= 1, "counterService.getCountsBatch 应当被调用");
    }

    @Test
    void latestFeedPropagatesCounts() throws Exception {
        when(counterService.getCountsBatch(anyString(), anyList(), anyList())).thenReturn(Map.of("123", Map.of("like", 7L, "fav", 3L)));
        FeedPageResponse resp = service.getFeed(FeedScene.LATEST, 1, 9, null);
        FeedItemResponse item = resp.items().get(0);
        assertEquals(7L, item.likeCount());
        assertEquals(3L, item.favoriteCount());
    }

    @Test
    void followingFeedPropagatesCounts() throws Exception {
        when(counterService.getCountsBatch(anyString(), anyList(), anyList())).thenReturn(Map.of("123", Map.of("like", 99L, "fav", 11L)));
        FeedPageResponse resp = service.getFeed(FeedScene.FOLLOWING, 1, 9, 1001L);
        FeedItemResponse item = resp.items().get(0);
        assertEquals(99L, item.likeCount());
        assertEquals(11L, item.favoriteCount());
    }

    @Test
    void recommendFeedPropagatesCounts() throws Exception {
        when(counterService.getCountsBatch(anyString(), anyList(), anyList())).thenReturn(Map.of("123", Map.of("like", 21L, "fav", 4L)));
        FeedPageResponse resp = service.getFeed(FeedScene.RECOMMEND, 1, 9, null);
        FeedItemResponse item = resp.items().get(0);
        assertEquals(21L, item.likeCount());
        assertEquals(4L, item.favoriteCount());
    }

    /**
     * 关键的"症状复现"测试：如果 counterService 返回 0（默认空 Map），
     * 验证 service 真的把 0 传给前端（不是 null）。
     * 用户说"前端 likeCount 是 0 或 null"——这条测试能区分是 0 还是 null。
     */
    @Test
    void emptyCountsStillGiveZeroNotNull() throws Exception {
        // counterService 走默认 stub（empty map → 0）
        FeedPageResponse resp = service.getFeed(FeedScene.POPULAR, 1, 9, null);
        FeedItemResponse item = resp.items().get(0);
        String json = om.writeValueAsString(item);
        System.out.println("[TEST] POPULAR EMPTY JSON = " + json);

        assertNotNull(item.likeCount(), "likeCount 不能是 null（应当是 0）");
        assertNotNull(item.favoriteCount(), "favoriteCount 不能是 null（应当是 0）");
        assertEquals(0L, item.likeCount());
        assertEquals(0L, item.favoriteCount());
        assertTrue(json.contains("\"likeCount\":0"), "JSON 必须显式输出 likeCount=0: " + json);
    }
}
