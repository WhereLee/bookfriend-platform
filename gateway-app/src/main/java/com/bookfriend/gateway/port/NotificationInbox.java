package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/** Reader notification inbox: page with unread count plus mark-read (notify implements). */
public interface NotificationInbox {

    /** Keyset page (id descending) of the reader's notifications with the current unread count. */
    Page page(long userId, Long beforeId, boolean unreadOnly, int limit);

    /** Marks one owned notification read; returns {@code false} when it does not belong to the user. */
    boolean markRead(long userId, long notificationId, Instant now);

    int markAllRead(long userId, Instant now);

    record NotificationItem(
            long id, String kind, String title, String body, boolean read, Instant createdAt, Instant readAt) {}

    record Page(List<NotificationItem> items, int unreadCount, Long nextBeforeId) {}
}
