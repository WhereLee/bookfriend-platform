package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsagePage;
import com.bookfriend.foundation.quota.domain.UsageSummary;
import com.bookfriend.foundation.quota.persistence.QuotaMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class QuotaQueryService {

    private static final Set<String> STATUSES = Set.of("RESERVED", "SETTLED", "RELEASED", "EXPIRED");
    private static final int MAX_PAGE_SIZE = 100;

    private final QuotaMapper reservations;

    public QuotaQueryService(QuotaMapper reservations) {
        this.reservations = reservations;
    }

    public UsageResult search(Long userId, String status, LocalDateTime from, LocalDateTime to,
                              int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        String normalizedStatus = normalizeStatus(status);
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("时间范围不合法");
        }
        long total = reservations.countReservations(userId, normalizedStatus, from, to);
        List<Reservation> items = reservations.searchReservations(userId, normalizedStatus, from,
                to, size, (long) page * size);
        UsageSummary summary = reservations.summarizeReservations(userId, normalizedStatus, from, to);
        if (summary == null) {
            summary = new UsageSummary(0, 0, 0, 0);
        }
        return new UsageResult(new UsagePage(items, page, size, total), summary);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase(java.util.Locale.ROOT);
        if (!STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("非法额度状态: " + status);
        }
        return normalized;
    }

    public record UsageResult(UsagePage page, UsageSummary summary) {
    }
}
