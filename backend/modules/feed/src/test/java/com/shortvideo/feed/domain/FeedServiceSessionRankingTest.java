package com.shortvideo.feed.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.shortvideo.eligibility.api.EligibilityDirectory;
import com.shortvideo.eligibility.api.VideoEligibilityView;
import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationSubject;
import com.shortvideo.social.api.SocialDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A signed-in viewer's own watching reorders their ranking (watched videos drop
 * to the "seen" tier), and a page is an offset into that ranking. If the ranking
 * is recomputed between two pages, the offsets stop lining up and the unseen
 * videos in between are never shown. These pin that the pages of one session are
 * cut from one ranking, with a clock the test controls instead of a sleep.
 */
class FeedServiceSessionRankingTest {

    private static final String VIEWER = "viewer-1";
    private static final int VIDEOS = 60;

    private final EligibilityDirectory eligibility = mock(EligibilityDirectory.class);
    private final SocialDirectory social = mock(SocialDirectory.class);
    private final DurableRevocationReader revocations = mock(DurableRevocationReader.class);
    private final Set<String> viewed = new HashSet<>();
    private final Set<String> revokedVideos = new HashSet<>();
    private final FeedProperties properties = new FeedProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ClockedCache cache = new ClockedCache();
    private final List<VideoEligibilityView> candidates = new ArrayList<>();
    private FeedService service;

    @BeforeEach
    void setUp() {
        // No exploration noise and no engagement: the order is freshness alone, so
        // it is fully determined and any difference between two rankings is the
        // seen tier's doing.
        properties.setExplorationWeight(0);
        properties.setCacheTtl(Duration.ofSeconds(30));
        properties.setRankingSessionTtl(Duration.ofMinutes(30));

        Instant now = Instant.now();
        candidates.clear();
        for (int i = 0; i < VIDEOS; i++) {
            // v00 is the freshest, so it ranks first.
            candidates.add(video(String.format("v%02d", i), now.minusSeconds(60L * i)));
        }
        when(eligibility.findEligibleVideosWithEligibleCreators(anyInt())).thenReturn(candidates);
        // The projection the cached references are hydrated from.
        when(eligibility.findVideoEligibilities(anyCollection())).thenAnswer(inv -> {
            Collection<String> wanted = inv.getArgument(0);
            return candidates.stream().filter(v -> wanted.contains(v.videoId())).toList();
        });
        when(social.engagementForAll(anyCollection())).thenReturn(Map.of());
        when(social.followedAmong(anyString(), anyCollection())).thenReturn(Set.of());
        when(social.viewedAmong(anyString(), anyCollection())).thenAnswer(inv -> viewed);
        when(revocations.activeAmong(eq(RevocationSubject.ACCOUNT), anyCollection())).thenReturn(Set.of());
        when(revocations.activeAmong(eq(RevocationSubject.VIDEO), anyCollection()))
                .thenAnswer(inv -> revokedVideos);

        service = new FeedService(
                eligibility, social, revocations, new FeedScorer(properties), cache, properties, meters);
    }

    @Test
    void laterPagesKeepSlicingTheRankingPageZeroStartedEvenAfterTheShortTtlHasPassed() {
        List<String> original = ids(service.feed(VIEWER, 0));

        // Watching the first 18 videos puts them in the seen tier of any ranking
        // computed from here on; scrolling that far takes longer than cache-ttl.
        viewed.addAll(original.subList(0, 18));
        cache.advance(Duration.ofMinutes(2));

        List<String> second = ids(service.feed(VIEWER, 1));
        List<String> third = ids(service.feed(VIEWER, 2));

        // Without the session ranking, page 1 is original[38..57] and the 18
        // unseen videos at original[20..37] are never shown.
        assertThat(second).containsExactlyElementsOf(freshnessOrder().subList(20, 40));
        assertThat(third).containsExactlyElementsOf(freshnessOrder().subList(40, 60));
        assertThat(original).doesNotContainAnyElementsOf(second);
    }

    @Test
    void openingTheFeedAgainStartsAFreshRankingWithWatchedVideosLast() {
        ids(service.feed(VIEWER, 0));
        List<String> first = freshnessOrder().subList(0, 18);
        viewed.addAll(first);

        List<String> reopened = ids(service.feed(VIEWER, 0));

        assertThat(reopened).containsExactlyElementsOf(freshnessOrder().subList(18, 38));
    }

    @Test
    void aRevokedVideoIsDroppedFromALaterPageOfAnAlreadyCachedRanking() {
        ids(service.feed(VIEWER, 0));
        String revoked = freshnessOrder().get(25);
        revokedVideos.add(revoked);

        List<String> second = ids(service.feed(VIEWER, 1));

        assertThat(second).doesNotContain(revoked).hasSize(19);
    }

    @Test
    void aRevokedVideoOrCreatorIsDroppedFromTheSharedAnonymousCache() {
        // Populate the shared anonymous ranking cache.
        ids(service.feed(null, 0));
        String revokedVideo = freshnessOrder().get(2);
        String suspendedCreator = "creator-" + freshnessOrder().get(5);
        revokedVideos.add(revokedVideo);
        when(revocations.activeAmong(eq(RevocationSubject.ACCOUNT), anyCollection()))
                .thenReturn(Set.of(suspendedCreator));

        List<String> secondGuest = ids(service.feed(null, 0));

        assertThat(secondGuest)
                .doesNotContain(revokedVideo)
                .doesNotContain(freshnessOrder().get(5))
                .hasSize(18);
    }

    @Test
    void aCachedRankingHoldsReferencesOnlyAndPagesCarryTheCurrentMetadata() {
        service.feed(VIEWER, 0);
        assertThat(cache.values.get(VIEWER)).allSatisfy(ref -> assertThat(ref).isInstanceOf(FeedRef.class));

        // A title edited after page 0 shows on the next page; the key held no copy.
        candidates.set(25, new VideoEligibilityView(
                "v25", "creator-v25", "renamed", "d", null, null, null, null, null, false, null, null, true, 0, 0, 0, 0,
                candidates.get(25).updatedAt()));

        assertThat(service.feed(VIEWER, 1).items())
                .filteredOn(i -> i.videoId().equals("v25"))
                .extracting(FeedItemView::title)
                .containsExactly("renamed");
    }

    @Test
    void aVideoThatStoppedBeingEligibleIsDroppedFromALaterPageWithoutShiftingTheOffsets() {
        service.feed(VIEWER, 0);
        VideoEligibilityView v25 = candidates.get(25);
        candidates.set(25, new VideoEligibilityView(
                "v25", v25.creatorId(), "t", "d", null, null, null, null, null, false, null, null, false, 0, 0, 0, 0,
                v25.updatedAt()));

        assertThat(ids(service.feed(VIEWER, 1)))
                .doesNotContain("v25")
                .hasSize(19)
                .contains("v20", "v39");
        assertThat(ids(service.feed(VIEWER, 2))).containsExactlyElementsOf(freshnessOrder().subList(40, 60));
    }

    @Test
    void aSignedOutRankingKeepsTheShortTtl() {
        service.feed(null, 0);
        assertThat(cache.lastTtl).isEqualTo(Duration.ofSeconds(30));

        service.feed(VIEWER, 0);
        assertThat(cache.lastTtl).isEqualTo(Duration.ofMinutes(30));
    }

    /**
     * The Following scope used to filter the newest-N pool, so a followed creator's
     * video older than the N newest from everyone else never appeared.
     */
    @Test
    void followingDrawsCandidatesFromTheFollowedCreatorsNotTheNewestPool() {
        VideoEligibilityView old = video("old-one", Instant.now().minusSeconds(86_400L * 30));
        when(social.followedCreators(VIEWER, properties.getFollowingCreatorLimit()))
                .thenReturn(Set.of(old.creatorId()));
        when(eligibility.findEligibleVideosByCreators(Set.of(old.creatorId()), properties.getCandidatePoolSize()))
                .thenReturn(List.of(old));

        List<String> page = ids(service.feed(VIEWER, 0, FeedService.Scope.FOLLOWING));

        assertThat(page).containsExactly("old-one");
    }

    @Test
    void followingWithNoFollowedCreatorsIsEmptyAndSkipsTheCandidateQuery() {
        when(social.followedCreators(VIEWER, properties.getFollowingCreatorLimit())).thenReturn(Set.of());

        assertThat(service.feed(VIEWER, 0, FeedService.Scope.FOLLOWING).items()).isEmpty();
        org.mockito.Mockito.verify(eligibility, org.mockito.Mockito.never())
                .findEligibleVideosByCreators(anyCollection(), anyInt());
    }

    private List<String> freshnessOrder() {
        List<String> order = new ArrayList<>();
        for (int i = 0; i < VIDEOS; i++) {
            order.add(String.format("v%02d", i));
        }
        return order;
    }

    @Test
    void onlyAComputedRankingIsTimedNotAPageCutFromTheCache() {
        service.feed(VIEWER, 0);
        service.feed(VIEWER, 1);
        service.feed(null, 0);
        service.feed(null, 0);

        assertThat(rankingsTimed("signed_in")).isEqualTo(1);
        assertThat(rankingsTimed("anonymous")).isEqualTo(1);
    }

    /** The sizes around a page boundary, and the whole candidate pool. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 19, 20, 21, 200})
    void hasMoreIsTrueOnEveryPageButTheLastAndAPagePastTheEndIsEmpty(int size) {
        catalogue(size);
        int pages = Math.max(1, (size + 19) / 20);
        List<String> served = new ArrayList<>();

        for (int page = 0; page < pages; page++) {
            FeedService.FeedPage result = service.feed(VIEWER, page);
            served.addAll(ids(result));
            assertThat(result.hasMore()).as("page %d of %d videos", page, size).isEqualTo(page < pages - 1);
        }

        assertThat(served).hasSize(size).doesNotHaveDuplicates();
        FeedService.FeedPage past = service.feed(VIEWER, pages);
        assertThat(past.items()).isEmpty();
        assertThat(past.hasMore()).isFalse();
        // The largest page the controller accepts.
        assertThat(service.feed(VIEWER, 1000).items()).isEmpty();
    }

    @Test
    void servingTheLastPageIsCountedOnceAndAPagePastTheEndIsNot() {
        catalogue(45);

        for (int page = 0; page <= 3; page++) {
            service.feed(VIEWER, page);
        }

        assertThat(exhausted("later")).isEqualTo(1);
        assertThat(meters.find("feed.pages.exhausted").tag("page", "first").counter()).isNull();
        var depth = meters.get("feed.page.depth")
                .tags("scope", "for_you", "viewer", "signed_in")
                .summary();
        assertThat(depth.count()).isEqualTo(4);
        assertThat(depth.totalAmount()).isEqualTo(1 + 2 + 3 + 4);
        assertThat(depth.takeSnapshot().histogramCounts()[0].count()).as("feeds opened").isEqualTo(1);
    }

    @Test
    void aRankingThatFitsOnOnePageIsCountedApartAndAnEmptyOneNotAtAll() {
        catalogue(3);
        service.feed(VIEWER, 0);
        assertThat(exhausted("first")).isEqualTo(1);

        catalogue(0);
        service.feed(VIEWER, 0);
        assertThat(exhausted("first")).isEqualTo(1);
    }

    private double exhausted(String page) {
        return meters.get("feed.pages.exhausted")
                .tags("scope", "for_you", "viewer", "signed_in", "page", page)
                .counter()
                .count();
    }

    private void catalogue(int size) {
        Instant now = Instant.now();
        candidates.clear();
        for (int i = 0; i < size; i++) {
            candidates.add(video(String.format("v%03d", i), now.minusSeconds(60L * i)));
        }
    }

    private long rankingsTimed(String viewer) {
        return meters.get("feed.ranking.build")
                .tags("scope", "for_you", "viewer", viewer)
                .timer()
                .count();
    }

    private static List<String> ids(FeedService.FeedPage page) {
        return page.items().stream().map(FeedItemView::videoId).toList();
    }

    private static VideoEligibilityView video(String id, Instant updatedAt) {
        return new VideoEligibilityView(
                id, "creator-" + id, "t", "d", null, null, null, null, null, false, null, null, true, 0, 0, 0, 0,
                updatedAt);
    }

    /** In-memory stand-in for the Redis cache whose expiry follows a manual clock. */
    private static class ClockedCache extends FeedCacheService {
        private final Map<String, List<FeedRef>> values = new HashMap<>();
        private final Map<String, Duration> expiresAt = new HashMap<>();
        private Duration now = Duration.ZERO;
        Duration lastTtl;

        ClockedCache() {
            // The constructor reads the template off its Redis holder, so the holder cannot be null;
            // this subclass overrides every method that would use the template.
            super(mock(FeedCacheRedis.class), null, new SimpleMeterRegistry());
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        List<FeedRef> getRanking(String viewerId) {
            Duration expiry = expiresAt.get(viewerId);
            return expiry == null || expiry.compareTo(now) <= 0 ? null : values.get(viewerId);
        }

        @Override
        void putRanking(String viewerId, List<FeedRef> ranking, Duration ttl) {
            values.put(viewerId, ranking);
            expiresAt.put(viewerId, now.plus(ttl));
            lastTtl = ttl;
        }
    }
}
