package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.metrics.VpMetrics;
import com.bookfriend.virtualpay.repo.AgreementRepository;
import com.bookfriend.virtualpay.repo.AppRepository;
import com.bookfriend.virtualpay.repo.NotifyTaskRepository;
import com.bookfriend.virtualpay.repo.RefundRepository;
import com.bookfriend.virtualpay.repo.TradeRepository;
import com.bookfriend.virtualpay.repo.VpAgreement;
import com.bookfriend.virtualpay.repo.VpRefund;
import com.bookfriend.virtualpay.repo.VpTrade;
import com.bookfriend.virtualpay.web.VpApiException;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Signed merchant API use cases: trade create/query/close, agreements (debit/cancel/query), refunds, bills. */
@Service
public class MerchantApiService {

    private static final Pattern BIZ_NO_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final TradeRepository tradeRepository;
    private final RefundRepository refundRepository;
    private final NotifyTaskRepository notifyTaskRepository;
    private final NotifyService notifyService;
    private final RefundProcessor refundProcessor;
    private final BillService billService;
    private final AgreementRepository agreementRepository;
    private final VirtualPayProperties properties;
    private final VpMetrics metrics;
    private final FailureInjection failureInjection;
    private final Clock clock;

    public MerchantApiService(
            TradeRepository tradeRepository,
            RefundRepository refundRepository,
            NotifyTaskRepository notifyTaskRepository,
            NotifyService notifyService,
            RefundProcessor refundProcessor,
            BillService billService,
            AgreementRepository agreementRepository,
            VirtualPayProperties properties,
            VpMetrics metrics,
            FailureInjection failureInjection,
            Clock clock) {
        this.tradeRepository = tradeRepository;
        this.refundRepository = refundRepository;
        this.notifyTaskRepository = notifyTaskRepository;
        this.notifyService = notifyService;
        this.refundProcessor = refundProcessor;
        this.billService = billService;
        this.agreementRepository = agreementRepository;
        this.properties = properties;
        this.metrics = metrics;
        this.failureInjection = failureInjection;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createTrade(AppRepository.AppRecord app, Map<String, String> params) {
        String outTradeNo = bizeNo(params, "outTradeNo");
        long amountFen = positiveLong(params, "amountFen");
        String subject = required(params, "subject", 128);
        String notifyUrl = required(params, "notifyUrl", 512);
        validateNotifyUrl(app, notifyUrl);
        String outUserId = optionalBizNo(params, "outUserId", 64);
        Instant expireAt = parseInstant(params.get("expireAt"), "expireAt");
        Instant now = clock.instant();
        if (!expireAt.isAfter(now)) {
            throw new VpApiException("INVALID_EXPIRE_AT", HttpStatus.BAD_REQUEST, "expireAt 必须晚于当前时间");
        }
        VpTrade existing =
                tradeRepository.findByOutTradeNo(app.appId(), outTradeNo).orElse(null);
        if (existing != null) {
            if (existing.amountFen() != amountFen) {
                throw new VpApiException("TRADE_EXISTS_AMOUNT_MISMATCH", HttpStatus.CONFLICT, "同一商户订单号金额不一致");
            }
            return tradeView(existing);
        }
        String tradeNo = "vpt_" + randomHex(12);
        VpTrade trade = new VpTrade(
                0L,
                tradeNo,
                app.appId(),
                outTradeNo,
                amountFen,
                subject,
                notifyUrl,
                outUserId,
                null,
                VpTrade.CREATED,
                expireAt,
                null,
                now);
        try {
            tradeRepository.insert(trade);
        } catch (DuplicateKeyException e) {
            VpTrade raced =
                    tradeRepository.findByOutTradeNo(app.appId(), outTradeNo).orElseThrow(() -> e);
            if (raced.amountFen() != amountFen) {
                throw new VpApiException("TRADE_EXISTS_AMOUNT_MISMATCH", HttpStatus.CONFLICT, "同一商户订单号金额不一致");
            }
            return tradeView(raced);
        }
        return tradeView(trade);
    }

    public Map<String, Object> queryTrade(AppRepository.AppRecord app, Map<String, String> params) {
        String outTradeNo = bizeNo(params, "outTradeNo");
        return tradeView(requireTrade(app.appId(), outTradeNo));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> closeTrade(AppRepository.AppRecord app, Map<String, String> params) {
        String outTradeNo = bizeNo(params, "outTradeNo");
        VpTrade trade = tradeRepository
                .findByOutTradeNoForUpdate(app.appId(), outTradeNo)
                .orElseThrow(() -> new VpApiException("TRADE_NOT_FOUND", HttpStatus.NOT_FOUND, "交易不存在"));
        if (VpTrade.PAID.equals(trade.status())) {
            throw new VpApiException("TRADE_ALREADY_PAID", HttpStatus.CONFLICT, "交易已支付，不能关单");
        }
        if (VpTrade.CREATED.equals(trade.status())) {
            if (tradeRepository.markClosed(trade.tradeNo()) == 1) {
                VpTrade closed = tradeRepository.findByTradeNo(trade.tradeNo()).orElseThrow();
                notifyService.enqueueTradeClosed(closed, clock.instant());
                return tradeView(closed);
            }
        }
        return tradeView(requireTrade(app.appId(), outTradeNo));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> refund(AppRepository.AppRecord app, Map<String, String> params) {
        String outTradeNo = bizeNo(params, "outTradeNo");
        String outRefundNo = bizNo(params, "outRefundNo");
        long refundAmountFen = positiveLong(params, "refundAmountFen");
        String reason = params.getOrDefault("reason", "refund");
        if (reason == null || reason.isBlank()) {
            reason = "refund";
        }
        if (reason.length() > 255) {
            reason = reason.substring(0, 255);
        }
        VpTrade trade = tradeRepository
                .findByOutTradeNoForUpdate(app.appId(), outTradeNo)
                .orElseThrow(() -> new VpApiException("TRADE_NOT_FOUND", HttpStatus.NOT_FOUND, "交易不存在"));
        VpRefund existing =
                refundRepository.findByOutRefundNo(app.appId(), outRefundNo).orElse(null);
        if (existing != null) {
            if (!existing.tradeNo().equals(trade.tradeNo()) || existing.amountFen() != refundAmountFen) {
                throw new VpApiException("REFUND_EXISTS_AMOUNT_MISMATCH", HttpStatus.CONFLICT, "同一退款单号参数不一致");
            }
            return refundView(existing);
        }
        if (!VpTrade.PAID.equals(trade.status())) {
            throw new VpApiException("TRADE_NOT_PAID", HttpStatus.CONFLICT, "交易未支付，不能退款");
        }
        long active = refundRepository.sumActiveByTrade(trade.tradeNo());
        if (active + refundAmountFen > trade.amountFen()) {
            throw new VpApiException("REFUND_EXCEEDS_PAID_AMOUNT", HttpStatus.CONFLICT, "累计退款金额超过实付金额");
        }
        String refundNo = "vpr_" + randomHex(12);
        VpRefund refund = new VpRefund(
                0L,
                refundNo,
                trade.tradeNo(),
                app.appId(),
                outRefundNo,
                refundAmountFen,
                reason,
                VpRefund.PROCESSING,
                clock.instant(),
                null);
        try {
            refundRepository.insert(refund);
        } catch (DuplicateKeyException e) {
            VpRefund raced =
                    refundRepository.findByOutRefundNo(app.appId(), outRefundNo).orElseThrow(() -> e);
            return refundView(raced);
        }
        return refundView(refund);
    }

    public Map<String, Object> queryRefund(AppRepository.AppRecord app, Map<String, String> params) {
        String outRefundNo = bizNo(params, "outRefundNo");
        VpRefund refund = refundRepository
                .findByOutRefundNo(app.appId(), outRefundNo)
                .orElseThrow(() -> new VpApiException("REFUND_NOT_FOUND", HttpStatus.NOT_FOUND, "退款单不存在"));
        refundProcessor.processIfDue(refund);
        VpRefund current = refundRepository.findByRefundNo(refund.refundNo()).orElse(refund);
        return refundView(current);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> resendNotify(AppRepository.AppRecord app, Map<String, String> params) {
        String notifyId = required(params, "notifyId", 64);
        int updated = notifyTaskRepository.resetForResend(notifyId, clock.instant());
        if (updated != 1) {
            throw new VpApiException("NOTIFY_NOT_RESENDABLE", HttpStatus.CONFLICT, "通知不存在或不是死信状态");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("notifyId", notifyId);
        data.put("status", "PENDING");
        return data;
    }

    /**
     * Merchant-initiated debit on a signed agreement: creates an already-paid trade and enqueues the
     * standard {@code TRADE_PAID} callback. Idempotent per {@code (appId, outTradeNo)}; the agreement
     * row is locked so debits serialize against a concurrent cancellation.
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> debit(AppRepository.AppRecord app, Map<String, String> params) {
        String agreementNo = required(params, "agreementNo", 48);
        String outTradeNo = bizNo(params, "outTradeNo");
        long amountFen = positiveLong(params, "amountFen");
        String subject = required(params, "subject", 128);
        String notifyUrl = required(params, "notifyUrl", 512);
        validateNotifyUrl(app, notifyUrl);
        VpAgreement agreement = agreementRepository
                .findByAgreementNoForUpdate(agreementNo)
                .filter(row -> row.appId().equals(app.appId()))
                .orElseThrow(() -> new VpApiException("AGREEMENT_NOT_FOUND", HttpStatus.NOT_FOUND, "代扣协议不存在"));
        if (!VpAgreement.SIGNED.equals(agreement.status())) {
            throw new VpApiException("AGREEMENT_NOT_ACTIVE", HttpStatus.CONFLICT, "代扣协议已解约，无法扣款");
        }
        VpTrade existing =
                tradeRepository.findByOutTradeNo(app.appId(), outTradeNo).orElse(null);
        if (existing != null) {
            if (existing.amountFen() != amountFen) {
                throw new VpApiException("TRADE_EXISTS_AMOUNT_MISMATCH", HttpStatus.CONFLICT, "同一商户订单号金额不一致");
            }
            return tradeView(existing);
        }
        if (failureInjection.debitFail()) {
            // PAY-13: injected debit failure (retryable for the merchant; no trade is created).
            throw new VpApiException("DEBIT_FAILED", HttpStatus.CONFLICT, "模拟代扣失败");
        }
        Instant now = clock.instant();
        VpTrade paid = new VpTrade(
                0L,
                "vpt_" + randomHex(12),
                app.appId(),
                outTradeNo,
                amountFen,
                subject,
                notifyUrl,
                agreement.outUserId(),
                agreement.agreementNo(),
                VpTrade.PAID,
                now,
                now,
                now);
        try {
            tradeRepository.insert(paid);
        } catch (DuplicateKeyException e) {
            VpTrade raced =
                    tradeRepository.findByOutTradeNo(app.appId(), outTradeNo).orElseThrow(() -> e);
            if (raced.amountFen() != amountFen) {
                throw new VpApiException("TRADE_EXISTS_AMOUNT_MISMATCH", HttpStatus.CONFLICT, "同一商户订单号金额不一致");
            }
            return tradeView(raced);
        }
        notifyService.enqueueTradePaid(paid, now);
        metrics.tradePaid();
        return tradeView(paid);
    }

    /** Cancels a signed agreement (idempotent; a second cancel keeps the original cancelledAt). */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> cancelAgreement(AppRepository.AppRecord app, Map<String, String> params) {
        String agreementNo = required(params, "agreementNo", 48);
        VpAgreement agreement = agreementRepository
                .findByAgreementNoForUpdate(agreementNo)
                .filter(row -> row.appId().equals(app.appId()))
                .orElseThrow(() -> new VpApiException("AGREEMENT_NOT_FOUND", HttpStatus.NOT_FOUND, "代扣协议不存在"));
        if (VpAgreement.SIGNED.equals(agreement.status())) {
            Instant now = clock.instant();
            if (agreementRepository.cancel(agreementNo, now) == 1) {
                metrics.agreementCancelled();
                agreement = agreementRepository.findByAgreementNo(agreementNo).orElse(agreement);
            }
        }
        return agreementView(agreement);
    }

    public Map<String, Object> queryAgreement(AppRepository.AppRecord app, Map<String, String> params) {
        String agreementNo = required(params, "agreementNo", 48);
        VpAgreement agreement = agreementRepository
                .findByAgreementNo(agreementNo)
                .filter(row -> row.appId().equals(app.appId()))
                .orElseThrow(() -> new VpApiException("AGREEMENT_NOT_FOUND", HttpStatus.NOT_FOUND, "代扣协议不存在"));
        return agreementView(agreement);
    }

    public Map<String, Object> getBill(Map<String, String> params) {
        String billDateRaw = required(params, "billDate", 10);
        LocalDate billDate;
        try {
            billDate = LocalDate.parse(billDateRaw);
        } catch (DateTimeParseException e) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, "billDate 格式应为 yyyy-MM-dd");
        }
        BillService.BillResult result = billService.getBill(billDate);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("billDate", result.billDate().toString());
        data.put("content", result.content());
        data.put("checksum", result.checksum());
        return data;
    }

    private VpTrade requireTrade(String appId, String outTradeNo) {
        return tradeRepository
                .findByOutTradeNo(appId, outTradeNo)
                .orElseThrow(() -> new VpApiException("TRADE_NOT_FOUND", HttpStatus.NOT_FOUND, "交易不存在"));
    }

    private void validateNotifyUrl(AppRepository.AppRecord app, String notifyUrl) {
        URI uri;
        try {
            uri = URI.create(notifyUrl);
        } catch (IllegalArgumentException e) {
            throw new VpApiException("NOTIFY_URL_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "notifyUrl 不合法");
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new VpApiException("NOTIFY_URL_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "notifyUrl 必须为 http/https");
        }
        String allowed = app.notifyAllowedHost();
        if (allowed != null && !allowed.isBlank() && !allowed.equalsIgnoreCase(host)) {
            throw new VpApiException("NOTIFY_URL_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "notifyUrl 主机不在白名单");
        }
    }

    private Map<String, Object> agreementView(VpAgreement agreement) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("agreementNo", agreement.agreementNo());
        view.put("outUserId", agreement.outUserId());
        view.put("status", agreement.status());
        view.put("createdAt", agreement.createdAt().toString());
        view.put(
                "cancelledAt",
                agreement.cancelledAt() == null ? null : agreement.cancelledAt().toString());
        return view;
    }

    private Map<String, Object> tradeView(VpTrade trade) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("tradeNo", trade.tradeNo());
        view.put("outTradeNo", trade.outTradeNo());
        view.put("amountFen", trade.amountFen());
        view.put("status", trade.status());
        view.put("payUrl", properties.getCashier().getBaseUrl() + "/vp/cashier/" + trade.tradeNo());
        view.put("expireAt", trade.expireAt().toString());
        view.put("paidAt", trade.paidAt() == null ? null : trade.paidAt().toString());
        view.put("agreementNo", trade.agreementNo());
        return view;
    }

    private Map<String, Object> refundView(VpRefund refund) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("refundNo", refund.refundNo());
        view.put("outRefundNo", refund.outRefundNo());
        view.put("tradeNo", refund.tradeNo());
        view.put("amountFen", refund.amountFen());
        view.put("status", refund.status());
        return view;
    }

    private static String bizeNo(Map<String, String> params, String name) {
        return bizNo(params, name);
    }

    private static String optionalBizNo(Map<String, String> params, String name, int maxLength) {
        String value = params.get(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() > maxLength || !BIZ_NO_PATTERN.matcher(value).matches()) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, name + " 只允许字母数字下划线连字符且不超过 " + maxLength);
        }
        return value;
    }

    private static String bizNo(Map<String, String> params, String name) {
        String value = required(params, name, 40);
        if (!BIZ_NO_PATTERN.matcher(value).matches()) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, name + " 只允许字母数字下划线连字符");
        }
        return value;
    }

    private static String required(Map<String, String> params, String name, int maxLength) {
        String value = params.get(name);
        if (value == null || value.isBlank()) {
            throw new VpApiException("MISSING_PARAM", HttpStatus.BAD_REQUEST, "缺少参数: " + name);
        }
        if (value.length() > maxLength) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, name + " 过长");
        }
        return value;
    }

    private static long positiveLong(Map<String, String> params, String name) {
        String raw = required(params, name, 20);
        try {
            long value = Long.parseLong(raw);
            if (value <= 0) {
                throw new NumberFormatException("non-positive");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, name + " 必须为正整数");
        }
    }

    private static Instant parseInstant(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new VpApiException("MISSING_PARAM", HttpStatus.BAD_REQUEST, "缺少参数: " + name);
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException e) {
            throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, name + " 必须为 ISO-8601 时间");
        }
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HEX.formatHex(buffer);
    }
}
