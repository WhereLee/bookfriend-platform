package com.bookfriend.gateway.wallet.mapper;

import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * MyBatis mapper for {@code wallets}. Balances are only mutated through the guarded conditional
 * statements below, always inside {@code WalletService} transactions.
 */
@Mapper
public interface WalletMapper {

    int insert(WalletRow wallet);

    WalletRow selectByUserId(@Param("userId") long userId);

    /** Read-only batch lookup for list views (missing wallets are simply absent from the result). */
    List<WalletRow> selectByUserIds(@Param("userIds") Collection<Long> userIds);

    /** Locks the wallet row for the current transaction (needed to compute the bucket split). */
    WalletRow selectForUpdate(@Param("userId") long userId);

    int holdConditionalUpdate(
            @Param("userId") long userId, @Param("holdMicros") long holdMicros, @Param("now") Instant now);

    int settleConditionalUpdate(
            @Param("userId") long userId,
            @Param("subCost") long subCost,
            @Param("subHold") long subHold,
            @Param("packCost") long packCost,
            @Param("packHold") long packHold,
            @Param("now") Instant now);

    int releaseConditionalUpdate(
            @Param("userId") long userId,
            @Param("subHold") long subHold,
            @Param("packHold") long packHold,
            @Param("now") Instant now);

    int grantConditionalUpdate(
            @Param("userId") long userId,
            @Param("subAmount") long subAmount,
            @Param("packAmount") long packAmount,
            @Param("now") Instant now);

    /** Expires unheld credit from one bucket (period rollover); guarded by balance - held >= amount. */
    /** Refunds unused pack credit: guarded by balance - held >= amount. */
    int refundConditionalUpdate(@Param("userId") long userId, @Param("amount") long amount, @Param("now") Instant now);

    int refundSubscriptionConditionalUpdate(
            @Param("userId") long userId, @Param("amount") long amount, @Param("now") Instant now);

    int expireConditionalUpdate(
            @Param("userId") long userId,
            @Param("bucket") String bucket,
            @Param("amount") long amount,
            @Param("now") Instant now);

    /** Deducts an operator adjustment from one bucket; guarded by available (balance - held) >= amount. */
    int adjustDeductConditionalUpdate(
            @Param("userId") long userId,
            @Param("bucket") String bucket,
            @Param("amount") long amount,
            @Param("now") Instant now);
}
