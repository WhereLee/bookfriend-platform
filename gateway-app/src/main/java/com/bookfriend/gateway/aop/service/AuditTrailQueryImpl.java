package com.bookfriend.gateway.aop.service;

import com.bookfriend.gateway.aop.AuditJsonMasker;
import com.bookfriend.gateway.aop.AuditMapper;
import com.bookfriend.gateway.port.AuditTrailQuery;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Aop-owned adapter for {@link AuditTrailQuery}. */
@Service
public class AuditTrailQueryImpl implements AuditTrailQuery {

    private final AuditMapper auditMapper;

    public AuditTrailQueryImpl(AuditMapper auditMapper) {
        this.auditMapper = auditMapper;
    }

    @Override
    public List<AuditEntry> latestForTarget(String targetType, String targetId, int limit) {
        List<AuditEntry> entries = new ArrayList<>();
        auditMapper
                .selectPage(null, null, targetType, targetId, null, limit)
                .forEach(row -> entries.add(new AuditEntry(
                        row.getId(),
                        row.getActorType(),
                        row.getActorId(),
                        row.getAction(),
                        row.getTargetType(),
                        row.getTargetId(),
                        AuditJsonMasker.mask(row.getAfterJson()),
                        row.getCreatedAt())));
        return entries;
    }
}
