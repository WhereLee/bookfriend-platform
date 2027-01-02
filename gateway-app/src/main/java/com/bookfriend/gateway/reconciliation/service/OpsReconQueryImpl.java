package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.port.OpsReconQuery;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import com.bookfriend.gateway.reconciliation.model.ReconKindCountRow;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Reconciliation-owned adapter for {@link OpsReconQuery}. */
@Service
public class OpsReconQueryImpl implements OpsReconQuery {

    private final ReconciliationMapper reconciliationMapper;

    public OpsReconQueryImpl(ReconciliationMapper reconciliationMapper) {
        this.reconciliationMapper = reconciliationMapper;
    }

    @Override
    public Map<String, Long> countOpenByKind() {
        Map<String, Long> result = new LinkedHashMap<>();
        for (ReconKindCountRow row : reconciliationMapper.countOpenByKind()) {
            result.put(row.getKind(), row.getCount());
        }
        return result;
    }

    @Override
    public Instant oldestOpenCreatedAt() {
        return reconciliationMapper.oldestOpenCreatedAt();
    }
}
