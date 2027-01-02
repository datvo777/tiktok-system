package com.shortvideo.video.domain;

import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.VideoEligibilityView;
import com.shortvideo.shared.audit.AdminAction;
import com.shortvideo.shared.audit.AdminActionRecorder;
import com.shortvideo.shared.audit.AuditActions;
import com.shortvideo.shared.audit.AuditTargets;
import com.shortvideo.shared.events.AggregateTypes;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.events.MediaEvents;
import com.shortvideo.shared.outbox.OutboxWriter;
import com.shortvideo.shared.revocation.DurableRevocationWriter;
import com.shortvideo.shared.revocation.RevocationClearCommand;
import com.shortvideo.shared.revocation.RevocationCommand;
import com.shortvideo.shared.revocation.RevocationSubject;
import com.shortvideo.video.api.AssetLifecycleState;
import com.shortvideo.video.api.ProcessingState;
import com.shortvideo.video.api.VideoDraft;
import com.shortvideo.video.api.VideoDraftRegistrar;
import com.shortvideo.video.api.VideoPlaybackDirectory;
import com.shortvideo.video.api.VideoProcessingDispatcher;
import com.shortvideo.video.api.VideoPlaybackView;
import com.shortvideo.video.api.VideoSummaryPage;
import com.shortvideo.video.api.VideoSummaryView;
import com.shortvideo.video.api.VideoView;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class VideoService implements VideoDraftRegistrar, VideoPlaybackDirectory, VideoProcessingDispatcher {

    private static final Logger log = LoggerFactory.getLogger(VideoService.class);
    private static final String PRODUCER = "short-video-backend";
    private static final String MODULE = "video";
    /**
     * The rungs of the worker's bitrate ladder, widest first. Advisory: the worker
     * picks the rungs it encodes from the source's own size (it never upscales),
     * so a job asking for all three may come back with fewer. The names are the
     * worker's directory names, which is what ends up in the asset paths.
     */
    private static final List<String> DEFAULT_RENDITIONS = List.of("high", "medium", "low");
    private static final Duration MAX_RETRY_BACKOFF = Duration.ofMinutes(10);
    /**
     * Tries a video gets when its transcode keeps running out of time. A failure that was the
     * machine's fault (MinIO, a killed process) is worth the full budget; a timeout usually means the
     * video is simply heavy, and each further try would hold a worker for the whole job timeout.
     */
    private static final int MAX_TIMEOUT_ATTEMPTS = 2;

    /** Revocation source type for admin lifecycle holds (quarantine/removal — brief section 16). */
    public static final com.shortvideo.shared.revocation.RevocationSource LIFECYCLE_SOURCE = com.shortvideo.shared.revocation.RevocationSource.LIFECYCLE;

    private final VideoJpaRepository repository;
    private final SupersededAssetJpaRepository supersededAssetRepository;
    private final OutboxWriter outboxWriter;
    private final MinioAssetVerifier assetVerifier;
    private final DurableRevocationWriter revocationWriter;
    private final AdminActionRecorder auditRecorder;
    /** Read-only: used to tell a creator whether their own video is actually published. */
    private final EligibilityDirectory eligibilityDirectory;
    private final TransactionTemplate transactions;
    private final int transcodeMaxAttempts;
    private final Duration transcodeRetryBackoff;
    private final MeterRegistry meters;

    public VideoService(
            VideoJpaRepository repository,
            SupersededAssetJpaRepository supersededAssetRepository,
            OutboxWriter outboxWriter,
            MinioAssetVerifier assetVerifier,
            DurableRevocationWriter revocationWriter,
            AdminActionRecorder auditRecorder,
            EligibilityDirectory eligibilityDirectory,
            PlatformTransactionManager transactionManager) {
        this(repository, supersededAssetRepository, outboxWriter, assetVerifier, revocationWriter,
                auditRecorder, eligibilityDirectory, transactionManager, 5, Duration.ofSeconds(30),
                new SimpleMeterRegistry());
    }

    @Autowired
    public VideoService(
            VideoJpaRepository repository,
            SupersededAssetJpaRepository supersededAssetRepository,
            OutboxWriter outboxWriter,
            MinioAssetVerifier assetVerifier,
            DurableRevocationWriter revocationWriter,
            AdminActionRecorder auditRecorder,
            EligibilityDirectory eligibilityDirectory,
            PlatformTransactionManager transactionManager,
            @Value("${shortvideo.lifecycle.transcode-max-attempts:5}") int transcodeMaxAttempts,
            @Value("${shortvideo.lifecycle.transcode-retry-backoff:30s}") Duration transcodeRetryBackoff,
            MeterRegistry meters) {
        this.transcodeMaxAttempts = transcodeMaxAttempts;
        this.transcodeRetryBackoff = transcodeRetryBackoff;
        this.meters = meters;
        this.repository = repository;
        this.supersededAssetRepository = supersededAssetRepository;
        this.outboxWriter = outboxWriter;
        this.assetVerifier = assetVerifier;
        this.revocationWriter = revocationWriter;
        this.auditRecorder = auditRecorder;
        this.eligibilityDirectory = eligibilityDirectory;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Called by the Upload module inside its own transaction (brief section 7.1).
     * Emits {@link EventTypes#VIDEO_METADATA_SET} so the eligibility projector (and
     * anything else that ends up caring, e.g. the Feed) learns the title/description
     * — the only time it will, since these never change after this call.
     */
    @Override
    @Transactional
    public VideoDraft createDraft(String ownerAccountId, String title, String description) {
        VideoEntity video = new VideoEntity(UUID.randomUUID(), UUID.fromString(ownerAccountId), title, description);
        VideoEntity saved = repository.saveAndFlush(video);
        appendMetadataSetEvent(saved);
        return new VideoDraft(
                saved.getVideoId().toString(),
                saved.getOwnerAccountId().toString(),
                saved.getAggregateVersion(),
                saved.getCreatedAt());
    }

    /** Called by the Upload module's expired-session reaper (brief section 7.1). No event: nothing consumed "drafted" either. */
    @Override
    @Transactional
    public void expireDraft(String videoId) {
        VideoEntity video = repository.findById(UUID.fromString(videoId)).orElse(null);
        if (video == null || !video.expireIfCreated()) {
            return;
        }
        repository.saveAndFlush(video);
        // A completion whose transaction failed after the verified copy was made leaves that copy
        // behind, and this draft will never be processed. expireIfCreated only acts on a draft that
        // never started processing, so this cannot reach the source of a completed upload.
        supersededAssetRepository.saveAndFlush(SupersededAssetEntity.sourceOf(video.getVideoId()));
    }

    /**
     * Consumes {@code video.upload.completed}: assigns processingVersion and
     * dispatches the transcode command in the same transaction/version bump (brief
     * section 13). Idempotent: a video already past CREATED is left untouched.
     */
    @Override
    @Transactional
    public boolean dispatchProcessing(String videoId, String sourceObjectKey) {
        VideoEntity video = repository
                .findById(UUID.fromString(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video: " + videoId));

        if (video.getProcessingState() != ProcessingState.CREATED) {
            return false; // already dispatched — redelivery no-op
        }

        int version = video.dispatchProcessing(sourceObjectKey);
        VideoEntity saved = repository.saveAndFlush(video);

        String jobId = saved.getVideoId() + ":" + version;
        var payload = new MediaEvents.MediaJobCommand(
                jobId, saved.getVideoId().toString(), version, sourceObjectKey, DEFAULT_RENDITIONS, 1);

        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                EventTypes.MEDIA_JOB_DISPATCHED,
                1,
                AggregateTypes.VIDEO,
                saved.getVideoId().toString(),
                saved.getAggregateVersion(),
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
        return true;
    }

    /**
     * Checks that the assets a COMPLETED result names are really in the store. Meant to run before
     * the transaction that calls {@link #applyMediaResult} opens: it stats every playlist and lists
     * the segments, and doing that with a database connection checked out, and the inbox row
     * uncommitted, ties both up for as long as the object store takes to answer.
     *
     * @return the verdict (false as well when a key lies outside {@code processed/{videoId}/{version}/}),
     *         or null for a result with no assets to check (a FAILED one)
     * @throws VideoExceptions.AssetStoreUnavailable if MinIO could not be asked, which decides nothing
     */
    Boolean verifyAssets(MediaEvents.MediaResultCommand result) {
        if (!"COMPLETED".equals(result.outcome()) || result.assets() == null) {
            return null;
        }
        String prefix = "processed/" + result.videoId() + "/" + result.processingVersion() + "/";
        if (!underPrefix(prefix, result.assets().masterPlaylist())
                || !result.assets().variantPlaylists().stream().allMatch(key -> underPrefix(prefix, key))) {
            // The result is not authoritative (Rule 16): a key outside this video's own version could
            // point at another video's objects, which would pass the existence check below.
            log.warn("Transcode result for video {} names assets outside {}; treated as not durable",
                    result.videoId(), prefix);
            return false;
        }
        return assetVerifier.verify(
                result.assets().masterPlaylist(),
                result.assets().variantPlaylists(),
                result.assets().segmentCount());
    }

    private static boolean underPrefix(String prefix, String key) {
        return key != null && key.startsWith(prefix) && !key.contains("..");
    }

    /**
     * Consumes {@code media.results.v1} (brief section 11.1). A stale
     * processingVersion, or a video already terminal for the current version, is a
     * silent no-op — the worker's redelivered command produces exactly one durable
     * transition. Not silent to the metrics: each ignored result is counted by reason.
     *
     * @param assetsValid what {@link #verifyAssets} said for this result
     */
    @Transactional
    void applyMediaResult(MediaEvents.MediaResultCommand result, Boolean assetsValid) {
        VideoEntity video = repository.findById(UUID.fromString(result.videoId())).orElse(null);
        if (video == null) {
            ignored("unknown_video");
            log.warn("Transcode result for unknown video {} ignored", result.videoId());
            return;
        }
        if (video.isRemoved()) {
            // Removed while the worker was transcoding. Marking it READY would announce a video
            // that is gone, and whatever the worker wrote under this version may have landed after
            // the removal's own purge ran, so schedule that prefix again. Idempotent: an empty or
            // already-purged prefix is not an error.
            supersededAssetRepository.saveAndFlush(
                    new SupersededAssetEntity(video.getVideoId(), result.processingVersion(), null, List.of()));
            ignored("removed");
            return;
        }
        if (video.getProcessingVersion() == null || video.getProcessingVersion() != result.processingVersion()) {
            ignored("stale_version");
            return; // stale processingVersion — ignore
        }
        if (video.getProcessingState() != ProcessingState.TRANSCODING) {
            if (video.getProcessingState() == ProcessingState.FAILED && "COMPLETED".equals(result.outcome())) {
                // The watchdog (or an exhausted retry) failed this version before the worker finished.
                // The worker has now written its output, after the purge that was scheduled when the
                // video failed, and nothing serves it: a FAILED video is not READY, and a reprocess
                // writes a new version. So it is storage to reclaim, the same as for a removed video.
                schedulePartialOutputPurge(video);
            }
            ignored("already_terminal");
            return; // already terminal for this version — idempotent no-op
        }

        if ("COMPLETED".equals(result.outcome()) && result.assets() != null
                && Objects.requireNonNull(assetsValid, "verifyAssets must run before applyMediaResult")) {
            video.markReady(
                    result.assets().masterPlaylist(),
                    result.assets().variantPlaylists(),
                    result.assets().segmentCount(),
                    result.assets().durationSeconds());
            VideoEntity saved = repository.saveAndFlush(video);
            appendReadyEvent(saved);
        } else {
            String failureClass = "COMPLETED".equals(result.outcome()) ? "TRANSIENT" : result.failureClass();
            failureClass = failureClass == null ? "TERMINAL" : failureClass;
            int budget = MediaEvents.MediaResultCommand.TIMEOUT.equals(result.failureReason())
                    ? Math.min(transcodeMaxAttempts, MAX_TIMEOUT_ATTEMPTS)
                    : transcodeMaxAttempts;
            if ("TRANSIENT".equals(failureClass) && video.getTranscodeAttempt() < budget) {
                retryTranscode(video, budget);
                return;
            }
            video.markFailed(failureClass);
            VideoEntity saved = repository.saveAndFlush(video);
            appendFailedEvent(saved);
            // Counted once the video is actually FAILED, so a TRANSIENT here means the retry budget
            // is spent; the tries that were absorbed are video.transcode.retried.
            meters.counter("video.transcode.failed", "failureClass", failureClass).increment();
            if ("TRANSIENT".equals(failureClass)) {
                schedulePartialOutputPurge(saved);
            }
        }
    }

    /**
     * A transient failure can strike while the worker is promoting its output, leaving some files
     * under {@code processed/{videoId}/{version}/}. That version is never served (the video is not
     * READY for it, and a late result for it is ignored), and a reprocess writes a new version, so
     * the prefix is only storage to reclaim. A terminal failure is reported before anything is
     * promoted, so it has nothing to clean. Idempotent: an empty prefix is not an error.
     */
    private void schedulePartialOutputPurge(VideoEntity video) {
        supersededAssetRepository.saveAndFlush(
                new SupersededAssetEntity(video.getVideoId(), video.getProcessingVersion(), null, List.of()));
    }

    /**
     * A TRANSIENT failure with budget left (brief section 11.1). Five tries with a 30s base wait
     * 30s, 1m, 2m and 4m between them: about eight minutes in all, which is meant to outlast a
     * MinIO or broker restart. A shorter window fails every video in flight at once during one, and
     * each then needs a manual reprocess. A failure the worker reports as a timeout gets two tries
     * at most, since a heavy video times out again. The wait before the last try plus a full job
     * (15 minutes) stays well inside the watchdog's 60 minutes.
     *
     * <p>The video stays TRANSCODING and
     * the same jobId is dispatched again, so the worker re-derives the same prefixes. The command
     * is held back by an exponential backoff (base, 2x base, 4x base, capped at ten minutes, then
     * spread by +/-20% so videos that failed together do not retry together) through the outbox's
     * availability time. No {@code video.processing.failed} goes out until the budget
     * is spent, so the uploader is not told about a failure that is still being retried.
     */
    private void retryTranscode(VideoEntity video, int budget) {
        long failedAttempt = video.getTranscodeAttempt();
        video.retryTranscode();
        VideoEntity saved = repository.saveAndFlush(video);

        Duration delay = transcodeRetryBackoff.multipliedBy(1L << Math.min(failedAttempt - 1, 20));
        if (delay.compareTo(MAX_RETRY_BACKOFF) > 0) {
            delay = MAX_RETRY_BACKOFF;
        }
        delay = jittered(delay, ThreadLocalRandom.current().nextDouble());
        Instant now = Instant.now();
        var payload = new MediaEvents.MediaJobCommand(
                saved.getVideoId() + ":" + saved.getProcessingVersion(),
                saved.getVideoId().toString(),
                saved.getProcessingVersion(),
                saved.getSourceObjectKey(),
                DEFAULT_RENDITIONS,
                saved.getTranscodeAttempt());
        outboxWriter.append(
                new EventEnvelope<>(
                        UUID.randomUUID(),
                        EventTypes.MEDIA_JOB_DISPATCHED,
                        1,
                        AggregateTypes.VIDEO,
                        saved.getVideoId().toString(),
                        saved.getAggregateVersion(),
                        now,
                        PRODUCER,
                        MODULE,
                        MDC.get("correlationId"),
                        null,
                        payload),
                now.plus(delay));
        meters.counter("video.transcode.retried").increment();
        log.warn("Transcode of video {} failed transiently (attempt {} of {}); retrying in {}",
                saved.getVideoId(), failedAttempt, budget, delay);
    }

    /**
     * Spreads a delay over 80%..120% of itself. A MinIO or broker outage fails every job in flight
     * at about the same moment, and identical backoffs would send them all back at the same moment
     * as well. {@code unit} is a uniform draw from [0, 1), passed in so the spread can be tested.
     */
    static Duration jittered(Duration delay, double unit) {
        return Duration.ofMillis(Math.round(delay.toMillis() * (0.8 + 0.4 * unit)));
    }

    /**
     * Ends a transcode that has produced no result in time. Re-reads the video under its row lock:
     * it was selected a moment ago, and the worker's result may have landed since, in which case
     * the video is no longer TRANSCODING (or has been touched since the cutoff) and is left alone.
     * Marked TRANSIENT, so the uploader is told to try again and an admin can reprocess it.
     *
     * <p>A result that arrives after this is ignored like any result for a video already terminal
     * for that version; the assets it wrote are not served and are replaced by a reprocess.
     */
    @Transactional
    boolean failIfStillTranscoding(String videoId, Instant cutoff) {
        VideoEntity video = repository.findForUpdate(UUID.fromString(videoId)).orElse(null);
        if (video == null
                || video.getProcessingState() != ProcessingState.TRANSCODING
                || !video.getUpdatedAt().isBefore(cutoff)) {
            return false;
        }
        video.markFailed("TRANSIENT");
        VideoEntity saved = repository.saveAndFlush(video);
        appendFailedEvent(saved);
        schedulePartialOutputPurge(saved);
        return true;
    }

    /**
     * The watchdog's counterpart for a video removed while it was transcoding. Removal purged
     * {@code processed/{videoId}/{version}/} within minutes, which can be before the worker wrote
     * anything; the late result schedules the purge again, but a result that never arrives (the
     * worker died after promoting, or the record was dead-lettered) would leave the output in the
     * store for good. Past the cutoff no worker can still be writing, so the prefix is purged once
     * more and the video is closed so the sweep does not find it again. Nothing is announced: the
     * video is gone, and a {@code video.processing.failed} for it would tell the uploader about a
     * video they or an admin removed.
     */
    @Transactional
    boolean reclaimRemovedIfStillTranscoding(String videoId, Instant cutoff) {
        VideoEntity video = repository.findForUpdate(UUID.fromString(videoId)).orElse(null);
        if (video == null
                || !video.isRemoved()
                || video.getProcessingState() != ProcessingState.TRANSCODING
                || !video.getUpdatedAt().isBefore(cutoff)) {
            return false;
        }
        video.markFailed("TRANSIENT");
        schedulePartialOutputPurge(repository.saveAndFlush(video));
        return true;
    }

    /** Reacts to {@code video.moderation.rejected} (brief section 18, Milestone 6). */
    @Transactional
    void retainAsRejected(String videoId) {
        VideoEntity video = repository.findById(UUID.fromString(videoId)).orElse(null);
        if (video == null || !video.retainAsRejected()) {
            return; // draft not created yet, or already retained — tolerate out-of-order delivery
        }
        appendLifecycleSnapshotEvent(repository.saveAndFlush(video));
    }

    /**
     * Whether the video's files are all still in the object store. Not transactional, and not to be
     * called inside a transaction: it stats every asset in MinIO, and holding a pooled connection
     * across that network I/O is what turns a slow object store into connection-pool exhaustion.
     * A missing video has nothing to restore, so it reads as not valid.
     */
    boolean assetsVerifiablyPresent(String videoId) {
        VideoEntity video = repository.findById(UUID.fromString(videoId)).orElse(null);
        return video != null
                && assetVerifier.verify(
                        video.getMasterPlaylistKey(),
                        video.getVariantPlaylists(),
                        video.getSegmentCount() == null ? 0 : video.getSegmentCount());
    }

    /**
     * Reacts to {@code video.moderation.reinstated} (brief section 18: "asset
     * lifecycle returns to ACTIVE if valid"). Leaves an admin quarantine alone: that hold is lifted only
     * by {@link #restoreFromQuarantine}, which also clears its revocation.
     *
     * @param assetsValid the result of {@link #assetsVerifiablyPresent}, taken by the caller before it
     *                    opened the transaction this runs in
     */
    @Transactional
    void restoreAfterReinstatement(String videoId, boolean assetsValid) {
        VideoEntity video = repository.findById(UUID.fromString(videoId)).orElse(null);
        if (video == null) {
            return;
        }
        if (!assetsValid && video.getAssetLifecycleState() == AssetLifecycleState.REJECTED_RETAINED) {
            // Not an error to retry: the files are not there. But the video was reinstated and will not
            // be served, and nothing else says so, so it is counted and logged for someone to look at.
            meters.counter("video.restore.skipped", "reason", "assets_missing").increment();
            log.warn("Video {} was reinstated but its assets are not verifiably present; leaving it retained", videoId);
            return;
        }
        if (video.restoreAfterReinstatement(assetsValid)) {
            appendLifecycleSnapshotEvent(repository.saveAndFlush(video));
        }
    }

    /** Admin lifecycle hold, independent of moderation (brief section 18, Milestone 6). */
    @Transactional
    public void quarantine(String videoId, String reason, String actorAccountId) {
        VideoEntity video = repository
                .findForUpdate(UUID.fromString(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));
        if (!video.quarantine()) {
            return; // already held — not a new action, so nothing to audit
        }
        VideoEntity saved = repository.saveAndFlush(video);
        appendLifecycleSnapshotEvent(saved);
        revocationWriter.activate(new RevocationCommand(
                RevocationSubject.VIDEO, saved.getVideoId().toString(), LIFECYCLE_SOURCE, saved.getLifecycleVersion(), reason));
        auditRecorder.record(AdminAction.of(
                actorAccountId, AuditActions.VIDEO_QUARANTINED, AuditTargets.VIDEO, videoId, reason));
    }

    /**
     * Reverses an admin quarantine, only if the assets are still verifiably present.
     *
     * <p>The MinIO check runs before the transaction opens: {@code verify()} stats
     * the master playlist and every variant, so performing it with a connection
     * checked out pins that connection across several round trips to a system that
     * can be slow or down. Re-reading the entity inside the transaction keeps the
     * write itself guarded by optimistic locking, so the brief gap between checking
     * the assets and applying the decision cannot produce a lost update.
     */
    public void restoreFromQuarantine(String videoId, String actorAccountId) {
        VideoEntity video = repository
                .findById(UUID.fromString(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));
        boolean assetsValid = assetVerifier.verify(
                video.getMasterPlaylistKey(),
                video.getVariantPlaylists(),
                video.getSegmentCount() == null ? 0 : video.getSegmentCount());

        transactions.executeWithoutResult(status -> {
            VideoEntity fresh = repository
                    .findForUpdate(UUID.fromString(videoId))
                    .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));
            long previousLifecycleVersion = fresh.getLifecycleVersion();
            if (!fresh.releaseQuarantine(assetsValid)) {
                throw new VideoExceptions.VideoNotReady("Assets are not verifiably present; cannot restore");
            }
            VideoEntity saved = repository.saveAndFlush(fresh);
            appendLifecycleSnapshotEvent(saved);
            revocationWriter.clear(new RevocationClearCommand(
                    RevocationSubject.VIDEO, saved.getVideoId().toString(), LIFECYCLE_SOURCE, previousLifecycleVersion));
            // Inside the lambda so the audit row shares this transaction, as it
            // does everywhere else — a restore that rolls back must not leave a
            // record claiming it happened.
            auditRecorder.record(AdminAction.of(
                    actorAccountId, AuditActions.VIDEO_RESTORED, AuditTargets.VIDEO, videoId));
        });
    }

    /** Admin takedown (brief section 18 "remove video"): schedules the current version's assets for deletion. */
    @Transactional
    public void remove(String videoId, String reason, String actorAccountId) {
        removeInternal(videoId, reason, actorAccountId, AuditActions.VIDEO_REMOVED, null);
    }

    /**
     * A creator deleting their own video.
     *
     * <p>Runs the identical lifecycle to an admin takedown — schedule the assets
     * for deletion, revoke, record the superseded assets for the cleanup job —
     * because "gone" has to mean the same thing however it was asked for. Only
     * two things differ: the caller must be the owner, and the audit records it
     * as the creator's own action rather than a moderation decision.
     *
     * <p>Before this there was no owner-facing delete at all: publish was
     * one-way, and a creator who uploaded the wrong file had to ask an
     * administrator to take it down.
     *
     * <p>Publication follows on its own — {@code PublicationService} reacts to
     * the lifecycle snapshot this appends and moves the video to REMOVED — so
     * there is no second write here to keep in step.
     */
    @Transactional
    public void deleteByOwner(String videoId, String ownerAccountId) {
        removeInternal(videoId, null, ownerAccountId, AuditActions.VIDEO_DELETED_BY_OWNER, ownerAccountId);
    }

    /**
     * @param requiredOwnerAccountId when non-null, the call is refused unless the
     *     video belongs to this account.
     */
    private void removeInternal(
            String videoId,
            String reason,
            String actorAccountId,
            String auditAction,
            String requiredOwnerAccountId) {
        VideoEntity video = repository
                .findById(UUID.fromString(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));
        if (requiredOwnerAccountId != null
                && !requiredOwnerAccountId.equals(video.getOwnerAccountId().toString())) {
            // Same answer as a missing video: whether an id exists but belongs to
            // somebody else is not something a caller needs to learn.
            throw new VideoExceptions.VideoNotFound("No such video");
        }
        if (!video.scheduleForDeletion()) {
            return; // already scheduled — not a new action, so nothing to audit
        }
        auditRecorder.record(AdminAction.of(
                actorAccountId, auditAction, AuditTargets.VIDEO, videoId, reason));
        VideoEntity saved = repository.saveAndFlush(video);
        appendLifecycleSnapshotEvent(saved);
        revocationWriter.activate(new RevocationCommand(
                RevocationSubject.VIDEO, saved.getVideoId().toString(), LIFECYCLE_SOURCE, saved.getLifecycleVersion(), reason));
        if (saved.getProcessingVersion() != null) {
            supersededAssetRepository.saveAndFlush(new SupersededAssetEntity(
                    saved.getVideoId(), saved.getProcessingVersion(), saved.getMasterPlaylistKey(), saved.getVariantPlaylists()));
        }
        // The verified source is not under processed/, so removing the processed prefix leaves it
        // behind. Reprocessing never reaches here and keeps the source it re-reads from.
        supersededAssetRepository.saveAndFlush(SupersededAssetEntity.sourceOf(saved.getVideoId()));
    }

    /**
     * Admin-triggered redispatch of an already-processed video (brief section
     * 7.1 "reprocessing"). The previous version's assets are left servable until
     * this transaction commits, then handed to the cleanup job under their own
     * superseded-asset row — never deleted synchronously on the request path.
     */
    @Transactional
    public void reprocess(String videoId, String actorAccountId) {
        VideoEntity video = repository
                .findForUpdate(UUID.fromString(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));
        if (video.isRemoved()) {
            // Its source is purged on removal, and reprocessing would write assets nobody serves.
            throw new VideoExceptions.VideoNotFound("No such video");
        }
        if (video.getAssetLifecycleState() == AssetLifecycleState.QUARANTINED) {
            throw new VideoExceptions.VideoNotReady("Video is quarantined; restore it before reprocessing");
        }
        if (video.getSourceObjectKey() == null
                || supersededAssetRepository.existsByVideoIdAndPurgePrefixIsNotNull(video.getVideoId())) {
            // Never uploaded, or the source was reclaimed after a terminal failure went unretried.
            throw new VideoExceptions.VideoNotReady("No source object to reprocess from");
        }
        if (video.getProcessingState() == ProcessingState.TRANSCODING) {
            return; // a job is already in flight — redelivery/duplicate-click no-op
        }
        // What it is being reprocessed from, so the audit shows a retry of a TERMINAL failure (which
        // will usually fail the same way unless its cause was fixed) apart from a routine re-run.
        String from = video.getProcessingState()
                + (video.getFailureClass() == null ? "" : "/" + video.getFailureClass());
        auditRecorder.record(AdminAction.of(
                actorAccountId, AuditActions.VIDEO_REPROCESSED, AuditTargets.VIDEO, videoId, "from " + from));

        Integer previousVersion = video.getProcessingVersion();
        String previousMaster = video.getMasterPlaylistKey();
        List<String> previousVariants = video.getVariantPlaylists();

        int version = video.dispatchReprocessing(video.getSourceObjectKey());
        VideoEntity saved = repository.saveAndFlush(video);

        if (previousVersion != null && previousMaster != null) {
            supersededAssetRepository.saveAndFlush(
                    new SupersededAssetEntity(saved.getVideoId(), previousVersion, previousMaster, previousVariants));
        }

        String jobId = saved.getVideoId() + ":" + version;
        var payload = new MediaEvents.MediaJobCommand(
                jobId, saved.getVideoId().toString(), version, saved.getSourceObjectKey(), DEFAULT_RENDITIONS, 1);
        append(saved, EventTypes.MEDIA_JOB_DISPATCHED, payload);
    }

    @Transactional(readOnly = true)
    public VideoView findForPolling(String videoId, String callerAccountId) {
        VideoEntity video = repository
                .findById(parseId(videoId))
                .orElseThrow(() -> new VideoExceptions.VideoNotFound("No such video"));

        // Owner-only (brief section 12.3): processing status is not a public
        // read model. Public discovery is the Feed module's job (Milestone 4).
        if (!video.getOwnerAccountId().toString().equals(callerAccountId)) {
            log.debug("Video {} requested by non-owner {} (owner is {})",
                    videoId, callerAccountId, video.getOwnerAccountId());
            throw new VideoExceptions.VideoNotFound("No such video");
        }
        return toView(video);
    }

    private static final int MINE_PAGE_SIZE = 20;

    /**
     * Owner's own video list — lets a creator find a past rejection to appeal
     * without keeping the original upload tab open (brief section 12.3 covers
     * only the single-video poll; nothing previously listed a creator's history).
     */
    @Transactional(readOnly = true)
    public VideoSummaryPage listMine(String ownerAccountId, int page) {
        Page<VideoEntity> result = repository.findByOwnerAccountIdOrderByCreatedAtDesc(
                UUID.fromString(ownerAccountId), PageRequest.of(page, MINE_PAGE_SIZE));
        List<VideoEntity> videos = result.getContent();

        // One batched read for the whole page rather than a lookup per row: the
        // creator's list needs to say whether each video is actually published,
        // and this projection is where publication state is visible from here.
        Map<String, String> publicationStates = videos.isEmpty()
                ? Map.of()
                : eligibilityDirectory
                        .findVideoEligibilities(videos.stream().map(v -> v.getVideoId().toString()).toList())
                        .stream()
                        .filter(v -> v.publicationState() != null)
                        .collect(Collectors.toMap(
                                VideoEligibilityView::videoId,
                                VideoEligibilityView::publicationState,
                                (first, second) -> first));

        return new VideoSummaryPage(
                videos.stream()
                        .map(v -> toSummary(v, publicationStates.get(v.getVideoId().toString())))
                        .toList(),
                result.hasNext());
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<VideoPlaybackView> findForPlayback(String videoId) {
        UUID id;
        try {
            id = UUID.fromString(videoId);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
        return repository.findById(id).map(video -> new VideoPlaybackView(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getProcessingState(),
                video.getProcessingVersion(),
                video.getDurabilityState(),
                video.getAssetLifecycleState(),
                video.getLegalServingState(),
                video.getAggregateVersion(),
                video.getLifecycleVersion()));
    }

    private void appendMetadataSetEvent(VideoEntity video) {
        var payload = new VideoEvents.VideoMetadataSet(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getTitle(),
                video.getDescription(),
                video.getAggregateVersion());
        append(video, EventTypes.VIDEO_METADATA_SET, payload);
    }

    private void ignored(String reason) {
        meters.counter("video.transcode.result.ignored", "reason", reason).increment();
    }

    private void appendReadyEvent(VideoEntity video) {
        var payload = new VideoEvents.VideoProcessingReady(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getProcessingVersion(),
                video.getAggregateVersion(),
                video.getMasterPlaylistKey(),
                video.getVariantPlaylists(),
                video.getSegmentCount() == null ? 0 : video.getSegmentCount(),
                video.getDurationSeconds() == null ? 0.0 : video.getDurationSeconds(),
                video.getAssetLifecycleState(),
                video.getLegalServingState());
        append(video, EventTypes.VIDEO_PROCESSING_READY, payload);
    }

    /**
     * Broadcasts an assetLifecycleState-only change (retain/restore/quarantine/
     * remove — Milestone 6). Deliberately a distinct event type from {@link
     * #appendReadyEvent}: a consumer that treats VIDEO_PROCESSING_READY as "a
     * transcode job just completed" (the Publication coordinator does) must not
     * see it here, or it will reevaluate publication state on a signal that says
     * nothing about processing.
     */
    private void appendLifecycleSnapshotEvent(VideoEntity video) {
        var payload = new VideoEvents.VideoLifecycleChanged(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getAssetLifecycleState().name(),
                video.getAggregateVersion());
        append(video, EventTypes.VIDEO_LIFECYCLE_CHANGED, payload);
    }

    private void appendFailedEvent(VideoEntity video) {
        var payload = new VideoEvents.VideoProcessingFailed(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getProcessingVersion(),
                video.getAggregateVersion(),
                video.getFailureClass());
        append(video, EventTypes.VIDEO_PROCESSING_FAILED, payload);
    }

    private void append(VideoEntity video, String eventType, Object payload) {
        outboxWriter.append(new EventEnvelope<>(
                UUID.randomUUID(),
                eventType,
                1,
                AggregateTypes.VIDEO,
                video.getVideoId().toString(),
                video.getAggregateVersion(),
                Instant.now(),
                PRODUCER,
                MODULE,
                MDC.get("correlationId"),
                null,
                payload));
    }

    private static VideoView toView(VideoEntity video) {
        return new VideoView(
                video.getVideoId().toString(),
                video.getOwnerAccountId().toString(),
                video.getProcessingState(),
                video.getProcessingVersion(),
                video.getDurabilityState(),
                video.getAssetLifecycleState(),
                video.getFailureClass(),
                video.getAggregateVersion(),
                video.getCreatedAt());
    }

    private static VideoSummaryView toSummary(VideoEntity video, String publicationState) {
        return new VideoSummaryView(
                video.getVideoId().toString(),
                video.getTitle(),
                video.getProcessingState(),
                video.getAssetLifecycleState(),
                publicationState,
                video.getCreatedAt());
    }

    private static UUID parseId(String videoId) {
        try {
            return UUID.fromString(videoId);
        } catch (IllegalArgumentException e) {
            throw new VideoExceptions.VideoNotFound("No such video");
        }
    }
}
