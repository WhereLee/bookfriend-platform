package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.config.SupportProperties;
import com.bookfriend.gateway.support.mapper.AssistantRunMapper;
import com.bookfriend.gateway.support.mapper.KbArticleMapper;
import com.bookfriend.gateway.support.mapper.KbInteractionMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.AdoptedDraftRow;
import com.bookfriend.gateway.support.model.AssistantStatsRow;
import com.bookfriend.gateway.support.model.KbArticleRow;
import com.bookfriend.gateway.support.model.KbInteractionStatsRow;
import com.bookfriend.gateway.support.model.SupportMetricsRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Ticket health metrics for the ops console: queue load, first-response / resolution medians,
 * SLA met rates, reopen rate, reader satisfaction, knowledge-base helpfulness and deflection,
 * and assistant observability (runs, fallback rate, latency, draft adoption/verbatim/edit rates).
 * Rates are null when the denominator is zero (no data is not the same as 0%).
 */
@Service
public class SupportMetricsService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SupportTicketMapper ticketMapper;
    private final KbArticleMapper kbArticleMapper;
    private final KbInteractionMapper kbInteractionMapper;
    private final AssistantRunMapper assistantRunMapper;
    private final SupportProperties supportProperties;

    public SupportMetricsService(
            SupportTicketMapper ticketMapper,
            KbArticleMapper kbArticleMapper,
            KbInteractionMapper kbInteractionMapper,
            AssistantRunMapper assistantRunMapper,
            SupportProperties supportProperties) {
        this.ticketMapper = ticketMapper;
        this.kbArticleMapper = kbArticleMapper;
        this.kbInteractionMapper = kbInteractionMapper;
        this.assistantRunMapper = assistantRunMapper;
        this.supportProperties = supportProperties;
    }

    public TicketMetrics metrics() {
        SupportMetricsRow row = ticketMapper.selectMetrics();
        Double firstResponseMedian = medianMinutes(ticketMapper.selectFirstResponseSeconds());
        Double resolveMedian = medianMinutes(ticketMapper.selectResolveSeconds());
        int helpful = 0;
        int unhelpful = 0;
        for (KbArticleRow article : kbArticleMapper.listAll()) {
            helpful += article.getHelpfulCount() == null ? 0 : article.getHelpfulCount();
            unhelpful += article.getUnhelpfulCount() == null ? 0 : article.getUnhelpfulCount();
        }
        int satisfied = nz(row == null ? null : row.getSatisfiedCount());
        int unsatisfied = nz(row == null ? null : row.getUnsatisfiedCount());
        KbInteractionStatsRow kbStats =
                kbInteractionMapper.selectStats(supportProperties.getKbDeflectionWindowMinutes());
        int kbSearchCount = kbStats == null ? 0 : nz(kbStats.getSearchCount());
        int kbHelpfulFeedbackCount = kbStats == null ? 0 : nz(kbStats.getHelpfulCount());
        int kbDeflectedCount = kbStats == null ? 0 : nz(kbStats.getDeflectedCount());
        return new TicketMetrics(
                nz(row == null ? null : row.getOpenCount()),
                nz(row == null ? null : row.getUnclaimedCount()),
                nz(row == null ? null : row.getUnclaimedOverdue()),
                firstResponseMedian,
                resolveMedian,
                rate(row == null ? null : row.getFirstResponseMet(), row == null ? null : row.getRespondedCount()),
                rate(row == null ? null : row.getResolveMet(), row == null ? null : row.getResolvedCount()),
                rate(row == null ? null : row.getReopenedCount(), row == null ? null : row.getEverResolvedCount()),
                rate(satisfied, satisfied + unsatisfied),
                satisfied + unsatisfied,
                helpful,
                unhelpful,
                rate(helpful, helpful + unhelpful),
                kbSearchCount,
                kbHelpfulFeedbackCount,
                kbDeflectedCount,
                rate(kbDeflectedCount, kbHelpfulFeedbackCount),
                assistantMetrics());
    }

    private AssistantMetrics assistantMetrics() {
        AssistantStatsRow stats = assistantRunMapper.selectStats();
        int runs = stats == null ? 0 : nz(stats.getTotalRuns());
        int draftRuns = stats == null ? 0 : nz(stats.getDraftRuns());
        int okRuns = stats == null ? 0 : nz(stats.getOkRuns());
        int fallbackRuns = stats == null ? 0 : nz(stats.getFallbackRuns());
        double avgLatency = stats == null || stats.getAvgLatencyMs() == null ? 0d : stats.getAvgLatencyMs();
        int adopted = 0;
        int verbatim = 0;
        int edited = 0;
        List<AdoptedDraftRow> drafts = assistantRunMapper.listAdoptedDrafts();
        if (drafts != null) {
            for (AdoptedDraftRow draft : drafts) {
                adopted++;
                String text = draftText(draft.getOutputJson());
                String body = draft.getBody() == null ? "" : draft.getBody().strip();
                if (!text.isEmpty() && text.strip().equals(body)) {
                    verbatim++;
                } else {
                    edited++;
                }
            }
        }
        return new AssistantMetrics(
                runs,
                draftRuns,
                okRuns,
                fallbackRuns,
                rate(fallbackRuns, runs),
                adopted,
                verbatim,
                edited,
                rate(adopted, draftRuns),
                rate(edited, adopted),
                round1(avgLatency));
    }

    private static String draftText(String outputJson) {
        if (outputJson == null || outputJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = MAPPER.readTree(outputJson);
            return node == null ? "" : node.path("text").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static Double rate(Integer numerator, Integer denominator) {
        int n = nz(numerator);
        int d = nz(denominator);
        if (d == 0) {
            return null;
        }
        return round4((double) n / d);
    }

    private static Double medianMinutes(List<Long> seconds) {
        if (seconds == null || seconds.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>();
        for (Long value : seconds) {
            if (value != null) {
                sorted.add(value);
            }
        }
        if (sorted.isEmpty()) {
            return null;
        }
        Collections.sort(sorted);
        int size = sorted.size();
        double medianSeconds =
                size % 2 == 1 ? sorted.get(size / 2) : (sorted.get(size / 2 - 1) + sorted.get(size / 2)) / 2.0;
        return round4(medianSeconds / 60.0);
    }

    private static double round4(double value) {
        return Math.round(value * 10_000d) / 10_000d;
    }

    private static double round1(double value) {
        return Math.round(value * 10d) / 10d;
    }

    /** Observability for the L2 assistant: status mix, latency and draft adoption quality. */
    public record AssistantMetrics(
            int runs,
            int draftRuns,
            int okRuns,
            int fallbackRuns,
            Double fallbackRate,
            int adoptedDrafts,
            int verbatimAdoptions,
            int editedAdoptions,
            Double adoptionRate,
            Double editRate,
            Double avgLatencyMs) {}

    /** Aggregated support metrics; see field names for definitions. */
    public record TicketMetrics(
            int openCount,
            int unclaimedCount,
            int unclaimedOverdue,
            Double firstResponseMedianMinutes,
            Double resolveMedianMinutes,
            Double firstResponseMetRate,
            Double resolveMetRate,
            Double reopenRate,
            Double satisfactionRate,
            int ratedCount,
            int kbHelpfulCount,
            int kbUnhelpfulCount,
            Double kbHelpfulRate,
            int kbSearchCount,
            int kbHelpfulFeedbackCount,
            int kbDeflectedCount,
            Double kbDeflectionRate,
            AssistantMetrics assistant) {}
}
