package com.cht.knowpost.api;

import com.cht.auth.token.JwtService;
import com.cht.knowpost.api.dto.KnowPostContentConfirmRequest;
import com.cht.knowpost.api.dto.KnowPostDraftCreateResponse;
import com.cht.knowpost.api.dto.KnowPostPatchRequest;
import com.cht.knowpost.api.dto.KnowPostTopPatchRequest;
import com.cht.knowpost.api.dto.KnowPostVisibilityPatchRequest;
import com.cht.knowpost.api.dto.FeedPageResponse;
import com.cht.knowpost.api.dto.FeedScene;
import com.cht.knowpost.service.KnowPostService;
import com.cht.knowpost.service.KnowPostFeedService;
import com.cht.knowpost.api.dto.KnowPostDetailResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/knowposts")
@Validated
@RequiredArgsConstructor
public class KnowPostController {

    private final KnowPostService service;
    private final KnowPostFeedService feedService;
    private final JwtService jwtService;

    /**
     * 第一阶段：创建草稿，返回新 ID。默认类型为 image_text。
     */
    @PostMapping("/drafts")
    public KnowPostDraftCreateResponse createDraft(@AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        long id = service.createDraft(userId);
        return new KnowPostDraftCreateResponse(String.valueOf(id));
    }

    /** 第四阶段 ：内容确认与校验 （前端上传完 oss后）

     * 上传内容成功后回传确认，写入对象存储信息。
     * 前端把 OSS 返回的 ETag（文件指纹）发给后端。
     * <Void> 表示这个接口没有返回数据（没有 Response Body），只返回 HTTP 状态码。
     */
    @PostMapping("/{id}/content/confirm")
    public ResponseEntity<Void> confirmContent(@PathVariable("id") long id,
                                               @Valid @RequestBody KnowPostContentConfirmRequest request,
                                               @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.confirmContent(userId, id, request.objectKey(), request.etag(), request.size(), request.sha256());
        return ResponseEntity.noContent().build();
    }

    /**
     * 第五阶段：更新元数据（标题、标签、可见性、置顶、图片列表等）。
     */
    @PatchMapping("/{id}")
    public ResponseEntity<Void> patchMetadata(@PathVariable("id") long id,
                                              @Valid @RequestBody KnowPostPatchRequest request,
                                              @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateMetadata(userId, id, request.title(), request.tagId(), request.tags(), request.imgUrls(), request.visible(), request.isTop(), request.description());
        return ResponseEntity.noContent().build();
    }

    /**
     * 第六阶段：发布帖子（状态置为 published）。
     */
    @PostMapping("/{id}/publish")
    public ResponseEntity<Void> publish(@PathVariable("id") long id,
                                        @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.publish(userId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 设置置顶状态。
     */
    @PatchMapping("/{id}/top")
    public ResponseEntity<Void> patchTop(@PathVariable("id") long id,
                                         @Valid @RequestBody KnowPostTopPatchRequest request,
                                         @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateTop(userId, id, request.isTop());
        return ResponseEntity.noContent().build();
    }

    /**
     * 设置可见性（权限）。
     */
    @PatchMapping("/{id}/visibility")
    public ResponseEntity<Void> patchVisibility(@PathVariable("id") long id,
                                                @Valid @RequestBody KnowPostVisibilityPatchRequest request,
                                                @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.updateVisibility(userId, id, request.visible());
        return ResponseEntity.noContent().build();
    }

    /**
     * 删除知文（软删除）。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") long id,
                                       @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        service.delete(userId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 首页 Feed（公开、已发布）分页查询；默认每页 20，最大 50。
     */
    @GetMapping("/feed")
    public FeedPageResponse feed(@RequestParam(value = "page", defaultValue = "1") int page,
                                 @RequestParam(value = "size", defaultValue = "20") int size,
                                 @AuthenticationPrincipal Jwt jwt) {
        Long userId = (jwt == null) ? null : jwtService.extractUserId(jwt);
        return feedService.getPublicFeed(page, size, userId);
    }

    /**
     * 场景化首页 Feed。供前端 4 个 tab 各自调用：
     * <ul>
     *   <li>recommend：为你推荐，综合置顶/时间衰减/点赞/收藏/标签偏好</li>
     *   <li>latest：最新发布，严格 publishTime DESC</li>
     *   <li>popular：最受欢迎，按 likeCount + favoriteCount * 2</li>
     *   <li>following：关注动态（必须登录），仅当前用户关注作者发布且对当前用户可见的知文</li>
     * </ul>
     * 默认每页 5，最大 30。匿名访问允许 recommend/latest/popular；anonymous 访问 following 返回 401。
     *
     * <p>scene 用 String 接收再走 {@link FeedScene#fromString(String)}，避免 Spring 默认
     * {@code StringToEnumConverter} 大小写敏感导致前端的 "popular/recommend/following" 失败。
     */
    @GetMapping("/feed/{scene}")
    public FeedPageResponse feedByScene(@PathVariable("scene") String scene,
                                        @RequestParam(value = "page", defaultValue = "1") int page,
                                        @RequestParam(value = "size", defaultValue = "5") int size,
                                        @AuthenticationPrincipal Jwt jwt) {
        FeedScene feedScene = FeedScene.fromString(scene);
        Long userId = (jwt == null) ? null : jwtService.extractUserId(jwt);
        return feedService.getFeed(feedScene, page, size, userId);
    }

    /**
     * 我的知文（当前用户已发布）分页查询；默认每页 20，最大 50。
     */
    @GetMapping("/mine")
    public FeedPageResponse mine(@RequestParam(value = "page", defaultValue = "1") int page,
                                 @RequestParam(value = "size", defaultValue = "20") int size,
                                 @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        return feedService.getMyPublished(userId, page, size);
    }

    /**
     * 知文详情（公开：published+public；非公开需作者本人）。
     */
    @GetMapping("/detail/{id}")
    public KnowPostDetailResponse detail(@PathVariable("id") long id,
                                         @AuthenticationPrincipal Jwt jwt) {
        Long userId = (jwt == null) ? null : jwtService.extractUserId(jwt);
        return service.getDetail(id, userId);
    }
}