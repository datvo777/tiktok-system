package com.shortvideo.social.web;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.security.ClientIpResolver;
import com.shortvideo.social.domain.CommentReadRateLimiter;
import com.shortvideo.social.domain.CommentView;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class VideoCommentControllerTest {

    private final SocialService socialService = mock(SocialService.class);
    private final CommentReadRateLimiter rateLimiter = mock(CommentReadRateLimiter.class);
    private final ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final VideoCommentController controller =
            new VideoCommentController(socialService, rateLimiter, clientIpResolver);

    @Test
    void listCommentsChecksRateLimitBeforeReading() {
        UUID videoId = UUID.randomUUID();
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.10");
        doThrow(new SocialExceptions.ReadRateLimited(Duration.ofMinutes(1)))
                .when(rateLimiter)
                .checkAllowed("203.0.113.10");

        assertThatThrownBy(() -> controller.listComments(videoId, null, 20, request))
                .isInstanceOf(SocialExceptions.ReadRateLimited.class);

        verifyNoInteractions(socialService);
    }

    @Test
    void commentThreadChecksRateLimitBeforeReading() {
        UUID videoId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.11");
        doThrow(new SocialExceptions.ReadRateLimited(Duration.ofMinutes(1)))
                .when(rateLimiter)
                .checkAllowed("203.0.113.11");

        assertThatThrownBy(() -> controller.commentThread(videoId, commentId, request))
                .isInstanceOf(SocialExceptions.ReadRateLimited.class);

        verifyNoInteractions(socialService);
    }

    @Test
    void listRepliesChecksRateLimitBeforeReading() {
        UUID videoId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.12");
        doThrow(new SocialExceptions.ReadRateLimited(Duration.ofMinutes(1)))
                .when(rateLimiter)
                .checkAllowed("203.0.113.12");

        assertThatThrownBy(() -> controller.listReplies(videoId, commentId, null, 20, request))
                .isInstanceOf(SocialExceptions.ReadRateLimited.class);

        verifyNoInteractions(socialService);
    }

    @Test
    void allowedRequestsDelegateToService() {
        UUID videoId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        CommentView view = new CommentView(
                commentId.toString(),
                videoId.toString(),
                UUID.randomUUID().toString(),
                "hi",
                Instant.now(),
                null,
                0,
                List.of());
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.13");
        when(socialService.listComments(videoId.toString(), null, 20))
                .thenReturn(new SocialService.CommentPage(List.of(), null, Map.of(), Map.of()));
        when(socialService.commentThread(videoId.toString(), commentId.toString()))
                .thenReturn(new SocialService.CommentPage(List.of(view), null, Map.of(), Map.of()));
        when(socialService.listReplies(videoId.toString(), commentId.toString(), null, 20))
                .thenReturn(new SocialService.CommentPage(List.of(), null, Map.of(), Map.of()));

        controller.listComments(videoId, null, 20, request);
        controller.commentThread(videoId, commentId, request);
        controller.listReplies(videoId, commentId, null, 20, request);

        verify(rateLimiter, org.mockito.Mockito.times(3)).checkAllowed("203.0.113.13");
        verify(socialService).listComments(videoId.toString(), null, 20);
        verify(socialService).commentThread(videoId.toString(), commentId.toString());
        verify(socialService).listReplies(videoId.toString(), commentId.toString(), null, 20);
    }
}
