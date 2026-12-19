package com.shortvideo.video.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.eligibility.api.AccountEligibilityView;
import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.VideoEligibilityView;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationCache;
import com.shortvideo.shared.revocation.RevocationSubjects;
import com.shortvideo.shared.security.AuthenticatedAccount;
import com.shortvideo.shared.security.ClientIpResolver;
import com.shortvideo.shared.security.DeviceIdentity;
import com.shortvideo.shared.security.PlaybackCookies;
import com.shortvideo.shared.security.PlaybackMode;
import com.shortvideo.shared.security.PlaybackTokenService;
import com.shortvideo.video.domain.PublicPlaybackRateLimiter;
import com.shortvideo.video.domain.VideoExceptions;
import com.shortvideo.video.domain.VideoService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.mock.web.MockHttpServletRequest;

class PlaybackSessionControllerTest {

    private static final String REFUSAL = "This video is not available for playback";

    private final EligibilityDirectory eligibility = mock(EligibilityDirectory.class);
    private final RevocationCache cache = mock(RevocationCache.class);
    private final DurableRevocationReader reader = mock(DurableRevocationReader.class);
    private final PlaybackTokenService tokenService = mock(PlaybackTokenService.class);
    private final PlaybackCookies cookies = mock(PlaybackCookies.class);
    private final DeviceIdentity deviceIdentity = mock(DeviceIdentity.class);
    private final PublicPlaybackRateLimiter rateLimiter = mock(PublicPlaybackRateLimiter.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PlaybackSessionController controller = new PlaybackSessionController(
            mock(VideoService.class), mock(AccountDirectory.class), eligibility, cache, reader, tokenService,
            cookies, deviceIdentity, rateLimiter, new ClientIpResolver(false, 1), meters);

    private final UUID videoId = UUID.randomUUID();
    private final String creator = UUID.randomUUID().toString();
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    @BeforeEach
    void anEligibleVideoByAnEligibleCreator() {
        video(true);
        creator(true);
        when(tokenService.issue(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new PlaybackTokenService.IssuedPlaybackToken("tok", "sid", Instant.now().plusSeconds(60)));
        when(cookies.cookie(anyString(), any(), anyString(), anyInt()))
                .thenReturn(ResponseCookie.from("sv_playback", "tok").build());
        when(deviceIdentity.cookie(anyString()))
                .thenAnswer(call -> ResponseCookie.from(DeviceIdentity.COOKIE_NAME, call.getArgument(0)).build());
    }

    private void video(boolean eligible) {
        VideoEligibilityView view = mock(VideoEligibilityView.class);
        when(view.isVideoEligible()).thenReturn(eligible);
        when(view.creatorId()).thenReturn(creator);
        when(view.processingVersion()).thenReturn(3);
        when(eligibility.findVideoEligibility(videoId.toString())).thenReturn(Optional.of(view));
    }

    private void creator(boolean eligible) {
        when(eligibility.findAccountEligibility(creator))
                .thenReturn(Optional.of(new AccountEligibilityView(creator, "ACTIVE", eligible, 1, Instant.now())));
    }

    @Test
    void aFirstTimeSignedOutViewerIsGivenADeviceAndTheTokenIsBoundToIt() {
        when(deviceIdentity.fromRequest(request)).thenReturn(Optional.empty());
        when(deviceIdentity.newDeviceId()).thenReturn("new-device");

        var response = controller.publicSession(videoId, null, request);

        verify(tokenService).issue("device:new-device", videoId.toString(), 3, PlaybackMode.PUBLIC);
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
                .anyMatch(c -> c.startsWith("sv_playback="))
                .anyMatch(c -> c.startsWith("sv_device=new-device"));
        assertThat(counted("issued", "none")).isEqualTo(1);
    }

    @Test
    void aReturningSignedOutViewerKeepsTheirDevice() {
        when(deviceIdentity.fromRequest(request)).thenReturn(Optional.of("old-device"));

        controller.publicSession(videoId, null, request);

        verify(tokenService).issue("device:old-device", videoId.toString(), 3, PlaybackMode.PUBLIC);
        verify(deviceIdentity, never()).newDeviceId();
    }

    @Test
    void aSignedInViewerIsBoundToTheirAccountAndGetsNoDeviceCookie() {
        String account = UUID.randomUUID().toString();
        var caller = new AuthenticatedAccount(
                account, Set.of("USER"), "t", Instant.now(), Instant.now().plusSeconds(60), Instant.now());

        var response = controller.publicSession(videoId, caller, request);

        verify(tokenService).issue(account, videoId.toString(), 3, PlaybackMode.PUBLIC);
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).noneMatch(c -> c.startsWith("sv_device="));
        verifyNoInteractions(deviceIdentity);
    }

    @Test
    void anUnknownVideoAndAnIneligibleOneAreRefusedAlike() {
        video(false);
        assertRefused();

        when(eligibility.findVideoEligibility(videoId.toString())).thenReturn(Optional.empty());
        assertRefused();

        assertThat(counted("refused", "video_not_eligible")).isEqualTo(2);
    }

    @Test
    void anIneligibleCreatorIsRefusedWithoutSayingSo() {
        creator(false);

        assertRefused();
        assertThat(counted("refused", "creator_not_eligible")).isEqualTo(1);
    }

    @Test
    void aRevokedVideoOrCreatorIsRefusedWithoutSayingSo() {
        when(reader.isActive(RevocationSubjects.VIDEO, videoId.toString())).thenReturn(true);
        assertRefused();

        when(reader.isActive(RevocationSubjects.VIDEO, videoId.toString())).thenReturn(false);
        when(cache.isDenied(RevocationSubjects.ACCOUNT, creator)).thenReturn(true);
        assertRefused();

        assertThat(counted("refused", "video_revoked")).isEqualTo(1);
        assertThat(counted("refused", "creator_revoked")).isEqualTo(1);
    }

    @Test
    void aThrottledAddressIsStoppedBeforeAnyStateIsRead() {
        request.setRemoteAddr("203.0.113.7");
        org.mockito.Mockito.doThrow(new VideoExceptions.PlaybackSessionRateLimited(java.time.Duration.ofMinutes(1)))
                .when(rateLimiter)
                .checkAllowed("203.0.113.7");

        assertThatThrownBy(() -> controller.publicSession(videoId, null, request))
                .isInstanceOf(VideoExceptions.PlaybackSessionRateLimited.class);

        verifyNoInteractions(eligibility, cache, reader, tokenService);
        assertThat(counted("throttled", "rate_limited")).isEqualTo(1);
    }

    private double counted(String outcome, String reason) {
        return meters.counter("playback.public_session", "outcome", outcome, "reason", reason).count();
    }

    private void assertRefused() {
        assertThatThrownBy(() -> controller.publicSession(videoId, null, request))
                .isInstanceOf(VideoExceptions.VideoNotReady.class)
                .hasMessage(REFUSAL);
        verify(tokenService, never()).issue(anyString(), anyString(), anyInt(), anyString());
    }
}
