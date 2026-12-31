package com.bookfriend.gateway.support.service;

import com.bookfriend.gateway.support.mapper.KbArticleMapper;
import com.bookfriend.gateway.support.mapper.SupportTicketMapper;
import com.bookfriend.gateway.support.model.KbArticleRow;
import com.bookfriend.gateway.support.model.SupportMetricsRow;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Ticket health metrics for the ops console: queue load, first-response / resolution medians,
 * SLA met rates, reopen rate, reader satisfaction and knowledge-base helpfulness. Rates are null
 * when the denominator is zero (no data is not the same as 0%).
 */
@Service
public class SupportMetricsService {

    private final SupportTicketMapper ticketMapper;
    private final KbArticleMapper kbArticleMapper;

    public SupportMetricsService(SupportTicketMapper ticketMapper, KbArticleMapper kbArticleMapper) {
        this.ticketMapper = ticketMapper;
        this.kbArticleMapper = kbArticleMapper;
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
        return new TicketMetrics(
                nz(row == null ? null : row.getOpenCount()),
                nz(row == null ? null : row.getUnclaimedCount()),
                nz(row == null ? null : row.getUnclaimedOverdue()),
                firstResponseMedian,
                resolveMedian,
                rate(row == null ? null : row.getFirstResponseMet(), row == null ? null : row.getRespondedCount()),
                rate(row == null ? null : row.getResolveMet(), row == null ? null : row.getResolvedCount()),
                rate(row == null ? null : row.getReopenedCount(), row == null ? null : row.getResolvedCount()),
                rate(satisfied, satisfied + unsatisfied),
                satisfied + unsatisfied,
                helpful,
                unhelpful,
                rate(helpful, helpful + unhelpful));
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
            Double kbHelpfulRate) {}
}
