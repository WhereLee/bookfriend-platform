package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.port.OrderEvidenceQuery;
import com.bookfriend.gateway.port.ReconDiffQuery;
import com.bookfriend.gateway.port.RequestEvidenceQuery;
import com.bookfriend.gateway.port.SubscriptionEvidenceQuery;
import com.bookfriend.gateway.port.WalletEvidenceQuery;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.SupportTicketRow;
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
 *
 * <p>Every cross-domain fact is fetched through a read-only port ({@code com.bookfriend.gateway.port}):
 * support never touches another domain's mappers or rows.
 */
@Service
public class SupportEvidenceService {

    private final OrderEvidenceQuery orderQuery;
    private final RequestEvidenceQuery requestQuery;
    private final SubscriptionEvidenceQuery subscriptionQuery;
    private final WalletEvidenceQuery walletQuery;
    private final ReconDiffQuery reconDiffQuery;
    private final SupportTicketMapper ticketMapper;

    public SupportEvidenceService(
            OrderEvidenceQuery orderQuery,
            RequestEvidenceQuery requestQuery,
            SubscriptionEvidenceQuery subscriptionQuery,
            WalletEvidenceQuery walletQuery,
            ReconDiffQuery reconDiffQuery,
            SupportTicketMapper ticketMapper) {
        this.orderQuery = orderQuery;
        this.requestQuery = requestQuery;
        this.subscriptionQuery = subscriptionQuery;
        this.walletQuery = walletQuery;
        this.reconDiffQuery = reconDiffQuery;
        this.ticketMapper = ticketMapper;
    }

    public EvidencePack build(SupportTicketRow ticket) {
        List<String> refs = new ArrayList<>();
        OrderEvidence order = null;
        RefundEvidence refund = null;
        if (ticket.getOrderNo() != null) {
            OrderEvidenceQuery.OrderSnapshot row = orderQuery.findOrder(ticket.getOrderNo());
            if (row != null) {
                order = new OrderEvidence(
                        row.orderNo(),
                        row.productType(),
                        row.productCode(),
                        row.amountFen(),
                        row.includedMicros(),
                        row.status(),
                        row.channel(),
                        row.createdAt(),
                        row.paidAt());
                if (row.userId() == ticket.getUserId()) {
                    refs.add("order:" + row.orderNo());
                    OrderEvidenceQuery.RefundSnapshot refundRow = orderQuery.findActiveRefund(row.orderNo());
                    if (refundRow != null) {
                        refund = new RefundEvidence(
                                refundRow.refundNo(),
                                refundRow.amountFen(),
                                refundRow.status(),
                                refundRow.reason(),
                                refundRow.createdAt());
                        refs.add("refund:" + refundRow.refundNo());
                    }
                } else {
                    order = null;
                }
            }
        }
        RequestEvidence request = null;
        if (ticket.getRequestId() != null) {
            RequestEvidenceQuery.RequestSnapshot row =
                    requestQuery.findRequest(ticket.getUserId(), ticket.getRequestId());
            if (row != null) {
                request = new RequestEvidence(
                        row.requestId(),
                        row.model(),
                        row.status(),
                        row.settleStatus(),
                        row.promptTokens(),
                        row.completionTokens(),
                        row.costMicros(),
                        row.usageSource(),
                        row.errorCode(),
                        row.createdAt());
                refs.add("request:" + row.requestId());
            }
        }
        SubscriptionEvidenceQuery.SubscriptionSnapshot subscriptionRow = subscriptionQuery.latest(ticket.getUserId());
        SubscriptionEvidence subscription = subscriptionRow == null
                ? null
                : new SubscriptionEvidence(
                        subscriptionRow.subscriptionId(),
                        subscriptionRow.status(),
                        subscriptionRow.autoRenew(),
                        subscriptionRow.periodStart(),
                        subscriptionRow.periodEnd(),
                        subscriptionRow.pendingPlanId());
        if (subscription != null) {
            refs.add("subscription:" + ticket.getUserId());
        }
        WalletEvidenceQuery.WalletSnapshot walletRow = walletQuery.find(ticket.getUserId());
        WalletEvidence wallet = walletRow == null
                ? null
                : new WalletEvidence(
                        walletRow.subBalanceMicros(),
                        walletRow.subHeldMicros(),
                        walletRow.packBalanceMicros(),
                        walletRow.packHeldMicros());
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
        for (ReconDiffQuery.ReconDiff item : reconDiffQuery.find(requestId, orderNo, 10)) {
            target.putIfAbsent(
                    item.id(),
                    new ReconDiffEvidence(
                            item.id(),
                            item.kind(),
                            item.type(),
                            item.status(),
                            item.requestId(),
                            item.orderNo(),
                            item.diffMicros(),
                            item.createdAt()));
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
