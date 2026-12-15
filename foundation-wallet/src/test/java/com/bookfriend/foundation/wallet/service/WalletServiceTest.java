package com.bookfriend.foundation.wallet.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.persistence.AccountMapper;
import com.bookfriend.foundation.wallet.persistence.CreditLotMapper;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

class WalletServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 0, 0);

    private AccountMapper accounts;
    private CreditLotMapper lots;
    private PayLedgerMapper payLedger;
    private TokenLedgerMapper tokenLedger;
    private WalletService wallet;

    @BeforeEach
    void setUp() {
        accounts = mock(AccountMapper.class);
        lots = mock(CreditLotMapper.class);
        payLedger = mock(PayLedgerMapper.class);
        tokenLedger = mock(TokenLedgerMapper.class);
        wallet = new WalletService(accounts, lots, payLedger, tokenLedger);
    }

    @Test
    void payLedgerDuplicateKeyReturnsIdempotentlyWithoutEntries() {
        when(payLedger.countByKey("pay:1")).thenReturn(0);
        org.mockito.Mockito.doThrow(new DuplicateKeyException("uk_wlt_pay_txns_idem"))
                .when(payLedger).insertTxn(anyString(), anyString(), anyString(), anyLong(),
                        anyLong(), eq("pay:1"), any());

        wallet.postPaymentSuccess(7L, "P1", 1L, 1000, "pay:1", NOW);

        verify(payLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
        verify(payLedger, never()).lastInsertId();
    }

    @Test
    void payLedgerNormalPathWritesBalancedEntries() {
        when(payLedger.countByKey("pay:1")).thenReturn(0);
        when(payLedger.lastInsertId()).thenReturn(5L);

        wallet.postPaymentSuccess(7L, "P1", 1L, 1000, "pay:1", NOW);

        verify(payLedger).insertTxn(anyString(), eq("PAYMENT"), eq("order"), eq(1L), eq(7L),
                eq("pay:1"), eq(NOW));
        verify(payLedger).insertEntry(5L, WalletService.PAY_CLEARING, "D", 1000);
        verify(payLedger).insertEntry(5L, WalletService.SALES_PAYABLE, "C", 1000);
    }

    @Test
    void chargeAvailableDuplicateKeyReturnsZeroWithoutConsumingBalance() {
        WalletAccount account = new WalletAccount(1L, 7L, 100, 0, 0);
        when(tokenLedger.countByKey("overage:r1")).thenReturn(0);
        when(accounts.findByUserId(7L)).thenReturn(account);
        org.mockito.Mockito.doThrow(new DuplicateKeyException("uk_wlt_token_txns_idem"))
                .when(tokenLedger).insertTxn(anyString(), anyString(), anyString(), anyLong(),
                        anyLong(), eq("overage:r1"), any());

        long charged = wallet.chargeAvailable(7L, "overage:r1", 50, NOW);

        assertEquals(0, charged);
        verify(accounts, never()).consumeAvailable(anyLong(), anyLong(), any());
        verify(lots, never()).listConsumable(anyLong());
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void issueOrderCreditsDuplicateTokenKeyReturnsFalseWithoutCrediting() {
        when(lots.findByOrderId(9L)).thenReturn(null);
        when(accounts.findByUserId(7L)).thenReturn(new WalletAccount(1L, 7L, 0, 0, 0));
        org.mockito.Mockito.doThrow(new DuplicateKeyException("dup"))
                .when(tokenLedger).insertTxn(anyString(), anyString(), anyString(), anyLong(),
                        anyLong(), eq("issue:order:9"), any());

        boolean issued = wallet.issueOrderCredits(7L, 9L, 100, NOW);

        assertFalse(issued);
        verify(accounts, never()).addAvailable(anyLong(), anyLong(), any());
        verify(lots, never()).insert(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void postpaidChargeDuplicateKeyReturnsTrueWithoutConsuming() {
        when(tokenLedger.countByKey("postpaid:job1")).thenReturn(0);
        when(accounts.lockByUserId(7L)).thenReturn(new WalletAccount(1L, 7L, 100, 0, 0));
        org.mockito.Mockito.doThrow(new DuplicateKeyException("dup"))
                .when(tokenLedger).insertTxn(anyString(), anyString(), anyString(), anyLong(),
                        anyLong(), eq("postpaid:job1"), any());

        boolean charged = wallet.postpaidCharge(7L, "job1", 20, NOW);

        assertTrue(charged);
        verify(accounts, never()).consumeAvailable(anyLong(), anyLong(), any());
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void postpaidChargeInsufficientBalanceDoesNotWriteLedger() {
        when(tokenLedger.countByKey("postpaid:job2")).thenReturn(0);
        when(accounts.lockByUserId(7L)).thenReturn(new WalletAccount(1L, 7L, 5, 0, 0));

        boolean charged = wallet.postpaidCharge(7L, "job2", 20, NOW);

        assertFalse(charged);
        verify(tokenLedger, never()).insertTxn(anyString(), anyString(), anyString(), anyLong(),
                anyLong(), anyString(), any());
        verify(accounts, never()).consumeAvailable(anyLong(), anyLong(), any());
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void settleReservationFrozenShortageFailsExplicitlyWithoutHalfCommit() {
        when(tokenLedger.countByKey("settle:r1")).thenReturn(0);
        when(tokenLedger.lastInsertId()).thenReturn(44L);
        when(accounts.consumeFrozen(7L, 10L, NOW)).thenReturn(0);

        WalletExceptions.WalletInconsistencyException error = assertThrows(
                WalletExceptions.WalletInconsistencyException.class,
                () -> wallet.settleReservation(7L, "r1", 10, 10, NOW));

        assertTrue(error.getMessage().contains("冻结余额不足"));
        verify(accounts, never()).releaseToAvailable(anyLong(), anyLong(), any());
        verify(lots, never()).listConsumable(anyLong());
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void settleReservationLotShortageFailsExplicitlyWithoutRelease() {
        when(tokenLedger.countByKey("settle:r2")).thenReturn(0);
        when(tokenLedger.lastInsertId()).thenReturn(45L);
        when(accounts.consumeFrozen(7L, 10L, NOW)).thenReturn(1);
        CreditLot lot = new CreditLot(1L, 7L, 99L, 3, 0, 0, "ACTIVE", NOW);
        when(lots.listConsumable(7L)).thenReturn(List.of(lot));
        when(lots.consume(1L, 3L, NOW)).thenReturn(1);

        WalletExceptions.WalletInconsistencyException error = assertThrows(
                WalletExceptions.WalletInconsistencyException.class,
                () -> wallet.settleReservation(7L, "r2", 10, 10, NOW));

        assertTrue(error.getMessage().contains("do not cover"));
        verify(accounts, never()).releaseToAvailable(anyLong(), anyLong(), any());
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }

    @Test
    void issueOrderCreditsAddAvailableGuardZeroThrowsExplicitly() {
        when(lots.findByOrderId(9L)).thenReturn(null);
        when(accounts.findByUserId(7L)).thenReturn(new WalletAccount(1L, 7L, 0, 0, 0));
        when(tokenLedger.lastInsertId()).thenReturn(50L);
        when(accounts.addAvailable(eq(7L), eq(-5L), any())).thenReturn(0);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> wallet.issueOrderCredits(7L, 9L, -5L, NOW));

        assertTrue(error.getMessage().contains("negative"));
        verify(lots, never()).insert(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void settleReservationLotConsumeRaceFailsExplicitly() {
        when(tokenLedger.countByKey("settle:r3")).thenReturn(0);
        when(tokenLedger.lastInsertId()).thenReturn(46L);
        when(accounts.consumeFrozen(7L, 5L, NOW)).thenReturn(1);
        when(lots.listConsumable(7L)).thenReturn(List.of(
                new CreditLot(1L, 7L, 99L, 5, 0, 0, "ACTIVE", NOW)));
        when(lots.consume(anyLong(), anyLong(), any())).thenReturn(0);

        assertThrows(WalletExceptions.WalletInconsistencyException.class,
                () -> wallet.settleReservation(7L, "r3", 5, 5, NOW));
        verify(tokenLedger, never()).insertEntry(anyLong(), anyString(), anyString(), anyLong());
    }
}
