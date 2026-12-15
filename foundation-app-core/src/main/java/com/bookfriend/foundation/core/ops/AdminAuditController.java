package com.bookfriend.foundation.core.ops;

import com.bookfriend.foundation.common.audit.AuditMapper;
import com.bookfriend.foundation.common.audit.AuditRecord;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/audit")
public class AdminAuditController {

    private final AuditMapper audit;

    public AdminAuditController(AuditMapper audit) {
        this.audit = audit;
    }

    @GetMapping
    public AuditPageView list(@RequestParam(required = false) String actorType,
                              @RequestParam(required = false) Long actorId,
                              @RequestParam(required = false) String action,
                              @RequestParam(required = false) String targetType,
                              @RequestParam(required = false) Long targetId,
                              @RequestParam(required = false) String from,
                              @RequestParam(required = false) String to,
                              @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "20") int size) {
        if (page < 0) {
            throw new IllegalArgumentException("page 不能小于 0");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("size 需在 1-100 之间");
        }
        LocalDateTime fromTime = parseTime(from);
        LocalDateTime toTime = parseTime(to);
        if (fromTime != null && toTime != null && fromTime.isAfter(toTime)) {
            throw new IllegalArgumentException("时间范围不合法");
        }
        String normalizedActorType = blankToNull(actorType);
        String normalizedAction = blankToNull(action);
        String normalizedTargetType = blankToNull(targetType);
        long total = audit.countSearch(normalizedActorType, actorId, normalizedAction,
                normalizedTargetType, targetId, fromTime, toTime);
        List<AuditRecord> items = audit.search(normalizedActorType, actorId, normalizedAction,
                normalizedTargetType, targetId, fromTime, toTime, size, (long) page * size);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new AuditPageView(items, page, size, total, totalPages,
                (long) (page + 1) * size < total);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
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

    public record AuditPageView(List<AuditRecord> items, int page, int size, long total,
                                int totalPages, boolean hasNext) {
    }
}
