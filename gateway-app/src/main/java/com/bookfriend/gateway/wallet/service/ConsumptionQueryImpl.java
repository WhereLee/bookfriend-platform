package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.port.ConsumptionQuery;
import com.bookfriend.gateway.wallet.mapper.LedgerMapper;
import com.bookfriend.gateway.wallet.model.Bucket;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link ConsumptionQuery}: reads the append-only ledger. */
@Service
public class ConsumptionQueryImpl implements ConsumptionQuery {

    private final LedgerMapper ledgerMapper;

    public ConsumptionQueryImpl(LedgerMapper ledgerMapper) {
        this.ledgerMapper = ledgerMapper;
    }

    @Override
    public long subscriptionConsumption(long userId, Instant from, Instant to) {
        return ledgerMapper.sumConsumption(userId, Bucket.SUBSCRIPTION.accountType(), from, to);
    }

    @Override
    public long platformConsumption(Instant from, Instant to) {
        return ledgerMapper.sumPlatformConsumption(from, to);
    }
}
