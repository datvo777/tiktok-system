package com.shortvideo.notification.domain;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shortvideo.account.api.AccountDirectory;
import com.shortvideo.shared.events.EventEnvelope;
import com.shortvideo.shared.events.EventTypes;
import com.shortvideo.shared.inbox.InboxGuard;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SocialNotificationListenerTest {

    private final InboxGuard inbox = mock(InboxGuard.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AccountDirectory accounts = mock(AccountDirectory.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final SocialNotificationListener listener =
            new SocialNotificationListener(inbox, notifications, accounts, mapper);

    private String event(String type, Map<String, Object> payload) throws Exception {
        return mapper.writeValueAsString(new EventEnvelope<>(
                UUID.randomUUID(), type, 1, "SOCIAL", UUID.randomUUID().toString(), 1L, Instant.now(), "p", "m", "c", null, payload));
    }

    /** Like, unlike, like: three events, two of which are "a like"; the creator hears once. */
    @Test
    void aLikeNamesItsLikerAndVideoSoTheSamePersonLikingAgainIsTheSameNotification() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        when(accounts.find(anyString())).thenReturn(Optional.empty());
        Map<String, Object> liked = Map.of("videoId", "v1", "likerId", "l1", "videoOwnerId", "o1");

        listener.onSocialEvent(event(EventTypes.SOCIAL_VIDEO_LIKED, liked));
        listener.onSocialEvent(event(EventTypes.SOCIAL_VIDEO_LIKED, liked));

        verify(notifications, org.mockito.Mockito.times(2))
                .create(eq("o1"), eq("NEW_LIKE"), anyString(), eq("v1"), eq("like:l1:v1"));
    }

    @Test
    void aDifferentLikerOrVideoIsADifferentKey() throws Exception {
        when(inbox.claim(anyString(), any())).thenReturn(true);
        when(accounts.find(anyString())).thenReturn(Optional.empty());

        listener.onSocialEvent(event(
                EventTypes.SOCIAL_VIDEO_LIKED, Map.of("videoId", "v1", "likerId", "l2", "videoOwnerId", "o1")));
        listener.onSocialEvent(event(
                EventTypes.SOCIAL_VIDEO_LIKED, Map.of("videoId", "v2", "likerId", "l1", "videoOwnerId", "o1")));

        verify(notifications).create(eq("o1"), eq("NEW_LIKE"), anyString(), eq("v1"), eq("like:l2:v1"));
        verify(notifications).create(eq("o1"), eq("NEW_LIKE"), anyString(), eq("v2"), eq("like:l1:v2"));
    }
}
