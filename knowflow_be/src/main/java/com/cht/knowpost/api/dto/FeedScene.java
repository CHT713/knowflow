package com.cht.knowpost.api.dto;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * 首页 Feed 场景枚举。
 * 与前端 {@code FeedScene = "recommend" | "latest" | "popular" | "following"} 对齐。
 *
 * <p>语义：
 * <ul>
 *   <li>RECOMMEND：为你推荐，由后端综合置顶、时间衰减、点赞、收藏、标签偏好计算</li>
 *   <li>LATEST：最新发布，严格按 publishTime DESC</li>
 *   <li>POPULAR：最受欢迎，按 likeCount + favoriteCount * 2 排序</li>
 *   <li>FOLLOWING：关注动态，仅当前登录用户关注作者发布的、且对当前用户可见的知文</li>
 * </ul>
 */
public enum FeedScene {
    RECOMMEND,
    LATEST,
    POPULAR,
    FOLLOWING;

    /**
     * 大小写不敏感的字符串解析，未知值抛 IllegalArgumentException。
     * 路由层会把 IllegalArgumentException 翻译为 400。
     */
    @JsonCreator
    public static FeedScene fromString(String value) {
        if (value == null) {
            throw new IllegalArgumentException("scene is required");
        }
        try {
            return FeedScene.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unknown feed scene: " + value);
        }
    }
}
