package com.bookfriend.foundation.wallet.service;

import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.persistence.AccountMapper;
import com.bookfriend.foundation.wallet.persistence.CreditLotMapper;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    public static final String PAY_CLEARING = "PAY_CLEARING";
    public static final String SALES_PAYABLE = "SALES_PAYABLE";
    public static final String PLATFORM_ISSUANCE = "PLATFORM_ISSUANCE";
    public static final String USER_CREDIT = "USER_CREDIT";
    public static final String USER_FROZEN = "USER_FROZEN";
    public static final String PLATFORM_REVENUE = "PLATFORM_REVENUE";

    private final AccountMapper accounts;
    private final CreditLotMapper lots;
    private final PayLedgerMapper payLedger;
    private final TokenLedgerMapper tokenLedger;

    public WalletService(AccountMapper accounts, CreditLotMapper lots,
                         PayLedgerMapper payLedger, TokenLedgerMapper tokenLedger) {
        this.accounts = accounts;
        this.lots = lots;
        this.payLedger = payLedger;
        this.tokenLedger = tokenLedger;
    }

    @Transactional
    public WalletAccount ensureAccount(long userId, LocalDateTime now) {
        WalletAccount account = accounts.findByUserId(userId);
        if (account != null) {
            return account;
        }
        try {
            accounts.insert(userId, now);
        } catch (DuplicateKeyException ignored) {

        }
        return accounts.findByUserId(userId);
    }

    public WalletAccount account(long userId) {
        return accounts.findByUserId(userId);
    }


    public WalletAccount lockAccount(long userId) {
        return accounts.lockByUserId(userId);
    }

    public List<CreditLot> lots(long userId) {
        return lots.listByUser(userId);
    }

    public CreditLot lotByOrder(long orderId) {
        return lots.findByOrderId(orderId);
    }


    public CreditLot lockLotByOrder(long orderId) {
        return lots.lockByOrderId(orderId);
    }

    @Transactional
    public void postPaymentSuccess(long userId, String orderNo, long orderId, long amountCents,
                                   String idempotencyKey, LocalDateTime now) {
        if (payLedger.countByKey(idempotencyKey) > 0) {
            return;
        }
        postPayTxn(userId, "PAYMENT", "order", orderId, idempotencyKey, now,
                PAY_CLEARING, SALES_PAYABLE, amountCents);
    }

    @Transactional
    public void postPaymentRefund(long userId, String refundNo, long orderId, long amountCents,
                                  String idempotencyKey, LocalDateTime now) {
        if (payLedger.countByKey(idempotencyKey) > 0) {
            return;
        }
        postPayTxn(userId, "REFUND", "order", orderId, idempotencyKey, now,
                SALES_PAYABLE, PAY_CLEARING, amountCents);
    }

    private void postPayTxn(long userId, String type, String refType, long refId, String key,
                            LocalDateTime now, String debitCode, String creditCode, long amount) {
        if (amount <= 0) {
            throw new IllegalStateException("ledger amount must be positive");
        }
        try {
            payLedger.insertTxn("PT-" + UUID.randomUUID(), type, refType, refId, userId, key, now);
        } catch (DuplicateKeyException concurrentSameKey) {

            return;
        }
        long txnId = payLedger.lastInsertId();
        payLedger.insertEntry(txnId, debitCode, "D", amount);
        payLedger.insertEntry(txnId, creditCode, "C", amount);
    }

    @Transactional
    public boolean issueOrderCredits(long userId, long orderId, long credits, LocalDateTime now) {
        if (lots.findByOrderId(orderId) != null) {
            return false;
        }
        ensureAccount(userId, now);
        long txnId = claimTokenTxn(userId, "ISSUE", "order", orderId, "issue:order:" + orderId, now);
        if (txnId < 0) {

            return false;
        }
        if (accounts.addAvailable(userId, credits, now) == 0) {
            throw new IllegalStateException("wallet account missing or credits would become negative");
        }
        lots.insert(userId, orderId, credits, now);
        insertTokenEntries(txnId, PLATFORM_ISSUANCE, USER_CREDIT, credits, credits);
        return true;
    }

    @Transactional
    public long chargeAvailable(long userId, String idempotencyKey, long amount, LocalDateTime now) {
        if (tokenLedger.countByKey(idempotencyKey) > 0) {
            return 0;
        }
        if (amount <= 0) {
            return 0;
        }
        ensureAccount(userId, now);
        WalletAccount account = accounts.lockByUserId(userId);
        if (account == null) {
            return 0;
        }
        long charge = Math.min(amount, account.availableCredits());
        if (charge <= 0) {
            return 0;
        }
        long txnId = claimTokenTxn(userId, "OVERAGE", "reservation", 0, idempotencyKey, now);
        if (txnId < 0) {

            return 0;
        }
        if (accounts.consumeAvailable(userId, charge, now) == 0) {
            throw new WalletExceptions.InsufficientCreditsException("可用余额不足");
        }
        consumeLotsFifo(userId, charge, now);
        insertTokenEntries(txnId, USER_CREDIT, PLATFORM_REVENUE, charge, charge);
        return charge;
    }

    @Transactional
    public void refundCreditsFromLot(long userId, long orderId, String refundNo, long credits,
                                     LocalDateTime now) {
        ensureAccount(userId, now);
        long txnId = claimTokenTxn(userId, "REFUND", "order", orderId, "refundcredits:" + refundNo, now);
        if (txnId < 0) {

            return;
        }
        accounts.lockByUserId(userId);
        CreditLot lot = lots.lockByOrderId(orderId);
        if (lot == null) {
            throw new WalletExceptions.RefundLotUsedException("订单没有 credit lot");
        }
        if (credits <= 0 || credits > lot.remaining()) {
            throw new WalletExceptions.RefundLotUsedException("退款 credits 超过 lot 未消耗且未退余额");
        }
        if (accounts.subtractAvailable(userId, credits, now) == 0) {
            throw new WalletExceptions.RefundInsufficientAvailableException("可用余额不足，无法扣回未消耗 credits");
        }
        if (lots.addRefunded(lot.id(), credits, now) == 0) {
            throw new WalletExceptions.RefundLotUsedException("lot 未退余额不足");
        }
        insertTokenEntries(txnId, USER_CREDIT, PLATFORM_ISSUANCE, credits, credits);
    }

    @Transactional
    public long creditBackOverClaw(long userId, long orderId, String batchKey, long credits,
                                   LocalDateTime now) {
        if (credits <= 0) {
            throw new IllegalArgumentException("credits must be positive");
        }
        ensureAccount(userId, now);
        String key = "clawadjust:" + batchKey + ":" + orderId;
        long txnId = claimTokenTxn(userId, "CLAW_ADJUST", "order", orderId, key, now);
        if (txnId < 0) {
            return 0;
        }
        accounts.lockByUserId(userId);
        CreditLot lot = lots.lockByOrderId(orderId);
        if (lot == null || lot.userId() != userId) {
            throw new WalletExceptions.WalletInconsistencyException("claw adjustment lot missing");
        }
        if (lot.refundedCredits() < credits) {
            throw new WalletExceptions.WalletInconsistencyException(
                    "claw adjustment exceeds refunded credits");
        }
        if (accounts.addAvailable(userId, credits, now) == 0) {
            throw new WalletExceptions.WalletInconsistencyException(
                    "claw adjustment account update failed");
        }
        if (lots.reduceRefunded(lot.id(), credits, now) == 0) {
            throw new WalletExceptions.WalletInconsistencyException(
                    "claw adjustment lot update failed");
        }
        insertTokenEntries(txnId, PLATFORM_ISSUANCE, USER_CREDIT, credits, credits);
        return credits;
    }

    @Transactional
    public WalletAccount freezeForReservation(long userId, String reservationNo, long amount,
                                             LocalDateTime now) {
        if (tokenLedger.countByKey("freeze:" + reservationNo) > 0) {
            return accounts.lockByUserId(userId);
        }
        ensureAccount(userId, now);
        long txnId = claimTokenTxn(userId, "FREEZE", "reservation", 0, "freeze:" + reservationNo, now);
        if (txnId < 0) {
            return accounts.lockByUserId(userId);
        }
        if (accounts.freeze(userId, amount, now) == 0) {
            throw new WalletExceptions.InsufficientCreditsException("可用 credits 不足");
        }
        insertTokenEntries(txnId, USER_CREDIT, USER_FROZEN, amount, amount);
        return accounts.findByUserId(userId);
    }

    @Transactional
    public void settleReservation(long userId, String reservationNo, long reserved, long actual,
                                  LocalDateTime now) {
        if (tokenLedger.countByKey("settle:" + reservationNo) > 0) {
            return;
        }
        if (actual < 0 || actual > reserved) {
            throw new IllegalArgumentException("actual credits must be within [0, reserved]");
        }
        long txnId = claimTokenTxn(userId, "SETTLE", "reservation", 0, "settle:" + reservationNo, now);
        if (txnId < 0) {
            return;
        }
        if (actual > 0 && accounts.consumeFrozen(userId, actual, now) == 0) {
            log.error("wallet settle frozen inconsistency: userId={} reservationNo={} actual={} reserved={}",
                    userId, reservationNo, actual, reserved);
            throw new WalletExceptions.WalletInconsistencyException(
                    "冻结余额不足以结算: reservation=" + reservationNo);
        }
        if (actual > 0) {
            consumeLotsFifo(userId, actual, now);
        }
        long released = reserved - actual;
        if (released > 0 && accounts.releaseToAvailable(userId, released, now) == 0) {
            log.error("wallet settle release inconsistency: userId={} reservationNo={} released={} reserved={}",
                    userId, reservationNo, released, reserved);
            throw new WalletExceptions.WalletInconsistencyException(
                    "冻结余额不足以释放: reservation=" + reservationNo);
        }
        tokenLedger.insertEntry(txnId, USER_FROZEN, "D", reserved);
        if (actual > 0) {
            tokenLedger.insertEntry(txnId, PLATFORM_REVENUE, "C", actual);
        }
        if (released > 0) {
            tokenLedger.insertEntry(txnId, USER_CREDIT, "C", released);
        }
    }

    @Transactional
    public void releaseReservation(long userId, String reservationNo, long amount, LocalDateTime now) {
        if (tokenLedger.countByKey("release:" + reservationNo) > 0) {
            return;
        }
        long txnId = claimTokenTxn(userId, "RELEASE", "reservation", 0, "release:" + reservationNo, now);
        if (txnId < 0) {
            return;
        }
        if (accounts.releaseToAvailable(userId, amount, now) == 0) {
            throw new WalletExceptions.InsufficientCreditsException("冻结余额不足");
        }
        insertTokenEntries(txnId, USER_FROZEN, USER_CREDIT, amount, amount);
    }

    @Transactional
    public boolean postpaidCharge(long userId, String jobKey, long actual, LocalDateTime now) {
        if (actual <= 0) {
            return true;
        }
        WalletAccount locked = accounts.lockByUserId(userId);
        if (locked == null) {
            return false;
        }
        String key = "postpaid:" + jobKey;
        if (tokenLedger.countByKey(key) > 0) {
            return true;
        }
        if (locked.availableCredits() < actual) {
            return false;
        }
        long txnId;
        try {
            tokenLedger.insertTxn("TT-" + UUID.randomUUID(), "POSTPAID", "job", 0, userId, key, now);
            txnId = tokenLedger.lastInsertId();
        } catch (DuplicateKeyException concurrentSameKey) {
            return true;
        }
        if (accounts.consumeAvailable(userId, actual, now) == 0) {
            throw new WalletExceptions.WalletInconsistencyException("钱包余额状态异常");
        }
        consumeLotsFifo(userId, actual, now);
        insertTokenEntries(txnId, USER_CREDIT, PLATFORM_REVENUE, actual, actual);
        return true;
    }

    private void consumeLotsFifo(long userId, long amount, LocalDateTime now) {
        long remaining = amount;
        for (CreditLot lot : lots.listConsumable(userId)) {
            if (remaining <= 0) {
                return;
            }
            long take = Math.min(remaining, lot.remaining());
            if (lots.consume(lot.id(), take, now) == 0) {
                log.error("wallet lot consume inconsistency: userId={} lotId={} take={} amount={}",
                        userId, lot.id(), take, amount);
                throw new WalletExceptions.WalletInconsistencyException(
                        "credit lot changed concurrently or insufficient");
            }
            remaining -= take;
        }
        if (remaining > 0) {
            log.error("wallet lot coverage inconsistency: userId={} remaining={} amount={}",
                    userId, remaining, amount);
            throw new WalletExceptions.WalletInconsistencyException(
                    "credit lots do not cover consumed credits");
        }
    }


    private long claimTokenTxn(long userId, String type, String refType, long refId, String key,
                               LocalDateTime now) {
        try {
            tokenLedger.insertTxn("TT-" + UUID.randomUUID(), type, refType, refId, userId, key, now);
        } catch (DuplicateKeyException concurrentSameKey) {
            return -1L;
        }
        return tokenLedger.lastInsertId();
    }

    private void insertTokenEntries(long txnId, String debitCode, String creditCode,
                                    long debit, long credit) {
        if (debit != credit) {
            throw new IllegalStateException("token txn unbalanced");
        }
        tokenLedger.insertEntry(txnId, debitCode, "D", debit);
        if (credit > 0) {
            tokenLedger.insertEntry(txnId, creditCode, "C", credit);
        }
    }
}
