package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.port.ReconciliationSink;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.stereotype.Service;

/** Reconciliation-owned adapter for {@link ReconciliationSink}. */
@Service
public class ReconciliationSinkImpl implements ReconciliationSink {

    private final ReconciliationMapper reconciliationMapper;

    public ReconciliationSinkImpl(ReconciliationMapper reconciliationMapper) {
        this.reconciliationMapper = reconciliationMapper;
    }

    @Override
    public long ensureRun(String kind, LocalDate bizDate, Instant now) {
        reconciliationMapper.ensureRun(kind, bizDate, "COMPLETED", now);
        Long runId = reconciliationMapper.selectRunId(kind, bizDate);
        if (runId == null) {
            throw new IllegalStateException("reconciliation run missing after ensureRun");
        }
        return runId;
    }

    @Override
    public int countOpenItems(long runId, String orderNo, String type) {
        return reconciliationMapper.countOpenItem(runId, orderNo, type);
    }

    @Override
    public int countByDedupe(long runId, String dedupeKey) {
        return reconciliationMapper.countItemByDedupe(runId, dedupeKey);
    }

    @Override
    public void insertItem(NewReconItem item) {
        reconciliationMapper.insertItem(
                item.runId(),
                item.kind(),
                item.requestId(),
                item.orderNo(),
                item.localMicros(),
                item.externalMicros(),
                item.diffMicros(),
                item.type(),
                item.status(),
                item.note(),
                item.now(),
                item.dedupeKey());
    }
}
