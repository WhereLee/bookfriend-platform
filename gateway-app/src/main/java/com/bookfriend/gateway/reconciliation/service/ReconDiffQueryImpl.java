package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.port.ReconDiffQuery;
import com.bookfriend.gateway.reconciliation.mapper.ReconciliationMapper;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Reconciliation-owned adapter for {@link ReconDiffQuery}. */
@Service
public class ReconDiffQueryImpl implements ReconDiffQuery {

    private final ReconciliationMapper reconciliationMapper;

    public ReconDiffQueryImpl(ReconciliationMapper reconciliationMapper) {
        this.reconciliationMapper = reconciliationMapper;
    }

    @Override
    public List<ReconDiff> find(String requestId, String orderNo, int limit) {
        List<ReconciliationItemRow> items =
                reconciliationMapper.selectItems(null, null, null, requestId, orderNo, null, null, limit);
        List<ReconDiff> result = new ArrayList<>(items.size());
        for (ReconciliationItemRow item : items) {
            result.add(new ReconDiff(
                    item.getId(),
                    item.getKind(),
                    item.getType(),
                    item.getStatus(),
                    item.getRequestId(),
                    item.getOrderNo(),
                    item.getDiffMicros(),
                    item.getCreatedAt()));
        }
        return result;
    }
}
