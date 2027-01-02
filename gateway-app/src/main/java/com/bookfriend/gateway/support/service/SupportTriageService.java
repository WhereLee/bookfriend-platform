package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Deterministic triage for new tickets: priority, tags, the rule that fired, and a duplicate hint.
 * No model is involved; every output is explainable ({@code triageRule}) and can be overwritten by
 * ops later (which flips {@code prioritySource} to OPS and writes an audit row).
 */
@Service
public class SupportTriageService {

    private static final Duration DUPLICATE_WINDOW = Duration.ofHours(24);
    private static final double SUBJECT_SIMILARITY_THRESHOLD = 0.6;
    private static final int MAX_TAGS = 6;

    public TriageResult triage(
            String category,
            String subject,
            String description,
            String requestId,
            String orderNo,
            List<SupportTicketRow> candidates24h,
            Instant now) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        if (orderNo != null) {
            tags.add("ORDER_DISPUTE");
        }
        if (requestId != null) {
            tags.add("REQUEST_DISPUTE");
        }
        String text = (subject == null ? "" : subject) + " " + (description == null ? "" : description);
        if (containsAny(text, "退款", "退费", "退钱")) {
            tags.add("REFUND_REQUEST");
        }
        if (containsAny(text, "重复", "两次", "扣了两次", "多扣")) {
            tags.add("CHARGED_TWICE");
        }
        if (containsAny(text, "续费", "自动续费")) {
            tags.add("RENEWAL");
        }
        if (containsAny(text, "取消")) {
            tags.add("CANCELLATION");
        }
        if (containsAny(text, "密码", "登录", "登不上", "验证码")) {
            tags.add("ACCOUNT_ACCESS");
        }
        List<String> tagList = new ArrayList<>(tags);
        if (tagList.size() > MAX_TAGS) {
            tagList = tagList.subList(0, MAX_TAGS);
        }

        String priority;
        String rule;
        if (orderNo != null) {
            priority = "P1";
            rule = "PINNED_ORDER";
        } else if ("BILLING".equals(category)) {
            priority = "P1";
            rule = "CATEGORY_BILLING";
        } else if (requestId != null) {
            priority = "P1";
            rule = "PINNED_REQUEST";
        } else if ("USAGE".equals(category)) {
            priority = "P2";
            rule = "CATEGORY_USAGE";
        } else if ("ACCOUNT".equals(category)) {
            priority = "P2";
            rule = "CATEGORY_ACCOUNT";
        } else {
            priority = "P3";
            rule = "CATEGORY_OTHER";
        }

        String duplicateOf = findDuplicate(category, subject, description, requestId, orderNo, candidates24h, now);
        return new TriageResult(priority, "RULE", String.join(",", tagList), rule, duplicateOf);
    }

    /**
     * SUP-23: candidates come from the dedicated 24h window query (limit 200), and the textual
     * comparison uses title + description so reworded titles about the same issue still match.
     */
    private static String findDuplicate(
            String category,
            String subject,
            String description,
            String requestId,
            String orderNo,
            List<SupportTicketRow> candidates,
            Instant now) {
        if (candidates == null) {
            return null;
        }
        String text = (subject == null ? "" : subject) + " " + (description == null ? "" : description);
        for (SupportTicketRow row : candidates) {
            if (row.getCreatedAt() == null || row.getCreatedAt().isBefore(now.minus(DUPLICATE_WINDOW))) {
                continue;
            }
            if (!category.equals(row.getCategory())) {
                continue;
            }
            boolean samePin = (requestId != null && requestId.equals(row.getRequestId()))
                    || (orderNo != null && orderNo.equals(row.getOrderNo()));
            String other = (row.getSubject() == null ? "" : row.getSubject()) + " "
                    + (row.getDescription() == null ? "" : row.getDescription());
            if (samePin || similarity(text, other) >= SUBJECT_SIMILARITY_THRESHOLD) {
                return row.getTicketNo();
            }
        }
        return null;
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** Character-bigram Jaccard similarity; language-agnostic and cheap for short subjects. */
    static double similarity(String left, String right) {
        Set<String> a = bigrams(left);
        Set<String> b = bigrams(right);
        if (a.isEmpty() || b.isEmpty()) {
            return 0.0;
        }
        Set<String> intersection = new HashSet<>(a);
        intersection.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (double) intersection.size() / union.size();
    }

    private static Set<String> bigrams(String value) {
        String normalized =
                value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。；：！？、]", "");
        Set<String> grams = new HashSet<>();
        if (normalized.length() < 2) {
            if (!normalized.isEmpty()) {
                grams.add(normalized);
            }
            return grams;
        }
        for (int i = 0; i + 1 < normalized.length(); i++) {
            grams.add(normalized.substring(i, i + 2));
        }
        return grams;
    }

    /** Triage outputs written to the ticket at creation. */
    public record TriageResult(
            String priority, String prioritySource, String tags, String triageRule, String possibleDuplicateOf) {}
}
