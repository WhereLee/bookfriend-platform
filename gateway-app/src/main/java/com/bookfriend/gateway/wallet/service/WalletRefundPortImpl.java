package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.port.WalletEvidenceQuery;
import com.bookfriend.gateway.port.WalletRefundPort;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link WalletRefundPort}. */
@Service
public class WalletRefundPortImpl implements WalletRefundPort {

    private final WalletMapper walletMapper;
    private final WalletService walletService;

    public WalletRefundPortImpl(WalletMapper walletMapper, WalletService walletService) {
        this.walletMapper = walletMapper;
        this.walletService = walletService;
    }

    @Override
    public WalletEvidenceQuery.WalletSnapshot lockForUpdate(long userId) {
        WalletRow row = walletMapper.selectForUpdate(userId);
        if (row == null) {
            return null;
        }
        return new WalletEvidenceQuery.WalletSnapshot(
                row.getSubBalanceMicros().amount(),
                row.getSubHeldMicros().amount(),
                row.getPackBalanceMicros().amount(),
                row.getPackHeldMicros().amount(),
                row.getUpdatedAt());
    }

    @Override
    public void refundSubscriptionCredit(long userId, long amountMicros, String orderNo, String refundNo) {
        walletService.refundSubscriptionCredit(userId, Micros.of(amountMicros), orderNo, refundNo);
    }

    @Override
    public void refundPackCredit(long userId, long amountMicros, String orderNo, String refundNo) {
        walletService.refundPackCredit(userId, Micros.of(amountMicros), orderNo, refundNo);
    }
}
