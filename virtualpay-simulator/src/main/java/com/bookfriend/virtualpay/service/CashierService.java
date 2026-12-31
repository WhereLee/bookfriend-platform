package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.metrics.VpMetrics;
import com.bookfriend.virtualpay.repo.AgreementRepository;
import com.bookfriend.virtualpay.repo.NonceRepository;
import com.bookfriend.virtualpay.repo.TradeRepository;
import com.bookfriend.virtualpay.repo.VpAgreement;
import com.bookfriend.virtualpay.repo.VpTrade;
import com.bookfriend.virtualpay.web.VpApiException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Cashier page flow: one-time form nonce, confirm-pay and cancel transitions on the channel side. */
@Service
public class CashierService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final TradeRepository tradeRepository;
    private final NonceRepository nonceRepository;
    private final AgreementRepository agreementRepository;
    private final NotifyService notifyService;
    private final VirtualPayProperties properties;
    private final VpMetrics metrics;
    private final Clock clock;

    public CashierService(
            TradeRepository tradeRepository,
            NonceRepository nonceRepository,
            AgreementRepository agreementRepository,
            NotifyService notifyService,
            VirtualPayProperties properties,
            VpMetrics metrics,
            Clock clock) {
        this.tradeRepository = tradeRepository;
        this.nonceRepository = nonceRepository;
        this.agreementRepository = agreementRepository;
        this.notifyService = notifyService;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Loads the trade and issues a fresh one-time form nonce bound to the trade's app. */
    @Transactional(rollbackFor = Exception.class)
    public CashierView begin(String tradeNo) {
        VpTrade trade = requireTrade(tradeNo);
        Instant now = clock.instant();
        String nonce = "cs_" + randomHex(16);
        nonceRepository.insertIfAbsent(trade.appId(), nonce, now);
        return new CashierView(trade, nonce, trade.expireAt().isBefore(now));
    }

    /**
     * Confirms payment: CREATED -> PAID (only before expiry) and enqueues TRADE_PAID callback. When the
     * trade was created with {@code outUserId} and the cashier form submits {@code signAgreement}, a
     * SIGNED auto-renew agreement is created in the same transaction and carried by the callback.
     */
    @Transactional(rollbackFor = Exception.class)
    public PayResult pay(String tradeNo, String formNonce, boolean signAgreement) {
        VpTrade trade = requireTrade(tradeNo);
        Instant now = clock.instant();
        consumeNonce(trade.appId(), formNonce, now);
        if (VpTrade.PAID.equals(trade.status())) {
            return new PayResult(CashierOutcome.ALREADY_PAID, trade.agreementNo());
        }
        if (VpTrade.CLOSED.equals(trade.status())) {
            throw new VpApiException("TRADE_CLOSED", HttpStatus.CONFLICT, "交易已关闭");
        }
        if (!trade.expireAt().isAfter(now)) {
            throw new VpApiException("TRADE_EXPIRED", HttpStatus.CONFLICT, "交易已过期");
        }
        if (tradeRepository.markPaid(trade.tradeNo(), now) == 1) {
            VpTrade paid = requireTrade(tradeNo);
            if (paid.agreementOutUserId() != null && signAgreement && paid.agreementNo() == null) {
                String agreementNo = "vpa_" + randomHex(12);
                agreementRepository.insert(new VpAgreement(
                        0L, agreementNo, paid.appId(), paid.agreementOutUserId(), VpAgreement.SIGNED, now, null));
                tradeRepository.bindAgreement(paid.tradeNo(), agreementNo);
                metrics.agreementSigned();
                paid = requireTrade(tradeNo);
            }
            notifyService.enqueueTradePaid(paid, now);
            metrics.tradePaid();
            return new PayResult(CashierOutcome.PAID, paid.agreementNo());
        }
        VpTrade current = requireTrade(tradeNo);
        if (VpTrade.PAID.equals(current.status())) {
            return new PayResult(CashierOutcome.ALREADY_PAID, current.agreementNo());
        }
        throw new VpApiException("TRADE_STATE_CONFLICT", HttpStatus.CONFLICT, "交易状态已变化，请刷新重试");
    }

    /** Cancels payment: CREATED -> CLOSED and enqueues TRADE_CLOSED callback. */
    @Transactional(rollbackFor = Exception.class)
    public CashierOutcome cancel(String tradeNo, String formNonce) {
        VpTrade trade = requireTrade(tradeNo);
        Instant now = clock.instant();
        consumeNonce(trade.appId(), formNonce, now);
        if (VpTrade.PAID.equals(trade.status())) {
            return CashierOutcome.ALREADY_PAID;
        }
        if (VpTrade.CLOSED.equals(trade.status())) {
            return CashierOutcome.ALREADY_CANCELLED;
        }
        if (tradeRepository.markClosed(trade.tradeNo()) == 1) {
            VpTrade closed = requireTrade(tradeNo);
            notifyService.enqueueTradeClosed(closed, now);
            return CashierOutcome.CANCELLED;
        }
        VpTrade current = requireTrade(tradeNo);
        if (VpTrade.PAID.equals(current.status())) {
            return CashierOutcome.ALREADY_PAID;
        }
        return CashierOutcome.ALREADY_CANCELLED;
    }

    private void consumeNonce(String appId, String formNonce, Instant now) {
        if (formNonce == null || formNonce.isBlank()) {
            throw new VpApiException("FORM_NONCE_INVALID", HttpStatus.BAD_REQUEST, "缺少表单令牌");
        }
        Instant notBefore = now.minusSeconds(properties.getCashier().getNonceTtlSeconds());
        if (!nonceRepository.consume(appId, formNonce, notBefore)) {
            throw new VpApiException("FORM_NONCE_INVALID", HttpStatus.BAD_REQUEST, "页面已失效，请刷新收银台");
        }
    }

    private VpTrade requireTrade(String tradeNo) {
        return tradeRepository
                .findByTradeNo(tradeNo)
                .orElseThrow(() -> new VpApiException("TRADE_NOT_FOUND", HttpStatus.NOT_FOUND, "交易不存在"));
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }

    /** Cashier page view: trade snapshot, one-time form nonce, expiry flag. */
    public record CashierView(VpTrade trade, String nonce, boolean expired) {}

    /** Outcome of a confirmed payment plus the auto-renew agreement signed with it (or null). */
    public record PayResult(CashierOutcome outcome, String agreementNo) {}

    /** Outcome of a cashier form submission. */
    public enum CashierOutcome {
        PAID,
        ALREADY_PAID,
        CANCELLED,
        ALREADY_CANCELLED
    }
}
