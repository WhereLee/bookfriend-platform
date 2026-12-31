package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.repo.BillRepository;
import com.bookfriend.virtualpay.repo.RefundRepository;
import com.bookfriend.virtualpay.repo.TradeRepository;
import com.bookfriend.virtualpay.repo.VpRefund;
import com.bookfriend.virtualpay.repo.VpTrade;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Daily channel bill: trades and refunds touching the business day ({@code Asia/Shanghai} by
 * default) plus a SHA-256 checksum over the canonical {@code {billDate, trades, refunds}} JSON
 * (computed without {@code checksum}).
 */
@Service
public class BillService {

    private final TradeRepository tradeRepository;
    private final RefundRepository refundRepository;
    private final BillRepository billRepository;
    private final ObjectMapper objectMapper;
    private final BillingCalendar calendar;
    private final Clock clock;

    public BillService(
            TradeRepository tradeRepository,
            RefundRepository refundRepository,
            BillRepository billRepository,
            ObjectMapper objectMapper,
            BillingCalendar calendar,
            Clock clock) {
        this.tradeRepository = tradeRepository;
        this.refundRepository = refundRepository;
        this.billRepository = billRepository;
        this.objectMapper = objectMapper;
        this.calendar = calendar;
        this.clock = clock;
    }

    public BillResult getBill(LocalDate billDate) {
        Instant from = calendar.startOfDay(billDate);
        Instant to = calendar.endOfDay(billDate);
        List<Map<String, Object>> trades = new ArrayList<>();
        for (VpTrade trade : tradeRepository.listForBill(from, to)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tradeNo", trade.tradeNo());
            row.put("outTradeNo", trade.outTradeNo());
            row.put("amountFen", trade.amountFen());
            row.put("status", trade.status());
            row.put("paidAt", trade.paidAt() == null ? null : trade.paidAt().toString());
            row.put("createdAt", trade.createdAt().toString());
            row.put("agreementNo", trade.agreementNo());
            trades.add(row);
        }
        List<Map<String, Object>> refunds = new ArrayList<>();
        for (VpRefund refund : refundRepository.listForBill(from, to)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("refundNo", refund.refundNo());
            row.put("outRefundNo", refund.outRefundNo());
            row.put("tradeNo", refund.tradeNo());
            row.put("amountFen", refund.amountFen());
            row.put("status", refund.status());
            row.put("createdAt", refund.createdAt().toString());
            row.put(
                    "finishedAt",
                    refund.finishedAt() == null ? null : refund.finishedAt().toString());
            refunds.add(row);
        }
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("billDate", billDate.toString());
        canonical.put("trades", trades);
        canonical.put("refunds", refunds);
        String checksum = sha256Hex(writeJson(canonical));
        Map<String, Object> content = new LinkedHashMap<>(canonical);
        content.put("generatedAt", clock.instant().toString());
        content.put("checksum", checksum);
        String contentJson = writeJson(content);
        billRepository.upsert(billDate, contentJson, checksum, clock.instant());
        return new BillResult(billDate, parse(contentJson), checksum);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize bill", e);
        }
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot parse bill", e);
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Bill content plus its checksum. */
    public record BillResult(LocalDate billDate, JsonNode content, String checksum) {}
}
