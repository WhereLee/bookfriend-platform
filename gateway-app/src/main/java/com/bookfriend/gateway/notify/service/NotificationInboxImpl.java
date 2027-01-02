package com.bookfriend.gateway.notify.service;

import com.bookfriend.gateway.notify.mapper.NotificationMapper;
import com.bookfriend.gateway.notify.model.NotificationRow;
import com.bookfriend.gateway.port.NotificationInbox;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Notify-owned adapter for {@link NotificationInbox}. */
@Service
public class NotificationInboxImpl implements NotificationInbox {

    private final NotificationMapper notificationMapper;

    public NotificationInboxImpl(NotificationMapper notificationMapper) {
        this.notificationMapper = notificationMapper;
    }

    @Override
    public Page page(long userId, Long beforeId, boolean unreadOnly, int limit) {
        List<NotificationRow> rows = notificationMapper.selectByUser(userId, beforeId, unreadOnly, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<NotificationRow> page = hasMore ? rows.subList(0, limit) : rows;
        List<NotificationItem> items =
                page.stream().map(NotificationInboxImpl::item).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page(items, notificationMapper.countUnread(userId), next);
    }

    @Override
    public boolean markRead(long userId, long notificationId, Instant now) {
        if (notificationMapper.selectOwned(userId, notificationId) == null) {
            return false;
        }
        notificationMapper.markRead(userId, notificationId, now);
        return true;
    }

    @Override
    public int markAllRead(long userId, Instant now) {
        return notificationMapper.markAllRead(userId, now);
    }

    private static NotificationItem item(NotificationRow row) {
        return new NotificationItem(
                row.getId(),
                row.getKind(),
                row.getTitle(),
                row.getBody(),
                row.getReadAt() != null,
                row.getCreatedAt(),
                row.getReadAt());
    }
}
