package com.cht.knowpost.api.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link FeedItemResponse} 在 JSON 序列化后是否真的带 likeCount / favoriteCount 字段。
 *
 * <p>背景：前端在 list 卡片上拿不到点赞/收藏数。
 * 怀疑方向：record 字段顺序、Jackson 配置、Service 层是否真的塞了 count。
 */
class FeedItemResponseJsonFieldTest {

    private final ObjectMapper om = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void likeAndFavoriteCountAreInJson() throws Exception {
        FeedItemResponse item = new FeedItemResponse(
                "p1",
                "spring aop",
                "summary",
                "https://img/cover.png",
                List.of("Spring", "后端"),
                "https://avatar/u.png",
                "知光用户",
                "[\"Spring\"]",
                12L,            // likeCount
                8L,             // favoriteCount
                true,           // liked
                false,          // faved
                true,           // isTop
                "public",       // visible
                Instant.parse("2026-06-21T10:00:00Z")
        );

        String json = om.writeValueAsString(item);
        System.out.println("[TEST] FeedItemResponse JSON = " + json);

        assertTrue(json.contains("\"likeCount\":12"),
                "JSON 应包含 likeCount=12，实际：" + json);
        assertTrue(json.contains("\"favoriteCount\":8"),
                "JSON 应包含 favoriteCount=8，实际：" + json);
        assertTrue(json.contains("\"publishTime\""),
                "JSON 应包含 publishTime 字段，实际：" + json);
        assertTrue(json.contains("\"visible\":\"public\""),
                "JSON 应包含 visible=public，实际：" + json);
    }

    @Test
    void zeroCountStillSerializes() throws Exception {
        FeedItemResponse item = new FeedItemResponse(
                "p2", "title", "desc", null, List.of(),
                null, "user", null,
                0L, 0L, false, false, false,
                "public", Instant.now());
        String json = om.writeValueAsString(item);
        assertTrue(json.contains("\"likeCount\":0"), "likeCount=0 也要输出：" + json);
        assertTrue(json.contains("\"favoriteCount\":0"), "favoriteCount=0 也要输出：" + json);
    }

    @Test
    void compatibilityConstructorKeepsCount() throws Exception {
        // 老的 13 参构造（不带 visible / publishTime）也得能传 likeCount / favoriteCount
        FeedItemResponse item = new FeedItemResponse(
                "p3", "t", "d", null, List.of(),
                null, "u", null,
                5L, 3L, false, false, true);
        assertEquals(5L, item.likeCount());
        assertEquals(3L, item.favoriteCount());
        String json = om.writeValueAsString(item);
        assertNotNull(json);
        assertTrue(json.contains("\"likeCount\":5"), json);
        assertTrue(json.contains("\"favoriteCount\":3"), json);
    }
}
