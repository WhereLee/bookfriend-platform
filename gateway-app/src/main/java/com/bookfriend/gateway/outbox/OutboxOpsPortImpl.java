package com.bookfriend.gateway.outbox;

import com.bookfriend.gateway.outbox.mapper.OutboxEventMapper;
import com.bookfriend.gateway.outbox.model.OutboxEventRow;
import com.bookfriend.gateway.port.OutboxOpsPort;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Service;

/** Outbox-owned adapter for {@link OutboxOpsPort} (PAY-NEW-3). */
@Service
public class OutboxOpsPortImpl implements OutboxOpsPort {

    private final OutboxEventMapper outboxEventMapper;
    private final Clock clock;

    public OutboxOpsPortImpl(OutboxEventMapper outboxEventMapper, Clock clock) {
        this.outboxEventMapper = outboxEventMapper;
        this.clock = clock;
    }

    @Override
    public Page list(String status, Long beforeId, Integer limit) {
        int size = limit == null ? 50 : limit;
        List<OutboxEventRow> rows = outboxEventMapper.listByStatus(status, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<OutboxEventRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page(page.stream().map(OutboxOpsPortImpl::view).toList(), next);
    }

    @Override
    public boolean replay(long id) {
        return outboxEventMapper.resetToPending(id, clock.instant()) == 1;
    }

    @Override
    public long countByStatus(String status) {
        return outboxEventMapper.countByStatus(status);
    }

    private static OutboxEventView view(OutboxEventRow row) {
        return new OutboxEventView(
                row.getId(),
                row.getEventType(),
                row.getAggregateType(),
                row.getAggregateId(),
                row.getStatus(),
                row.getAttempts(),
                row.getLastError(),
                row.getNextAttemptAt(),
                row.getCreatedAt(),
                row.getPublishedAt());
    }
}
