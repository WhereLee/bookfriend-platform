package com.bookfriend.foundation.core.usage;

import com.bookfriend.foundation.core.auth.CurrentUser;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsageSummary;
import com.bookfriend.foundation.quota.service.QuotaQueryService;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class UsageController {

    private final QuotaQueryService queries;

    public UsageController(QuotaQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/usage")
    public UsagePageView usage(Authentication authentication,
                               @RequestParam(required = false) String status,
                               @RequestParam(required = false) String from,
                               @RequestParam(required = false) String to,
                               @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "20") int size) {
        Long userId = CurrentUser.id(authentication);
        return UsagePageView.from(queries.search(userId, status, parseTime(from), parseTime(to),
                page, size));
    }

    @GetMapping("/admin/usage")
    public UsagePageView adminUsage(@RequestParam(required = false) Long userId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(required = false) String from,
                                    @RequestParam(required = false) String to,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        return UsagePageView.from(queries.search(userId, status, parseTime(from), parseTime(to),
                page, size));
    }

    private static LocalDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim());
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("时间格式需为 ISO-8601 本地时间");
        }
    }

    public record ReservationView(String reservationNo, long userId, String sessionId,
                                  String jobType, long reservedCredits, long actualCredits,
                                  long unbilledCredits, String status, LocalDateTime createdAt,
                                  LocalDateTime settledAt) {
        static ReservationView from(Reservation reservation) {
            return new ReservationView(reservation.reservationNo(), reservation.userId(),
                    reservation.sessionId(), reservation.jobType(), reservation.reservedCredits(),
                    reservation.actualCredits(), reservation.unbilledCredits(), reservation.status(),
                    reservation.createdAt(), reservation.settledAt());
        }
    }

    public record UsagePageView(List<ReservationView> items, int page, int size, long total,
                                int totalPages, boolean hasNext, UsageSummary summary) {
        static UsagePageView from(QuotaQueryService.UsageResult result) {
            return new UsagePageView(result.page().items().stream()
                    .map(ReservationView::from).toList(), result.page().page(),
                    result.page().size(), result.page().total(), result.page().totalPages(),
                    result.page().hasNext(), result.summary());
        }
    }
}
