package com.bookfriend.gateway.reconciliation.mapper;

import com.bookfriend.gateway.reconciliation.model.LedgerGroupSumRow;
import com.bookfriend.gateway.reconciliation.model.ReconKindCountRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationRunRow;
import com.bookfriend.gateway.reconciliation.model.SettledRequestCheckRow;
import com.bookfriend.gateway.reconciliation.model.StuckHoldRow;
import com.bookfriend.gateway.reconciliation.model.WalletCheckRow;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for reconciliation runs and diff items (diff rows are append-only, never silent edits). */
@Mapper
public interface ReconciliationMapper {

    int ensureRun(
            @Param("kind") String kind,
            @Param("bizDate") LocalDate bizDate,
            @Param("status") String status,
            @Param("now") Instant now);

    Long selectRunId(@Param("kind") String kind, @Param("bizDate") LocalDate bizDate);

    int updateRunStatus(
            @Param("runId") long runId, @Param("status") String status, @Param("finishedAt") Instant finishedAt);

    List<ReconciliationRunRow> selectRuns(
            @Param("kind") String kind,
            @Param("bizDate") LocalDate bizDate,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);

    int insertItem(
            @Param("runId") long runId,
            @Param("kind") String kind,
            @Param("requestId") String requestId,
            @Param("orderNo") String orderNo,
            @Param("localMicros") long localMicros,
            @Param("externalMicros") long externalMicros,
            @Param("diffMicros") long diffMicros,
            @Param("type") String type,
            @Param("status") String status,
            @Param("note") String note,
            @Param("now") Instant now,
            @Param("dedupeKey") String dedupeKey);

    int countOpenItem(@Param("runId") long runId, @Param("orderNo") String orderNo, @Param("type") String type);

    int countItemByDedupe(@Param("runId") long runId, @Param("dedupeKey") String dedupeKey);

    List<ReconciliationItemRow> selectItems(
            @Param("kind") String kind,
            @Param("status") String status,
            @Param("type") String type,
            @Param("requestId") String requestId,
            @Param("orderNo") String orderNo,
            @Param("runId") Long runId,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);

    ReconciliationItemRow selectItemById(@Param("id") long id);

    int resolveItem(
            @Param("id") long id,
            @Param("status") String status,
            @Param("resolvedBy") long resolvedBy,
            @Param("note") String note,
            @Param("now") Instant now);

    List<SettledRequestCheckRow> selectSettledRequestChecks(@Param("from") Instant from, @Param("to") Instant to);

    List<StuckHoldRow> selectStuckHolds(
            @Param("from") Instant from, @Param("to") Instant to, @Param("asOf") Instant asOf);

    List<WalletCheckRow> selectWalletChecks();

    List<LedgerGroupSumRow> selectUnbalancedGroups();

    /** Ops overview: count of OPEN diff items grouped by kind. */
    List<ReconKindCountRow> countOpenByKind();

    /** Ops overview: creation time of the oldest OPEN diff item, {@code null} when none. */
    Instant oldestOpenCreatedAt();
}
