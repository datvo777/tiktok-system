package com.shortvideo.search.domain;

import com.shortvideo.shared.revocation.DurableRevocationReader;
import com.shortvideo.shared.revocation.RevocationSubjects;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Drops hits whose video or creator has an active revocation. The index follows publication events
 * only, and suspending a creator emits none, so without this their videos stay listed. Read at
 * query time, as the feed does: a reinstated creator reappears with nothing to rebuild.
 */
@Component
public class RevokedHitFilter {

    private final DurableRevocationReader revocationReader;

    public RevokedHitFilter(DurableRevocationReader revocationReader) {
        this.revocationReader = revocationReader;
    }

    public boolean isCreatorRevoked(String creatorId) {
        return revocationReader.isActive(RevocationSubjects.ACCOUNT, creatorId);
    }

    public List<Map<String, Object>> withoutRevoked(List<Map<String, Object>> hits) {
        if (hits.isEmpty()) {
            return hits;
        }
        Set<String> videos = revocationReader.activeAmong(RevocationSubjects.VIDEO, values(hits, "videoId"));
        Set<String> creators = revocationReader.activeAmong(RevocationSubjects.ACCOUNT, values(hits, "creatorId"));
        return hits.stream()
                .filter(hit -> !videos.contains((String) hit.get("videoId"))
                        && !creators.contains((String) hit.get("creatorId")))
                .toList();
    }

    private static Set<String> values(List<Map<String, Object>> hits, String field) {
        return hits.stream().map(hit -> (String) hit.get(field)).collect(Collectors.toSet());
    }
}
