package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.port.WalletProvisioner;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link WalletProvisioner}: opens an empty two-bucket wallet idempotently. */
@Service
public class WalletProvisionerImpl implements WalletProvisioner {

    private final WalletMapper walletMapper;
    private final Clock clock;

    public WalletProvisionerImpl(WalletMapper walletMapper, Clock clock) {
        this.walletMapper = walletMapper;
        this.clock = clock;
    }

    @Override
    public void openWallet(long userId) {
        if (walletMapper.selectByUserId(userId) != null) {
            return;
        }
        Instant now = clock.instant();
        WalletRow wallet = new WalletRow();
        wallet.setUserId(userId);
        wallet.setSubBalanceMicros(Micros.ZERO);
        wallet.setSubHeldMicros(Micros.ZERO);
        wallet.setPackBalanceMicros(Micros.ZERO);
        wallet.setPackHeldMicros(Micros.ZERO);
        wallet.setVersion(0);
        wallet.setUpdatedAt(now);
        try {
            walletMapper.insert(wallet);
        } catch (DuplicateKeyException ignored) {
            // concurrent registration already created the wallet row; opening is idempotent
        }
    }
}
