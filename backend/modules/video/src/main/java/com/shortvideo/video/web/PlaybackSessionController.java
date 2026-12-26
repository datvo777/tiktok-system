package com.shortvideo.video.web;

import java.util.Locale;
import java.util.UUID;
import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.account.api.AccountView;
import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.PublicEligibility;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationCache;
import com.shortvideo.shared.revocation.RevocationChecks;
import com.shortvideo.shared.revocation.RevocationSubject;
import com.shortvideo.shared.security.AuthenticatedAccount;
import com.shortvideo.shared.security.ClientIpResolver;
import com.shortvideo.shared.security.DeviceIdentity;
import com.shortvideo.shared.security.PlaybackCookies;
import com.shortvideo.shared.security.PlaybackMode;
import com.shortvideo.shared.security.PlaybackTokenService;
import com.shortvideo.video.api.VideoPlaybackView;
import com.shortvideo.video.domain.PublicPlaybackRateLimiter;
import com.shortvideo.video.domain.VideoExceptions;
import com.shortvideo.video.domain.VideoService;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Playback-session issuance (brief section 8, section 12). Byte delivery itself is
 * the media gateway's job (playback module); this only decides whether a session
 * cookie may be minted, using the same authority order the gateway re-checks on
 * every request: trusted persisted state, then Redis deny, then durable
 * PostgreSQL revocation, then (for public sessions) a durable eligibility allow.
 */
@RestController
@RequestMapping("/api/v1/videos")
@Tag(name = "Playback session")
public class PlaybackSessionController {

    private static final Logger log = LoggerFactory.getLogger(PlaybackSessionController.class);

    /** The one answer to every refused public session: anyone may ask, so it must not say why. */
    private static final String PUBLIC_REFUSAL = "This video is not available for playback";

    /**
     * Public session requests that were decided, tagged {@code outcome} and {@code reason}. A request that
     * fails on a dependency is not counted here; it shows in the HTTP server metrics as a 5xx.
     */
    private static final String PUBLIC_SESSION_COUNTER = "playback.public_session";

    private final VideoService videoService;
    private final AccountDirectory accountDirectory;
    private final EligibilityDirectory eligibilityDirectory;
    private final RevocationCache revocationCache;
    private final DurableRevocationReader revocationReader;
    private final PlaybackTokenService tokenService;
    private final PlaybackCookies playbackCookies;
    private final DeviceIdentity deviceIdentity;
    private final PublicPlaybackRateLimiter publicRateLimiter;
    private final ClientIpResolver clientIpResolver;
    private final MeterRegistry meterRegistry;

    public PlaybackSessionController(
            VideoService videoService,
            AccountDirectory accountDirectory,
            EligibilityDirectory eligibilityDirectory,
            RevocationCache revocationCache,
            DurableRevocationReader revocationReader,
            PlaybackTokenService tokenService,
            PlaybackCookies playbackCookies,
            DeviceIdentity deviceIdentity,
            PublicPlaybackRateLimiter publicRateLimiter,
            ClientIpResolver clientIpResolver,
            MeterRegistry meterRegistry) {
        this.videoService = videoService;
        this.accountDirectory = accountDirectory;
        this.eligibilityDirectory = eligibilityDirectory;
        this.revocationCache = revocationCache;
        this.revocationReader = revocationReader;
        this.tokenService = tokenService;
        this.playbackCookies = playbackCookies;
        this.deviceIdentity = deviceIdentity;
        this.publicRateLimiter = publicRateLimiter;
        this.clientIpResolver = clientIpResolver;
        this.meterRegistry = meterRegistry;
    }

    @PostMapping("/{videoId}/preview-playback-session")
    @Operation(summary = "Owner-only preview session; does not require moderation or publication")
    public ResponseEntity<VideoDtos.PlaybackSessionResponse> preview(
            @PathVariable UUID videoId, @AuthenticationPrincipal AuthenticatedAccount caller) {

        VideoPlaybackView video = videoService
                .findForPlayback(videoId.toString())
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));

        if (!video.ownerAccountId().equals(caller.accountId())) {
            // Same response as a missing video: do not confirm existence to a non-owner.
            throw new VideoExceptions.VideoNotFound("No such video");
        }
        if (video.currentProcessingVersion() == null || !video.ownerPreviewEligible(video.currentProcessingVersion())) {
            throw new VideoExceptions.VideoNotReady("Video is not ready for preview");
        }

        AccountView owner = accountDirectory
                .find(video.ownerAccountId())
                .orElseThrow(() -> new VideoExceptions.VideoNotReady("Owner account is unknown"));
        if (!owner.isEligible()) {
            throw new VideoExceptions.VideoNotReady("Owner account is not active");
        }

        if (isRevoked(RevocationSubject.VIDEO, video.videoId())
                || isRevoked(RevocationSubject.ACCOUNT, video.ownerAccountId())) {
            throw new VideoExceptions.VideoNotReady("Playback is currently restricted");
        }

        int processingVersion = video.currentProcessingVersion();
        var issued = tokenService.issue(caller.accountId(), videoId.toString(), processingVersion, PlaybackMode.OWNER_PREVIEW);
        var cookie = playbackCookies.cookie(issued.token(), issued.expiresAt(), videoId.toString(), processingVersion);

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(new VideoDtos.PlaybackSessionResponse(
                        videoId.toString(), processingVersion, PlaybackMode.OWNER_PREVIEW, issued.expiresAt()));
    }

    @PostMapping("/{videoId}/public-playback-session")
    @Operation(summary = "Public session; requires the full eligibility invariant (brief section 8)")
    public ResponseEntity<VideoDtos.PlaybackSessionResponse> publicSession(
            @PathVariable UUID videoId,
            @AuthenticationPrincipal AuthenticatedAccount caller,
            HttpServletRequest request) {

        // Before any state is read, so a throttled caller costs the database nothing.
        try {
            publicRateLimiter.checkAllowed(clientIpResolver.resolve(request));
        } catch (VideoExceptions.PlaybackSessionRateLimited e) {
            countPublicSession("throttled", "rate_limited");
            throw e;
        }

        // Not found, not eligible and revoked all get the same refusal.
        PublicEligibility eligibility = PublicEligibility.evaluate(eligibilityDirectory, videoId.toString());
        if (eligibility instanceof PublicEligibility.Refused refused) {
            throw refusePublic(
                    videoId, refused.reason().name().toLowerCase(Locale.ROOT), refused.reason().description());
        }
        PublicEligibility.Allowed allowed = (PublicEligibility.Allowed) eligibility;

        if (isRevoked(RevocationSubject.VIDEO, videoId.toString())) {
            throw refusePublic(videoId, "video_revoked", "Video is revoked");
        }
        if (isRevoked(RevocationSubject.ACCOUNT, allowed.creatorAccountId())) {
            throw refusePublic(videoId, "creator_revoked", "Creator account is revoked");
        }

        int processingVersion = allowed.video().processingVersion();

        // A signed-out viewer is bound to their browser rather than to an
        // account. The viewer id was previously the literal string "anonymous",
        // which every signed-out viewer would have shared -- so one leaked
        // playback cookie would have worked for all of them. A per-device id
        // keeps the gateway's "the cookie is not enough on its own" property.
        String deviceId = null;
        String viewerId;
        if (caller != null) {
            viewerId = caller.accountId();
        } else {
            deviceId = deviceIdentity.fromRequest(request).orElseGet(deviceIdentity::newDeviceId);
            viewerId = DeviceIdentity.viewerId(deviceId);
        }

        var issued = tokenService.issue(viewerId, videoId.toString(), processingVersion, PlaybackMode.PUBLIC);
        var cookie = playbackCookies.cookie(issued.token(), issued.expiresAt(), videoId.toString(), processingVersion);

        ResponseEntity.BodyBuilder response =
                ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString());
        if (deviceId != null) {
            // Re-sent every time: harmless when the browser already has it, and it
            // is what establishes the device on a first visit.
            response.header(HttpHeaders.SET_COOKIE, deviceIdentity.cookie(deviceId).toString());
        }
        countPublicSession("issued", "none");
        return response.body(new VideoDtos.PlaybackSessionResponse(
                videoId.toString(), processingVersion, PlaybackMode.PUBLIC, issued.expiresAt()));
    }

    private boolean isRevoked(RevocationSubject subjectType, String subjectId) {
        return RevocationChecks.isBlocked(revocationCache, revocationReader, subjectType, subjectId);
    }

    private VideoExceptions.VideoNotReady refusePublic(UUID videoId, String reasonTag, String reason) {
        countPublicSession("refused", reasonTag);
        log.info("Refused a public playback session for video {}: {}", videoId, reason);
        return new VideoExceptions.VideoNotReady(PUBLIC_REFUSAL);
    }

    private void countPublicSession(String outcome, String reason) {
        meterRegistry.counter(PUBLIC_SESSION_COUNTER, "outcome", outcome, "reason", reason).increment();
    }
}
