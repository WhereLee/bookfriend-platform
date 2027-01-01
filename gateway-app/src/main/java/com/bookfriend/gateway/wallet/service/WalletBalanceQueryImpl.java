package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.port.WalletBalanceQuery;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link WalletBalanceQuery}. */
@Service
public class WalletBalanceQueryImpl implements WalletBalanceQuery {

    private final WalletMapper walletMapper;

    public WalletBalanceQueryImpl(WalletMapper walletMapper) {
        this.walletMapper = walletMapper;
    }

    @Override
    public Long availableMicros(long userId) {
        WalletRow wallet = walletMapper.selectByUserId(userId);
        if (wallet == null) {
            return null;
        }
        return wallet.getSubBalanceMicros().amount()
                - wallet.getSubHeldMicros().amount()
                + wallet.getPackBalanceMicros().amount()
                - wallet.getPackHeldMicros().amount();
    }
}
