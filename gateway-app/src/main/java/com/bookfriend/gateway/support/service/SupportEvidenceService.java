package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.gateway.mapper.ChatRequestMapper;
import com.bookfriend.gateway.gateway.model.ChatRequestViewRow;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Read-only evidence pack for a ticket: the order, refund, metered request, subscription, wallet
 * snapshot, reconciliation differences and the reader's other recent tickets — all whitelisted
 * fields, all scoped to the ticket's own reader. Nothing here can change state; the pack is what
 * triage, the ops evidence card and the assistant see.
 */
@Service
public class SupportEvidenceService {

    private final PaymentOrderMapper orderMapper;
    private final RefundOrderMapper refundMapper;
    private final ChatRequestMapper chatRequestMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final WalletMapper walletMapper;
    private final ReconciliationMapper reconciliationMapper;
    private final SupportTicketMapper ticketMapper;

    public SupportEvidenceService(
            PaymentOrderMapper orderMapper,
            RefundOrderMapper refundMapper,
            ChatRequestMapper chatRequestMapper,
            SubscriptionMapper subscriptionMapper,
            WalletMapper walletMapper,
            ReconciliationMapper reconciliationMapper,
            SupportTicketMapper ticketMapper) {
        this.orderMapper = orderMapper;
        this.refundMapper = refundMapper;
        this.chatRequestMapper = chatRequestMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.walletMapper = walletMapper;
        this.reconciliationMapper = reconciliationMapper;
        this.ticketMapper = ticketMapper;
    }

    public EvidencePack build(SupportTicketRow ticket) {
        List<String> refs = new ArrayList<>();
        OrderEvidence order = null;
        RefundEvidence refund = null;
        if (ticket.getOrderNo() != null) {
            PaymentOrderRow row = orderMapper.selectByOrderNo(ticket.getOrderNo());
            if (row != null) {
                order = new OrderEvidence(
                        row.getOrderNo(),
                        row.getProductType(),
                        row.getProductCode(),
                        row.getAmountFen(),
                        row.getIncludedMicros(),
                        row.getStatus(),
                        row.getChannel(),
                        row.getCreatedAt(),
                        row.getPaidAt());
                if (row.getUserId() == ticket.getUserId()) {
                    refs.add("order:" + row.getOrderNo());
                    RefundOrderRow refundRow = refundMapper.selectActiveByOrderNo(row.getOrderNo());
                    if (refundRow != null) {
                        refund = new RefundEvidence(
                                refundRow.getRefundNo(),
                                refundRow.getAmountFen(),
                                refundRow.getStatus(),
                                refundRow.getReason(),
                                refundRow.getCreatedAt());
                        refs.add("refund:" + refundRow.getRefundNo());
                    }
                } else {
                    order = null;
                }
            }
        }
        RequestEvidence request = null;
        if (ticket.getRequestId() != null) {
            ChatRequestViewRow row =
                    chatRequestMapper.selectDetailByRequestId(ticket.getUserId(), ticket.getRequestId());
            if (row != null) {
                request = new RequestEvidence(
                        row.getRequestId(),
                        row.getModel(),
                        row.getStatus(),
                        row.getSettleStatus(),
                        row.getPromptTokens(),
                        row.getCompletionTokens(),
                        row.getCostMicros(),
                        row.getUsageSource(),
                        row.getErrorCode(),
                        row.getCreatedAt());
                refs.add("request:" + row.getRequestId());
            }
        }
        SubscriptionRow subscriptionRow = subscriptionMapper.selectLatestByUserId(ticket.getUserId());
        SubscriptionEvidence subscription = subscriptionRow == null
                ? null
                : new SubscriptionEvidence(
                        subscriptionRow.getId(),
                        subscriptionRow.getStatus(),
                        subscriptionRow.isAutoRenew(),
                        subscriptionRow.getPeriodStart(),
                        subscriptionRow.getPeriodEnd(),
                        subscriptionRow.getPendingPlanId());
        if (subscription != null) {
            refs.add("subscription:" + ticket.getUserId());
        }
        WalletRow walletRow = walletMapper.selectByUserId(ticket.getUserId());
        WalletEvidence wallet = walletRow == null
                ? null
                : new WalletEvidence(
                        walletRow.getSubBalanceMicros().amount(),
                        walletRow.getSubHeldMicros().amount(),
                        walletRow.getPackBalanceMicros().amount(),
                        walletRow.getPackHeldMicros().amount());
        if (wallet != null) {
            refs.add("wallet:" + ticket.getUserId());
        }

        Map<Long, ReconDiffEvidence> diffs = new LinkedHashMap<>();
        if (ticket.getRequestId() != null) {
            collectDiffs(diffs, ticket.getRequestId(), null);
        }
        if (ticket.getOrderNo() != null) {
            collectDiffs(diffs, null, ticket.getOrderNo());
        }
        for (Long id : diffs.keySet()) {
            refs.add("recon:" + id);
        }

        List<RelatedTicket> related = new ArrayList<>();
        for (SupportTicketRow row : ticketMapper.listByUser(ticket.getUserId(), null, 8)) {
            if (row.getTicketNo().equals(ticket.getTicketNo())) {
                continue;
            }
            related.add(new RelatedTicket(
                    row.getTicketNo(),
                    row.getCategory(),
                    row.getSubject(),
                    row.getStatus(),
                    row.getPriority(),
                    row.getCreatedAt()));
            refs.add("ticket:" + row.getTicketNo());
        }

        return new EvidencePack(
                ticket.getTicketNo(),
                ticket.getCategory(),
                ticket.getPriority(),
                ticket.getStatus(),
                ticket.getSubject(),
                ticket.getRequestId(),
                ticket.getOrderNo(),
                order,
                refund,
                request,
                subscription,
                wallet,
                new ArrayList<>(diffs.values()),
                related,
                refs);
    }

    private void collectDiffs(Map<Long, ReconDiffEvidence> target, String requestId, String orderNo) {
        List<ReconciliationItemRow> items =
                reconciliationMapper.selectItems(null, null, null, requestId, orderNo, null, null, 10);
        for (ReconciliationItemRow item : items) {
            target.putIfAbsent(
                    item.getId(),
                    new ReconDiffEvidence(
                            item.getId(),
                            item.getKind(),
                            item.getType(),
                            item.getStatus(),
                            item.getRequestId(),
                            item.getOrderNo(),
                            item.getDiffMicros(),
                            item.getCreatedAt()));
        }
    }

    /** Whitelisted, read-only snapshot of everything relevant to one ticket. */
    public record EvidencePack(
            String ticketNo,
            String category,
            String priority,
            String status,
            String subject,
            String requestId,
            String orderNo,
            OrderEvidence order,
            RefundEvidence refund,
            RequestEvidence request,
            SubscriptionEvidence subscription,
            WalletEvidence wallet,
            List<ReconDiffEvidence> reconciliationDiffs,
            List<RelatedTicket> relatedTickets,
            List<String> evidenceRefs) {}

    public record OrderEvidence(
            String orderNo,
            String productType,
            String productCode,
            long amountFen,
            long includedMicros,
            String status,
            String channel,
            Instant createdAt,
            Instant paidAt) {}

    public record RefundEvidence(String refundNo, long amountFen, String status, String reason, Instant createdAt) {}

    public record RequestEvidence(
            String requestId,
            String model,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Instant createdAt) {}

    public record SubscriptionEvidence(
            Long subscriptionId,
            String status,
            boolean autoRenew,
            Instant periodStart,
            Instant periodEnd,
            Long pendingPlanId) {}

    public record WalletEvidence(
            long subBalanceMicros, long subHeldMicros, long packBalanceMicros, long packHeldMicros) {}

    public record ReconDiffEvidence(
            long id,
            String kind,
            String type,
            String status,
            String requestId,
            String orderNo,
            long diffMicros,
            Instant createdAt) {}

    public record RelatedTicket(
            String ticketNo, String category, String subject, String status, String priority, Instant createdAt) {}
}
