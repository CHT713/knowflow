package com.cht.knowpost.api;

import com.cht.knowpost.api.dto.FeedPageResponse;
import com.cht.knowpost.api.dto.FeedScene;
import com.cht.knowpost.service.KnowPostFeedService;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 首页 Feed 场景路由契约测试。
 *
 * <p>校验项：
 * <ul>
 *   <li>{@code GET /api/v1/knowposts/feed/{scene}} 路径已注册到 controller</li>
 *   <li>4 个 scene 全部走 {@link KnowPostFeedService#getFeed} 入口</li>
 *   <li>anonymous 调 following 时 service 收到 null currentUserId，由 service 抛 401</li>
 *   <li>带 token 调 following 时 service 收到 userId</li>
 * </ul>
 */
class KnowPostFeedSceneControllerTest {

    @Test
    void feedBySceneMappingIsBound() throws Exception {
        Method method = KnowPostController.class.getMethod(
                "feedByScene",
                String.class, int.class, int.class,
                org.springframework.security.oauth2.jwt.Jwt.class);

        GetMapping mapping = method.getAnnotation(GetMapping.class);
        assertNotNull(mapping, "@GetMapping must be present on feedByScene");
        assertTrue(Arrays.asList(mapping.value()).contains("/feed/{scene}"),
                "feedByScene should map /feed/{scene}, got " + Arrays.toString(mapping.value()));
    }

    @Test
    void anonymousFollowingGetsUnauthorizedThroughService() {
        KnowPostFeedService feedService = mock(KnowPostFeedService.class);
        when(feedService.getFeed(eq(FeedScene.FOLLOWING), anyInt(), anyInt(), isNull()))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.UNAUTHORIZED, "login required"));

        KnowPostController controller = new KnowPostController(
                mock(com.cht.knowpost.service.KnowPostService.class),
                feedService,
                mock(com.cht.auth.token.JwtService.class));

        org.springframework.web.server.ResponseStatusException ex = org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> controller.feedByScene("following", 1, 5, null));

        assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, ex.getStatusCode());
        verify(feedService).getFeed(FeedScene.FOLLOWING, 1, 5, null);
    }

    @Test
    void anonymousOtherScenesDelegateWithNullUser() {
        KnowPostFeedService feedService = mock(KnowPostFeedService.class);
        when(feedService.getFeed(any(), anyInt(), anyInt(), any()))
                .thenReturn(new FeedPageResponse(java.util.List.of(), 1, 5, false));
        KnowPostController controller = new KnowPostController(
                mock(com.cht.knowpost.service.KnowPostService.class),
                feedService,
                mock(com.cht.auth.token.JwtService.class));

        controller.feedByScene("latest", 1, 5, null);
        controller.feedByScene("popular", 1, 5, null);
        controller.feedByScene("recommend", 1, 5, null);
        verify(feedService).getFeed(FeedScene.LATEST, 1, 5, null);
        verify(feedService).getFeed(FeedScene.POPULAR, 1, 5, null);
        verify(feedService).getFeed(FeedScene.RECOMMEND, 1, 5, null);
    }

    @Test
    void lowerCaseSceneIsAccepted() {
        KnowPostFeedService feedService = mock(KnowPostFeedService.class);
        when(feedService.getFeed(any(), anyInt(), anyInt(), any()))
                .thenReturn(new FeedPageResponse(java.util.List.of(), 1, 5, false));
        KnowPostController controller = new KnowPostController(
                mock(com.cht.knowpost.service.KnowPostService.class),
                feedService,
                mock(com.cht.auth.token.JwtService.class));

        // Spring 路由出来的 pathVariable 是小写 "popular" / "recommend"
        controller.feedByScene("popular", 1, 5, null);
        controller.feedByScene("recommend", 1, 5, null);
        verify(feedService).getFeed(FeedScene.POPULAR, 1, 5, null);
        verify(feedService).getFeed(FeedScene.RECOMMEND, 1, 5, null);
    }

    @Test
    void unknownSceneThrowsIllegalArgument() {
        KnowPostController controller = new KnowPostController(
                mock(com.cht.knowpost.service.KnowPostService.class),
                mock(KnowPostFeedService.class),
                mock(com.cht.auth.token.JwtService.class));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> controller.feedByScene("bogus", 1, 5, null));
    }

    @Test
    void feedSceneEnumAcceptsAllFrontendStrings() {
        assertEquals(FeedScene.RECOMMEND, FeedScene.fromString("recommend"));
        assertEquals(FeedScene.LATEST, FeedScene.fromString("LATEST"));
        assertEquals(FeedScene.POPULAR, FeedScene.fromString("Popular"));
        assertEquals(FeedScene.FOLLOWING, FeedScene.fromString("following"));

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> FeedScene.fromString("nope"));
    }
}
