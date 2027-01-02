package com.bookfriend.gateway.wallet.mapper;

import com.bookfriend.gateway.wallet.model.LedgerEntryRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * Append-only ledger mapper. Intentionally exposes no update/delete methods (enforced by ArchUnit);
 * {@code ledger_entries} rows are immutable.
 */
@Mapper
public interface LedgerMapper {

    int ensureAccount(
            @Param("accountType") String accountType,
            @Param("userId") Long userId,
            @Param("userKey") long userKey,
            @Param("now") Instant now);

    Long selectAccountId(@Param("accountType") String accountType, @Param("userKey") long userKey);

    int batchInsert(@Param("entries") List<LedgerEntryRow> entries);

    List<LedgerEntryRow> selectByGroup(@Param("entryGroup") String entryGroup);

    long sumByAccountId(@Param("accountId") long accountId);

    long countUserEntries(@Param("userId") long userId);

    /** Absolute adjustment volume booked since {@code from} (sum of positive ADJUST entries). */
    long sumAdjustmentsSince(@Param("from") Instant from);

    long sumConsumption(
            @Param("userId") long userId,
            @Param("accountType") String accountType,
            @Param("from") Instant from,
            @Param("to") Instant to);

    /** Ops overview: platform consumption booked on SYS_CONSUMPTION entries in {@code [from, to)}. */
    long sumPlatformConsumption(@Param("from") Instant from, @Param("to") Instant to);

    java.util.List<com.bookfriend.gateway.wallet.model.LedgerEntryViewRow> selectByUser(
            @Param("userId") long userId, @Param("beforeId") Long beforeId, @Param("limit") int limit);
}
