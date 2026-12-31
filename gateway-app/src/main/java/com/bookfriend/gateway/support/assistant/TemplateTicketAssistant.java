package com.bookfriend.gateway.support.assistant;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Deterministic template assistant: builds a summary, a draft reply and suggested actions only from
 * the evidence pack. No model, no network; it is the always-available fallback and the baseline
 * that proves the assistant pipeline works without any API key.
 */
@Component
public class TemplateTicketAssistant implements TicketAssistant {

    @Override
    public AssistantDraft generate(String kind, AssistantContext ctx) {
        return switch (kind) {
            case "SUMMARY" -> new AssistantDraft(truncate(summary(ctx), 120), List.of());
            case "DRAFT" -> new AssistantDraft(truncate(draft(ctx), 500), List.of());
            case "ACTIONS" -> new AssistantDraft("", actions(ctx));
            default -> throw new IllegalArgumentException("unsupported assistant kind: " + kind);
        };
    }

    private static String summary(AssistantContext ctx) {
        return "工单" + ctx.ticketNo() + "（" + ctx.category() + "/" + ctx.priority() + "，" + ctx.status() + "）："
                + ctx.subject() + "。" + facts(ctx) + "已附 "
                + ctx.evidence().evidenceRefs().size() + " 项证据。";
    }

    private static String draft(AssistantContext ctx) {
        String facts = facts(ctx);
        String core = facts.isEmpty()
                ? "您好，已收到您在本工单的反馈，工作人员正在核对相关信息，稍后会在本工单回复您。"
                : "您好，已核对您反馈的情况。" + facts + "以上事实来自本工单关联的订单、请求与账务记录。";
        return core + "如仍有疑问，可直接在本工单回复，工作人员会继续跟进。";
    }

    private static String facts(AssistantContext ctx) {
        StringBuilder sb = new StringBuilder();
        var e = ctx.evidence();
        if (e.order() != null) {
            sb.append("订单 ")
                    .append(e.order().orderNo())
                    .append(" 状态 ")
                    .append(e.order().status())
                    .append("、金额 ")
                    .append(e.order().amountFen())
                    .append(" 分");
            if (e.refund() != null) {
                sb.append("，退款单 ")
                        .append(e.refund().refundNo())
                        .append(" 状态 ")
                        .append(e.refund().status());
            }
            sb.append("；");
        }
        if (e.request() != null) {
            sb.append("请求 ")
                    .append(e.request().requestId())
                    .append(" 模型 ")
                    .append(e.request().model())
                    .append(" 结算 ")
                    .append(e.request().settleStatus())
                    .append("、费用 ")
                    .append(e.request().costMicros() == null ? 0L : e.request().costMicros())
                    .append(" 微元；");
        }
        if (e.subscription() != null) {
            sb.append("订阅状态 ").append(e.subscription().status()).append("；");
        }
        if (!e.reconciliationDiffs().isEmpty()) {
            sb.append("关联对账差异 ").append(e.reconciliationDiffs().size()).append(" 条；");
        }
        if (!e.relatedTickets().isEmpty()) {
            sb.append("同读者另有 ").append(e.relatedTickets().size()).append(" 张历史工单；");
        }
        return sb.toString();
    }

    private static List<String> actions(AssistantContext ctx) {
        var e = ctx.evidence();
        LinkedHashSet<String> actions = new LinkedHashSet<>();
        boolean paidOrder = e.order() != null && "PAID".equals(e.order().status()) && e.refund() == null;
        if (paidOrder) {
            actions.add("REFUND_ORDER");
        }
        if (e.order() != null || e.request() != null) {
            actions.add("EXPLAIN_BILLING");
        }
        if (e.order() == null && e.request() == null) {
            actions.add("REQUEST_MORE_INFO");
        }
        if (actions.isEmpty()) {
            actions.add("EXPLAIN_BILLING");
        }
        return new ArrayList<>(actions);
    }

    static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }
}
