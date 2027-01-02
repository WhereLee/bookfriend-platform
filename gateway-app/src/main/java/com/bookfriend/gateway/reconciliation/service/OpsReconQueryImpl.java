package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsReconQuery;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import com.bookfriend.gateway.reconciliation.model.ReconKindCountRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationRunRow;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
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

    @Override
    public Page<RunView> listRuns(String kind, LocalDate bizDate, Long beforeId, Integer limit) {
        String safeKind = kind == null || kind.isBlank() ? null : ReconciliationService.requireKind(kind);
        int size = ReconciliationService.normalizeLimit(limit);
        List<ReconciliationRunRow> rows = reconciliationMapper.selectRuns(safeKind, bizDate, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        List<ReconciliationRunRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page.stream().map(OpsReconQueryImpl::runView).toList(), next);
    }

    @Override
    public Page<ItemView> listItems(
            String kind,
            String status,
            String type,
            String requestId,
            String orderNo,
            Long runId,
            Long beforeId,
            Integer limit) {
        String safeKind = kind == null || kind.isBlank() ? null : ReconciliationService.requireKind(kind);
        String safeStatus = status == null || status.isBlank() ? null : ReconciliationService.requireStatus(status);
        int size = ReconciliationService.normalizeLimit(limit);
        List<ReconciliationItemRow> rows = reconciliationMapper.selectItems(
                safeKind,
                safeStatus,
                ReconciliationService.blankToNull(type),
                ReconciliationService.blankToNull(requestId),
                ReconciliationService.blankToNull(orderNo),
                runId,
                beforeId,
                size + 1);
        boolean hasMore = rows.size() > size;
        List<ReconciliationItemRow> page = hasMore ? rows.subList(0, size) : rows;
        Long next = hasMore ? page.get(page.size() - 1).getId() : null;
        return new Page<>(page.stream().map(ReconciliationService::itemView).toList(), next);
    }

    @Override
    public ItemView getItem(long itemId) {
        ReconciliationItemRow item = reconciliationMapper.selectItemById(itemId);
        if (item == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "对账差异不存在");
        }
        return ReconciliationService.itemView(item);
    }

    private static RunView runView(ReconciliationRunRow row) {
        return new RunView(
                row.getId(), row.getKind(), row.getBizDate(), row.getStatus(), row.getStartedAt(), row.getFinishedAt());
    }
}
