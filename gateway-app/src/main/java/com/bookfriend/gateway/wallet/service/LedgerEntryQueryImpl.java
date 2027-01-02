package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.port.LedgerEntryQuery;
import com.bookfriend.gateway.wallet.mapper.LedgerMapper;
import com.bookfriend.gateway.wallet.model.LedgerEntryViewRow;
import java.util.List;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link LedgerEntryQuery}: reads the append-only ledger views. */
@Service
public class LedgerEntryQueryImpl implements LedgerEntryQuery {

    private final LedgerMapper ledgerMapper;

    public LedgerEntryQueryImpl(LedgerMapper ledgerMapper) {
        this.ledgerMapper = ledgerMapper;
    }

    @Override
    public Page pageForUser(long userId, Long beforeId, int limit) {
        List<LedgerEntryViewRow> rows = ledgerMapper.selectByUser(userId, beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<LedgerEntryViewRow> page = hasMore ? rows.subList(0, limit) : rows;
        List<Entry> items = page.stream().map(LedgerEntryQueryImpl::entry).toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page(items, next);
    }

    @Override
    public List<Entry> recentForUser(long userId, int limit) {
        return ledgerMapper.selectByUser(userId, null, limit).stream()
                .map(LedgerEntryQueryImpl::entry)
                .toList();
    }

    private static Entry entry(LedgerEntryViewRow row) {
        return new Entry(
                row.getId(),
                row.getEntryGroup(),
                row.getAccountType(),
                row.getEntryType(),
                row.getAmountMicros(),
                row.getRequestId(),
                row.getRefundNo(),
                row.getNote(),
                row.getCreatedAt());
    }
}
