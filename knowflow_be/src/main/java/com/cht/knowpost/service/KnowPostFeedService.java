package com.cht.knowpost.service;

import com.cht.knowpost.api.dto.FeedPageResponse;
import com.cht.knowpost.api.dto.FeedScene;

/**
 * 知文 Feed 业务接口。
 */
public interface KnowPostFeedService {
    /**
     * 旧的公开 Feed（首页默认入口，按发布时间倒序、置顶优先）。
     * 保留用于兼容既有调用方。
     */
    FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable);

    /**
     * 我的知文（当前用户已发布）分页查询；默认每页 20，最大 50。
     */
    FeedPageResponse getMyPublished(long userId, int page, int size);

    /**
     * 场景化 Feed 统一入口。
     * <p>路由：{@code GET /api/v1/knowposts/feed/{scene}}。
     * <p>FOLLOWING 场景要求 currentUserId 必填；其余场景允许匿名（currentUserId 为 null 时只返回公开内容与计数）。
     *
     * @param scene      Feed 场景
     * @param page       页码（1 起）
     * @param size       每页大小（受实现层上限约束）
     * @param currentUserIdNullable 当前用户 ID，可空
     * @return 场景化 Feed 分页结果
     */
    FeedPageResponse getFeed(FeedScene scene, int page, int size, Long currentUserIdNullable);
}
