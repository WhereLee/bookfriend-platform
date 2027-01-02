package com.bookfriend.gateway.notify.service;

import com.bookfriend.gateway.notify.model.OutboundMessageRow;
import com.bookfriend.gateway.port.OutboundOpsQuery;
import java.util.List;
import org.springframework.stereotype.Service;

/** Notify-owned adapter for {@link OutboundOpsQuery}. */
@Service
public class OutboundOpsQueryImpl implements OutboundOpsQuery {

    private final OutboundMessageService outboundMessageService;

    public OutboundOpsQueryImpl(OutboundMessageService outboundMessageService) {
        this.outboundMessageService = outboundMessageService;
    }

    @Override
    public List<OutboundMessage> recent(Integer limit) {
        return outboundMessageService.recent(limit).stream()
                .map(OutboundOpsQueryImpl::view)
                .toList();
    }

    private static OutboundMessage view(OutboundMessageRow row) {
        return new OutboundMessage(
                row.getId(),
                row.getChannel(),
                row.getRecipient(),
                row.getTemplate(),
                row.getSubject(),
                row.getBody(),
                row.getCreatedAt());
    }
}
