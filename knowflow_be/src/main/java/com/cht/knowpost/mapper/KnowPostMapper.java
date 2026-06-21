package com.cht.knowpost.mapper;

import com.cht.knowpost.model.KnowPost;
import com.cht.knowpost.model.KnowPostDetailRow;

import com.cht.knowpost.model.KnowPostFeedRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface KnowPostMapper {
    void insertDraft(KnowPost post);

    KnowPost findById(@Param("id") Long id);

    int updateContent(KnowPost post);

    int updateMetadata(KnowPost post);

    int publish(@Param("id") Long id, @Param("creatorId") Long creatorId);

    // 首页 Feed 列表（已发布、公开可见），置顶优先，其次按发布时间倒序。
    List<KnowPostFeedRow> listFeedPublic(@Param("limit") int limit,
                                         @Param("offset") int offset);

    // 我的知文列表（当前用户已发布内容），置顶优先，其次按发布时间倒序。
    List<KnowPostFeedRow> listMyPublished(@Param("creatorId") long creatorId,
                                                                              @Param("limit") int limit,
                                                                              @Param("offset") int offset);

    // 最新发布：已发布 + 公开可见，按发布时间倒序，与 isTop 解耦
    List<KnowPostFeedRow> listFeedLatest(@Param("limit") int limit,
                                         @Param("offset") int offset);

    // 最受欢迎：按 hotScore = likeCount + favoriteCount * 2 倒序；NULL 计数按 0 视作
    List<KnowPostFeedRow> listFeedPopular(@Param("limit") int limit,
                                          @Param("offset") int offset);

    // 关注动态：仅返回当前用户关注作者发布的、且对当前用户可见的知文
    List<KnowPostFeedRow> listFeedFollowing(@Param("followerId") long followerId,
                                            @Param("limit") int limit,
                                            @Param("offset") int offset);

    // 为你推荐：轻量可解释打分，先取按时间倒序的可见池子（size*4），
    // 再在 Java 端按 isTop / 时间衰减 / 点赞 / 收藏 / 标签命中综合排序后取分页
    List<KnowPostFeedRow> listFeedRecommendPool(@Param("limit") int limit,
                                               @Param("offset") int offset);

    // 设置置顶
    int updateTop(@Param("id") Long id, @Param("creatorId") Long creatorId, @Param("isTop") Boolean isTop);

    // 设置可见性
    int updateVisibility(@Param("id") Long id, @Param("creatorId") Long creatorId, @Param("visible") String visible);

    // 软删除
    int softDelete(@Param("id") Long id, @Param("creatorId") Long creatorId);

    // 详情查询（含作者信息）
    KnowPostDetailRow findDetailById(@Param("id") Long id);

    // 统计我的已发布知文数量
    long countMyPublished(@Param("creatorId") long creatorId);

    // 列出我的已发布知文ID列表
    List<Long> listMyPublishedIds(@Param("creatorId") long creatorId);
}