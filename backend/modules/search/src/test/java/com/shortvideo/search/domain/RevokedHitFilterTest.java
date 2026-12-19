package com.shortvideo.search.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationSubjects;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RevokedHitFilterTest {

    private final DurableRevocationReader reader = mock(DurableRevocationReader.class);
    private final RevokedHitFilter filter = new RevokedHitFilter(reader);

    private static Map<String, Object> hit(String videoId, String creatorId) {
        return Map.of("videoId", videoId, "creatorId", creatorId);
    }

    @Test
    void dropsRevokedVideosAndEverythingByARevokedCreator() {
        when(reader.activeAmong(eq(RevocationSubjects.VIDEO), any())).thenReturn(Set.of("v2"));
        when(reader.activeAmong(eq(RevocationSubjects.ACCOUNT), any())).thenReturn(Set.of("banned"));

        var kept = filter.withoutRevoked(List.of(hit("v1", "ok"), hit("v2", "ok"), hit("v3", "banned")));

        assertThat(kept).containsExactly(hit("v1", "ok"));
    }
}
