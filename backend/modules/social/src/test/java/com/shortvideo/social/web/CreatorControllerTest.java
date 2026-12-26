package com.shortvideo.social.web;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.security.ClientIpResolver;
import com.shortvideo.social.domain.CreatorProfileView;
import com.shortvideo.social.domain.CreatorReadRateLimiter;
import com.shortvideo.social.domain.SocialExceptions;
import com.shortvideo.social.domain.SocialService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CreatorControllerTest {

    private final SocialService socialService = mock(SocialService.class);
    private final CreatorReadRateLimiter rateLimiter = mock(CreatorReadRateLimiter.class);
    private final ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final CreatorController controller =
            new CreatorController(socialService, rateLimiter, clientIpResolver);

    @Test
    void profileChecksRateLimitBeforeReading() {
        UUID creatorId = UUID.randomUUID();
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.20");
        doThrow(new SocialExceptions.ReadRateLimited(Duration.ofMinutes(1)))
                .when(rateLimiter)
                .checkAllowed("203.0.113.20");

        assertThatThrownBy(() -> controller.profile(creatorId, null, request))
                .isInstanceOf(SocialExceptions.ReadRateLimited.class);

        verifyNoInteractions(socialService);
    }

    @Test
    void allowedProfileRequestDelegatesToService() {
        UUID creatorId = UUID.randomUUID();
        when(clientIpResolver.resolve(request)).thenReturn("203.0.113.21");
        when(socialService.profile(creatorId.toString(), null))
                .thenReturn(new CreatorProfileView(creatorId.toString(), "Alice", "alice", "", 1, 2, false));

        controller.profile(creatorId, null, request);

        verify(rateLimiter).checkAllowed("203.0.113.21");
        verify(socialService).profile(creatorId.toString(), null);
    }
}
