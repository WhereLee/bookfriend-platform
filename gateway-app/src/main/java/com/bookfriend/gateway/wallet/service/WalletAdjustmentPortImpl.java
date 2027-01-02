package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.WalletAdjustmentPort;
import com.bookfriend.gateway.wallet.model.Bucket;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Wallet-owned adapter for {@link WalletAdjustmentPort}. */
@Service
public class WalletAdjustmentPortImpl implements WalletAdjustmentPort {

    private final WalletService walletService;

    public WalletAdjustmentPortImpl(WalletService walletService) {
        this.walletService = walletService;
    }

    @Override
    public String adjust(long userId, String bucketCode, long deltaMicros, String reason, long operatorUserId) {
        return walletService.adjust(userId, toBucket(bucketCode), deltaMicros, reason, operatorUserId);
    }

    @Override
    public long adjustmentsSince(Instant from) {
        return walletService.adjustmentsSince(from);
    }

    private static Bucket toBucket(String bucketCode) {
        if (BUCKET_SUBSCRIPTION.equals(bucketCode)) {
            return Bucket.SUBSCRIPTION;
        }
        if (BUCKET_PACK.equals(bucketCode)) {
            return Bucket.PACK;
        }
        throw new ApiException(ErrorCode.INVALID_REQUEST, "bucket 仅支持 SUBSCRIPTION 或 PACK");
    }
}
