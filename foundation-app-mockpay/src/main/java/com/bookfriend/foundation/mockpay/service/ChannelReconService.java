package com.bookfriend.foundation.mockpay.service;

import com.bookfriend.foundation.mockpay.domain.ReconCallbackItem;
import com.bookfriend.foundation.mockpay.domain.ReconPage;
import com.bookfriend.foundation.mockpay.domain.ReconPaymentItem;
import com.bookfriend.foundation.mockpay.domain.ReconRefundItem;
import com.bookfriend.foundation.mockpay.persistence.CallbackDeliveryMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelPaymentMapper;
import com.bookfriend.foundation.mockpay.persistence.ChannelRefundMapper;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import com.bookfriend.foundation.mockpay.web.ChannelApiException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.ToLongFunction;
import org.springframework.stereotype.Service;

@Service
public class ChannelReconService {

    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 200;

    private final ChannelPaymentMapper payments;
    private final ChannelRefundMapper refunds;
    private final CallbackDeliveryMapper callbacks;

    public ChannelReconService(ChannelPaymentMapper payments, ChannelRefundMapper refunds,
                               CallbackDeliveryMapper callbacks) {
        this.payments = payments;
        this.refunds = refunds;
        this.callbacks = callbacks;
    }

    public ReconPage<ReconPaymentItem> reconPayments(long updatedAfterMillis, long afterId,
                                                     int limit) {
        PageQuery query = normalize(updatedAfterMillis, afterId, limit);
        List<ReconPaymentItem> rows = payments.reconPayments(query.from(), query.afterId(),
                query.limit() + 1);
        return page(rows, query.limit(), ReconPaymentItem::id);
    }

    public ReconPage<ReconRefundItem> reconRefunds(long updatedAfterMillis, long afterId,
                                                   int limit) {
        PageQuery query = normalize(updatedAfterMillis, afterId, limit);
        List<ReconRefundItem> rows = refunds.reconRefunds(query.from(), query.afterId(),
                query.limit() + 1);
        return page(rows, query.limit(), ReconRefundItem::id);
    }

    public ReconPage<ReconCallbackItem> reconCallbacks(long updatedAfterMillis, long afterId,
                                                       int limit) {
        PageQuery query = normalize(updatedAfterMillis, afterId, limit);
        List<ReconCallbackItem> rows = callbacks.reconCallbacks(query.from(), query.afterId(),
                query.limit() + 1);
        return page(rows, query.limit(), ReconCallbackItem::id);
    }

    static PageQuery normalize(long updatedAfterMillis, long afterId, int limit) {
        if (updatedAfterMillis < 0) {
            throw ChannelApiException.badRequest("updatedAfterMillis 不能小于 0");
        }
        if (afterId < 0) {
            throw ChannelApiException.badRequest("afterId 不能小于 0");
        }
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        LocalDateTime from = updatedAfterMillis == 0
                ? null : ChannelTime.fromEpochMillis(updatedAfterMillis);
        return new PageQuery(from, afterId, size);
    }

    private static <T> ReconPage<T> page(List<T> rows, int limit, ToLongFunction<T> idExtractor) {
        List<T> safeRows = rows == null ? List.of() : rows;
        boolean hasMore = safeRows.size() > limit;
        List<T> items = hasMore ? List.copyOf(safeRows.subList(0, limit)) : List.copyOf(safeRows);
        Long nextAfterId = hasMore && !items.isEmpty()
                ? idExtractor.applyAsLong(items.get(items.size() - 1)) : null;
        return new ReconPage<>(items, nextAfterId);
    }

    record PageQuery(LocalDateTime from, long afterId, int limit) {
    }
}
