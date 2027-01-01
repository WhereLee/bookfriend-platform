package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.port.WalletEvidenceQuery;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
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
        if (row == null) {
            return null;
        }
        return new WalletSnapshot(
                row.getSubBalanceMicros().amount(),
                row.getSubHeldMicros().amount(),
                row.getPackBalanceMicros().amount(),
                row.getPackHeldMicros().amount());
    }
}
