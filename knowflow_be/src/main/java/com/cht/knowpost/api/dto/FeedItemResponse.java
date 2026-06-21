package com.cht.knowpost.api.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;
import java.util.List;

/**
 * 首页 Feed 单条记录。
 */
public record FeedItemResponse(
        String id,
        String title,
        String description,
        String coverImage,
        List<String> tags,
        String authorAvatar,
        String authorNickname,
        String tagJson,
        Long likeCount,
        Long favoriteCount,
        Boolean liked,
        Boolean faved,
        Boolean isTop,
        String visible,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant publishTime
) {
    public FeedItemResponse(
            String id,
            String title,
            String description,
            String coverImage,
            List<String> tags,
            String authorAvatar,
            String authorNickname,
            String tagJson,
            Long likeCount,
            Long favoriteCount,
            Boolean liked,
            Boolean faved,
            Boolean isTop
    ) {
        this(id, title, description, coverImage, tags, authorAvatar, authorNickname,
                tagJson, likeCount, favoriteCount, liked, faved, isTop, null, null);
    }
}