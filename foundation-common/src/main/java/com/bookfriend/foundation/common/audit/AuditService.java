package com.bookfriend.foundation.common.audit;

import java.time.Clock;
import java.time.LocalDateTime;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class AuditService {

    private final AuditMapper audit;
    private final Clock clock;

    public AuditService(AuditMapper audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    public void append(String actorType, long actorId, String action, String targetType,
                       long targetId, String detailJson) {
        audit.insert(actorType, actorId, action, targetType, targetId, requestId(),
                detailJson, LocalDateTime.now(clock));
    }

    private static String requestId() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            String header = servlet.getRequest().getHeader("X-Request-Id");
            return header == null || header.isBlank() || header.length() > 64 ? null : header;
        }
        return null;
    }
}
