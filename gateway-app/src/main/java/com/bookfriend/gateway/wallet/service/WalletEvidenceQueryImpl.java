package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.port.WalletEvidenceQuery;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link WalletEvidenceQuery}. */
@Service
public class WalletEvidenceQueryImpl implements WalletEvidenceQuery {

    private final WalletMapper walletMapper;

    public WalletEvidenceQueryImpl(WalletMapper walletMapper) {
        this.walletMapper = walletMapper;
    }

    @Override
    public WalletSnapshot find(long userId) {
        WalletRow row = walletMapper.selectByUserId(userId);
        return row == null ? null : snapshot(row);
    }

    @Override
    public Map<Long, WalletSnapshot> snapshots(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, WalletSnapshot> result = new LinkedHashMap<>();
        for (WalletRow row : walletMapper.selectByUserIds(userIds)) {
            result.put(row.getUserId(), snapshot(row));
        }
        return result;
    }

    private static WalletSnapshot snapshot(WalletRow row) {
        return new WalletSnapshot(
                row.getSubBalanceMicros().amount(),
                row.getSubHeldMicros().amount(),
                row.getPackBalanceMicros().amount(),
                row.getPackHeldMicros().amount(),
                row.getUpdatedAt());
    }
}
