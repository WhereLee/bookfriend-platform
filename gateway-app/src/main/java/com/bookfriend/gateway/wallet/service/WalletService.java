package com.bookfriend.gateway.wallet.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.wallet.aop.WalletMutation;
import com.bookfriend.gateway.wallet.mapper.HoldMapper;
import com.bookfriend.gateway.wallet.mapper.LedgerMapper;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.model.HoldOutcome;
import com.bookfriend.gateway.wallet.model.HoldRow;
import com.bookfriend.gateway.wallet.model.LedgerEntryRow;
import com.bookfriend.gateway.wallet.model.SettlementResult;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sole writer of wallet balances and the double-entry ledger.
 *
 * <p>All mutations require an active transaction, use guarded conditional UPDATEs and verify their
 * affected row counts; any mismatch is a {@link SettleInvariantViolationException} rather than a
 * silent fallback. Balances always equal the sum of their ledger account entries.
 */
@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);
    private static final String SYS_GRANT = "SYS_GRANT";
    private static final String SYS_CONSUMPTION = "SYS_CONSUMPTION";
    private static final String SYS_EXPIRE = "SYS_EXPIRE";
    private static final String SYS_ADJUSTMENT = "SYS_ADJUSTMENT";
    private static final String SYS_REFUND = "SYS_REFUND";
    private static final String ENTRY_TYPE_CONSUMPTION = "CONSUMPTION";
    private static final String ENTRY_TYPE_ADJUST = "ADJUST";
    private static final int NOTE_MAX = 255;
    private static final String HOLD_HELD = "HELD";
    private static final String HOLD_SETTLED = "SETTLED";
    private static final String HOLD_RELEASED = "RELEASED";
    private static final String HOLD_EXPIRED = "EXPIRED";

    private final WalletMapper walletMapper;
    private final HoldMapper holdMapper;
    private final LedgerMapper ledgerMapper;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public WalletService(
            WalletMapper walletMapper,
            HoldMapper holdMapper,
            LedgerMapper ledgerMapper,
            GatewayMetrics metrics,
            Clock clock) {
        this.walletMapper = walletMapper;
        this.holdMapper = holdMapper;
        this.ledgerMapper = ledgerMapper;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Freezes {@code holdMicros} from the subscription bucket first, then the pack bucket. */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public HoldOutcome hold(long userId, String requestId, Micros holdMicros, Instant expiresAt) {
        requireActiveTransaction();
        long started = System.nanoTime();
        Instant now = clock.instant();
        WalletRow wallet = walletMapper.selectForUpdate(userId);
        if (wallet == null) {
            throw new IllegalStateException("wallet missing for user " + userId);
        }
        long subAvailable = wallet.getSubBalanceMicros().amount()
                - wallet.getSubHeldMicros().amount();
        long packAvailable = wallet.getPackBalanceMicros().amount()
                - wallet.getPackHeldMicros().amount();
        long amount = holdMicros.amount();
        if (subAvailable + packAvailable < amount) {
            metrics.walletHold("insufficient", System.nanoTime() - started);
            log.warn(
                    "wallet hold rejected: insufficient available balance",
                    StructuredArguments.kv("event", "wallet_hold_rejected"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("requestId", requestId),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("holdMicros", amount),
                    StructuredArguments.kv("availableMicros", subAvailable + packAvailable));
            throw new ApiException(ErrorCode.INSUFFICIENT_BALANCE);
        }
        long subHold = Math.min(amount, subAvailable);
        long packHold = amount - subHold;
        if (amount > 0) {
            int updated = walletMapper.holdConditionalUpdate(userId, amount, now);
            if (updated != 1) {
                throw new SettleInvariantViolationException(
                        requestId, userId, "hold conditional update affected " + updated);
            }
        }
        HoldRow hold = new HoldRow();
        hold.setRequestId(requestId);
        hold.setUserId(userId);
        hold.setSubHoldMicros(Micros.of(subHold));
        hold.setPackHoldMicros(Micros.of(packHold));
        hold.setStatus(HOLD_HELD);
        hold.setExpiresAt(expiresAt);
        hold.setCreatedAt(now);
        holdMapper.insert(hold);
        metrics.walletHold("ok", System.nanoTime() - started);
        log.info(
                "wallet hold created",
                StructuredArguments.kv("event", "wallet_hold_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("holdMicros", amount),
                StructuredArguments.kv("subHoldMicros", subHold),
                StructuredArguments.kv("packHoldMicros", packHold));
        return new HoldOutcome(Micros.of(subHold), Micros.of(packHold));
    }

    /** Charges {@code cost} from a held amount, releases the unused remainder and writes the ledger. */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public SettlementResult settle(long userId, String requestId, Micros cost) {
        requireActiveTransaction();
        long started = System.nanoTime();
        Instant now = clock.instant();
        // MONEY-9: uniform lock order across hold()/settle()/release()/expiry: wallet row first,
        // then the hold row, so concurrent settlement and sweeping cannot deadlock.
        walletMapper.selectForUpdate(userId);
        HoldRow hold = holdMapper.selectByRequestId(requestId);
        if (hold == null) {
            throw new SettleInvariantViolationException(requestId, userId, "hold row missing");
        }
        int marked = holdMapper.markSettled(requestId, now);
        if (marked == 0) {
            HoldRow current = holdMapper.selectByRequestId(requestId);
            metrics.walletSettle("already_closed", System.nanoTime() - started);
            return new SettlementResult(
                    SettlementResult.OUTCOME_ALREADY_CLOSED, current == null ? "MISSING" : current.getStatus());
        }
        if (hold.getUserId() != userId) {
            throw new SettleInvariantViolationException(requestId, userId, "hold belongs to another user");
        }
        long subHold = hold.getSubHoldMicros().amount();
        long packHold = hold.getPackHoldMicros().amount();
        long held = subHold + packHold;
        long costAmount = cost.amount();
        long subCost;
        long packCost;
        if (costAmount <= held) {
            subCost = Math.min(costAmount, subHold);
            packCost = costAmount - subCost;
        } else {
            // Real cost exceeded the frozen estimate: never write the whole request off. Release
            // the hold and charge the excess from the remaining available balance (subscription
            // bucket first); only what is actually collected is written to the ledger.
            WalletRow wallet = walletMapper.selectForUpdate(userId);
            if (wallet == null) {
                throw new SettleInvariantViolationException(requestId, userId, "wallet missing");
            }
            // Capacity for the excess = balance minus this hold (also charged) minus every other hold.
            long subAvailable = wallet.getSubBalanceMicros().amount()
                    - subHold
                    - Math.max(0L, wallet.getSubHeldMicros().amount() - subHold);
            long packAvailable = wallet.getPackBalanceMicros().amount()
                    - packHold
                    - Math.max(0L, wallet.getPackHeldMicros().amount() - packHold);
            long extra = costAmount - held;
            long subExtra = Math.max(0L, Math.min(extra, subAvailable));
            long packExtra = Math.max(0L, Math.min(extra - subExtra, packAvailable));
            subCost = subHold + subExtra;
            packCost = packHold + packExtra;
            long shortfall = costAmount - (subCost + packCost);
            if (shortfall > 0) {
                log.warn(
                        "settle shortfall: real cost exceeds hold and available balance",
                        StructuredArguments.kv("event", "wallet_settle_shortfall"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("requestId", requestId),
                        StructuredArguments.kv("userId", userId),
                        StructuredArguments.kv("costMicros", costAmount),
                        StructuredArguments.kv("chargedMicros", subCost + packCost),
                        StructuredArguments.kv("shortfallMicros", shortfall));
            }
        }
        int updated = walletMapper.settleConditionalUpdate(userId, subCost, subHold, packCost, packHold, now);
        if (updated != 1) {
            throw new SettleInvariantViolationException(
                    requestId, userId, "settle conditional update affected " + updated);
        }
        if (costAmount > 0) {
            writeConsumption(userId, requestId, subCost, packCost, now);
        }
        metrics.walletSettle("settled", System.nanoTime() - started);
        log.info(
                "wallet settled",
                StructuredArguments.kv("event", "wallet_settled"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("costMicros", costAmount),
                StructuredArguments.kv("releasedMicros", Math.max(0L, held - Math.min(held, costAmount))),
                StructuredArguments.kv("settleStatus", HOLD_SETTLED));
        return new SettlementResult(SettlementResult.OUTCOME_SETTLED, HOLD_SETTLED);
    }

    /** Releases a hold without charging; returns {@code false} when it was already closed. */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public boolean release(long userId, String requestId) {
        requireActiveTransaction();
        Instant now = clock.instant();
        walletMapper.selectForUpdate(userId);
        HoldRow hold = holdMapper.selectByRequestId(requestId);
        if (hold == null) {
            return false;
        }
        // MONEY-11: never release another user's hold (checked before any state change).
        if (hold.getUserId() != userId) {
            throw new SettleInvariantViolationException(requestId, userId, "hold belongs to another user");
        }
        int marked = holdMapper.markReleased(requestId, now);
        if (marked == 0) {
            return false;
        }
        releaseWalletHold(userId, requestId, hold, now);
        log.info(
                "wallet hold released",
                StructuredArguments.kv("event", "wallet_released"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("requestId", requestId),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv(
                        "releasedMicros",
                        hold.getSubHoldMicros().amount()
                                + hold.getPackHoldMicros().amount()),
                StructuredArguments.kv("settleStatus", HOLD_RELEASED));
        return true;
    }

    /**
     * MONEY-4: extends the expiry of a still-held request while a long stream keeps producing
     * output, so the sweeper never reclaims a hold mid-stream. Only moves {@code expires_at}
     * forward and only for the owning user's {@code HELD} row; a closed/missing hold is a no-op.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean renewHold(long userId, String requestId, Instant expiresAt) {
        requireActiveTransaction();
        return holdMapper.extendExpiry(requestId, userId, expiresAt) == 1;
    }

    /**
     * Claims overdue holds (SKIP LOCKED) and releases them inside the caller's transaction.
     * Callers are responsible for updating related request rows in the same transaction.
     */
    @Transactional(rollbackFor = Exception.class)
    public List<ExpiredHold> expireOverdueHolds(int batchSize) {
        requireActiveTransaction();
        Instant now = clock.instant();
        List<HoldRow> overdue = holdMapper.selectExpiredForUpdate(now, batchSize);
        List<ExpiredHold> expired = new ArrayList<>();
        for (HoldRow hold : overdue) {
            walletMapper.selectForUpdate(hold.getUserId());
            int marked = holdMapper.markExpired(hold.getRequestId(), now);
            if (marked == 0) {
                continue;
            }
            releaseWalletHold(hold.getUserId(), hold.getRequestId(), hold, now);
            long releasedMicros =
                    hold.getSubHoldMicros().amount() + hold.getPackHoldMicros().amount();
            expired.add(new ExpiredHold(hold.getRequestId(), hold.getUserId(), releasedMicros));
        }
        return expired;
    }

    /** OPS-5: absolute adjustment volume booked in the wallet ledger since {@code from}. */
    public long adjustmentsSince(Instant from) {
        return ledgerMapper.sumAdjustmentsSince(from);
    }

    /** Overdue-hold candidates for the sweeper (read-only; each hold is claimed separately). */
    public List<String> expiredHoldRequestIds(Instant now, int batchSize) {
        return holdMapper.selectExpiredRequestIds(now, batchSize);
    }

    /**
     * MONEY-NEW-2: expires one overdue hold inside the caller's transaction so a single failing
     * hold cannot roll back (and starve) the rest of the sweep batch.
     */
    @Transactional(rollbackFor = Exception.class)
    public ExpiredHold expireSingle(String requestId) {
        requireActiveTransaction();
        Instant now = clock.instant();
        HoldRow hold = holdMapper.selectByRequestId(requestId);
        if (hold == null || !"HELD".equals(hold.getStatus())) {
            return null;
        }
        walletMapper.selectForUpdate(hold.getUserId());
        if (holdMapper.markExpired(requestId, now) == 0) {
            return null;
        }
        releaseWalletHold(hold.getUserId(), requestId, hold, now);
        long releasedMicros =
                hold.getSubHoldMicros().amount() + hold.getPackHoldMicros().amount();
        return new ExpiredHold(requestId, hold.getUserId(), releasedMicros);
    }

    /**
     * Refunds unused pack-bucket credits for a paid order: {@code USER_PACK -A / SYS_REFUND +A} and
     * reduces the pack balance by exactly A; guarded by {@code pack_balance - pack_held >= A}.
     */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public void refundPackCredit(long userId, Micros amount, String orderNo, String refundNo) {
        requireActiveTransaction();
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("refund amount must be positive");
        }
        Instant now = clock.instant();
        long value = amount.amount();
        WalletRow wallet = walletMapper.selectForUpdate(userId);
        if (wallet == null) {
            throw new SettleInvariantViolationException(refundNo, userId, "wallet missing for user " + userId);
        }
        long available = wallet.getPackBalanceMicros().amount()
                - wallet.getPackHeldMicros().amount();
        if (available < value) {
            throw new SettleInvariantViolationException(
                    refundNo, userId, "pack bucket available " + available + " < refund " + value);
        }
        int updated = walletMapper.refundConditionalUpdate(userId, value, now);
        if (updated != 1) {
            throw new SettleInvariantViolationException(
                    refundNo, userId, "refund conditional update affected " + updated);
        }
        String group = Tokens.randomHex(16);
        long userAccountId = ensureAccount(Bucket.PACK.accountType(), userId, now);
        long sysAccountId = ensureAccount(SYS_REFUND, null, now);
        LedgerEntryRow userEntry = entry(group, userAccountId, -value, "REFUND", null, "pack refund " + orderNo, now);
        userEntry.setRefundNo(refundNo);
        LedgerEntryRow sysEntry = entry(group, sysAccountId, value, "REFUND", null, "pack refund " + orderNo, now);
        sysEntry.setRefundNo(refundNo);
        List<LedgerEntryRow> entries = List.of(userEntry, sysEntry);
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(refundNo, userId, "ledger batch insert row count mismatch");
        }
        log.info(
                "pack credit refunded",
                StructuredArguments.kv("event", "credit_refunded"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("amountMicros", value),
                StructuredArguments.kv("orderNo", orderNo),
                StructuredArguments.kv("refundNo", refundNo));
    }

    /**
     * Refunds unused subscription-bucket credits for a paid plan order:
     * {@code USER_SUBSCRIPTION -A / SYS_REFUND +A}, guarded by {@code sub_balance - sub_held >= A}.
     */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public void refundSubscriptionCredit(long userId, Micros amount, String orderNo, String refundNo) {
        requireActiveTransaction();
        if (amount == null || !amount.isPositive()) {
            throw new IllegalArgumentException("refund amount must be positive");
        }
        Instant now = clock.instant();
        long value = amount.amount();
        WalletRow wallet = walletMapper.selectForUpdate(userId);
        if (wallet == null) {
            throw new SettleInvariantViolationException(refundNo, userId, "wallet missing for user " + userId);
        }
        long available = wallet.getSubBalanceMicros().amount()
                - wallet.getSubHeldMicros().amount();
        if (available < value) {
            throw new SettleInvariantViolationException(
                    refundNo, userId, "subscription bucket available " + available + " < refund " + value);
        }
        int updated = walletMapper.refundSubscriptionConditionalUpdate(userId, value, now);
        if (updated != 1) {
            throw new SettleInvariantViolationException(
                    refundNo, userId, "subscription refund conditional update affected " + updated);
        }
        String group = Tokens.randomHex(16);
        long userAccountId = ensureAccount(Bucket.SUBSCRIPTION.accountType(), userId, now);
        long sysAccountId = ensureAccount(SYS_REFUND, null, now);
        LedgerEntryRow userEntry =
                entry(group, userAccountId, -value, "REFUND", null, "subscription refund " + orderNo, now);
        userEntry.setRefundNo(refundNo);
        LedgerEntryRow sysEntry =
                entry(group, sysAccountId, value, "REFUND", null, "subscription refund " + orderNo, now);
        sysEntry.setRefundNo(refundNo);
        List<LedgerEntryRow> entries = List.of(userEntry, sysEntry);
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(refundNo, userId, "ledger batch insert row count mismatch");
        }
        log.info(
                "subscription credit refunded",
                StructuredArguments.kv("event", "subscription_credit_refunded"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("amountMicros", value),
                StructuredArguments.kv("orderNo", orderNo),
                StructuredArguments.kv("refundNo", refundNo));
    }

    /**
     * Operator manual adjustment (positive credits, negative debits) on one bucket. Debits are
     * guarded by available ({@code balance - held}) so frozen funds can never be adjusted away.
     * Writes the balanced {@code USER_* +/-A / SYS_ADJUSTMENT -/+A} pair and returns the entry
     * group id; the caller owns reason/limit validation and mandatory audit.
     */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public String adjust(long userId, Bucket bucket, long deltaMicros, String reason, long operatorUserId) {
        requireActiveTransaction();
        if (deltaMicros == 0L) {
            throw new IllegalArgumentException("adjustment amount must be non-zero");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("adjustment reason is required");
        }
        if (bucket == null) {
            throw new IllegalArgumentException("adjustment bucket is required");
        }
        Instant now = clock.instant();
        long value = deltaMicros;
        long subAmount = 0L;
        long packAmount = 0L;
        if (value > 0) {
            if (bucket == Bucket.SUBSCRIPTION) {
                subAmount = value;
            } else {
                packAmount = value;
            }
            int updated = walletMapper.grantConditionalUpdate(userId, subAmount, packAmount, now);
            if (updated != 1) {
                throw new SettleInvariantViolationException(
                        "adjust:" + userId, userId, "adjust credit update affected " + updated);
            }
        } else {
            int updated = walletMapper.adjustDeductConditionalUpdate(userId, bucket.name(), -value, now);
            if (updated != 1) {
                throw new ApiException(ErrorCode.ADJUSTMENT_EXCEEDS_AVAILABLE);
            }
        }
        String group = Tokens.randomHex(16);
        long userAccountId = ensureAccount(bucket.accountType(), userId, now);
        long sysAccountId = ensureAccount(SYS_ADJUSTMENT, null, now);
        String note = truncate("ops adjust operator=" + operatorUserId + "; reason=" + reason.trim(), NOTE_MAX);
        List<LedgerEntryRow> entries = List.of(
                entry(group, userAccountId, value, ENTRY_TYPE_ADJUST, null, note, now),
                entry(group, sysAccountId, -value, ENTRY_TYPE_ADJUST, null, note, now));
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(
                    "adjust:" + userId, userId, "ledger batch insert row count mismatch");
        }
        log.info(
                "wallet adjusted",
                StructuredArguments.kv("event", "wallet_adjusted"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("bucket", bucket.name()),
                StructuredArguments.kv("amountMicros", value),
                StructuredArguments.kv("operatorUserId", operatorUserId),
                StructuredArguments.kv("entryGroup", group));
        return group;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** True when any bucket of the wallet currently has frozen funds. */
    public boolean hasActiveHold(long userId) {
        WalletRow wallet = walletMapper.selectByUserId(userId);
        if (wallet == null) {
            return false;
        }
        return wallet.getSubHeldMicros().isPositive()
                || wallet.getPackHeldMicros().isPositive();
    }

    /**
     * Expires the unheld remainder of one bucket (subscription period rollover): writes
     * {@code USER_* -R / SYS_EXPIRE +R} and reduces the bucket balance by exactly R.
     */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public Micros expireBucketRemainder(long userId, Bucket bucket) {
        requireActiveTransaction();
        Instant now = clock.instant();
        WalletRow wallet = walletMapper.selectForUpdate(userId);
        if (wallet == null) {
            throw new IllegalStateException("wallet missing for user " + userId);
        }
        long balance = bucket == Bucket.SUBSCRIPTION
                ? wallet.getSubBalanceMicros().amount()
                : wallet.getPackBalanceMicros().amount();
        long held = bucket == Bucket.SUBSCRIPTION
                ? wallet.getSubHeldMicros().amount()
                : wallet.getPackHeldMicros().amount();
        long remainder = balance - held;
        if (remainder <= 0) {
            return Micros.ZERO;
        }
        int updated = walletMapper.expireConditionalUpdate(userId, bucket.name(), remainder, now);
        if (updated != 1) {
            throw new SettleInvariantViolationException(
                    "expire:" + userId, userId, "expire conditional update affected " + updated);
        }
        String group = Tokens.randomHex(16);
        long userAccountId = ensureAccount(bucket.accountType(), userId, now);
        long sysAccountId = ensureAccount(SYS_EXPIRE, null, now);
        List<LedgerEntryRow> entries = List.of(
                entry(group, userAccountId, -remainder, "EXPIRE", null, "period expiry", now),
                entry(group, sysAccountId, remainder, "EXPIRE", null, "period expiry", now));
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(
                    "expire:" + userId, userId, "ledger batch insert row count mismatch");
        }
        log.info(
                "credits expired",
                StructuredArguments.kv("event", "credits_expired"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("bucket", bucket.name()),
                StructuredArguments.kv("amountMicros", remainder));
        return Micros.of(remainder);
    }

    /** Credits a bucket and records the balanced grant pair ({@code USER_*} +A / {@code SYS_GRANT} -A). */
    @Transactional(rollbackFor = Exception.class)
    @WalletMutation
    public void applyGrant(long userId, Bucket bucket, Micros amount, String entryType, String note) {
        requireActiveTransaction();
        if (amount == null || amount.isZero()) {
            throw new IllegalArgumentException("grant amount must be positive");
        }
        Instant now = clock.instant();
        long subAmount = bucket == Bucket.SUBSCRIPTION ? amount.amount() : 0L;
        long packAmount = bucket == Bucket.PACK ? amount.amount() : 0L;
        int updated = walletMapper.grantConditionalUpdate(userId, subAmount, packAmount, now);
        if (updated != 1) {
            throw new IllegalStateException("wallet missing for user " + userId);
        }
        String group = Tokens.randomHex(16);
        long userAccountId = ensureAccount(bucket.accountType(), userId, now);
        long sysAccountId = ensureAccount(SYS_GRANT, null, now);
        List<LedgerEntryRow> entries = List.of(
                entry(group, userAccountId, amount.amount(), entryType, null, note, now),
                entry(group, sysAccountId, -amount.amount(), entryType, null, note, now));
        // MONEY-10: like every other ledger write, a short batch insert is an invariant violation.
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(
                    "grant:" + group, userId, "ledger batch insert row count mismatch");
        }
        log.info(
                "credits granted",
                StructuredArguments.kv("event", "credit_granted"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("bucket", bucket.name()),
                StructuredArguments.kv("amountMicros", amount.amount()),
                StructuredArguments.kv("source", entryType));
    }

    private void releaseWalletHold(long userId, String requestId, HoldRow hold, Instant now) {
        long subHold = hold.getSubHoldMicros().amount();
        long packHold = hold.getPackHoldMicros().amount();
        int updated = subHold == 0 && packHold == 0
                ? 1
                : walletMapper.releaseConditionalUpdate(userId, subHold, packHold, now);
        if (updated != 1) {
            throw new SettleInvariantViolationException(
                    requestId, userId, "release conditional update affected " + updated);
        }
    }

    private void writeConsumption(long userId, String requestId, long subCost, long packCost, Instant now) {
        String group = Tokens.randomHex(16);
        List<LedgerEntryRow> entries = new ArrayList<>(3);
        if (subCost > 0) {
            long subAccountId = ensureAccount(Bucket.SUBSCRIPTION.accountType(), userId, now);
            entries.add(
                    entry(group, subAccountId, -subCost, ENTRY_TYPE_CONSUMPTION, requestId, "chat consumption", now));
        }
        if (packCost > 0) {
            long packAccountId = ensureAccount(Bucket.PACK.accountType(), userId, now);
            entries.add(
                    entry(group, packAccountId, -packCost, ENTRY_TYPE_CONSUMPTION, requestId, "chat consumption", now));
        }
        long sysAccountId = ensureAccount(SYS_CONSUMPTION, null, now);
        entries.add(entry(
                group, sysAccountId, subCost + packCost, ENTRY_TYPE_CONSUMPTION, requestId, "chat consumption", now));
        if (ledgerMapper.batchInsert(entries) != entries.size()) {
            throw new SettleInvariantViolationException(requestId, userId, "ledger batch insert row count mismatch");
        }
    }

    private long ensureAccount(String accountType, Long userId, Instant now) {
        long userKey = userId == null ? 0L : userId;
        // Fast path: a lock-free consistent read avoids INSERT IGNORE duplicate-check locks on hot
        // system accounts (SYS_CONSUMPTION / SYS_ADJUSTMENT), which deadlocked concurrent settles
        // across different wallets in M5 load tests. Insert only when the account truly is missing.
        Long accountId = ledgerMapper.selectAccountId(accountType, userKey);
        if (accountId != null) {
            return accountId;
        }
        ledgerMapper.ensureAccount(accountType, userId, userKey, now);
        accountId = ledgerMapper.selectAccountId(accountType, userKey);
        if (accountId == null) {
            throw new IllegalStateException("ledger account missing: " + accountType + "/" + userKey);
        }
        return accountId;
    }

    private static LedgerEntryRow entry(
            String group,
            long accountId,
            long amountMicros,
            String entryType,
            String requestId,
            String note,
            Instant now) {
        LedgerEntryRow row = new LedgerEntryRow();
        row.setEntryGroup(group);
        row.setAccountId(accountId);
        row.setAmountMicros(amountMicros);
        row.setEntryType(entryType);
        row.setRequestId(requestId);
        row.setNote(note);
        row.setCreatedAt(now);
        return row;
    }

    private static void requireActiveTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("wallet mutation requires an active transaction");
        }
    }

    /** Result of a sweeper-reclaimed hold. */
    public record ExpiredHold(String requestId, long userId, long releasedMicros) {}
}
