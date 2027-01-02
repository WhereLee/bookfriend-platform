package com.bookfriend.gateway.admin.mapper;

import com.bookfriend.gateway.admin.model.AdminRequestRow;
import com.bookfriend.gateway.admin.model.AdminUserRow;
import com.bookfriend.gateway.admin.model.KindCountRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Read-only aggregate and keyset queries backing the ops console. */
@Mapper
public interface OpsQueryMapper {

    long countUsers();

    long countActiveSubscriptions();

    long sumPaidFen();

    long sumRefundedFen();

    long sumConsumptionMicros(@Param("from") Instant from, @Param("to") Instant to);

    long countRequestsBetween(@Param("from") Instant from, @Param("to") Instant to);

    long countErrorRequestsBetween(@Param("from") Instant from, @Param("to") Instant to);

    List<KindCountRow> countOpenReconByKind();

    /** OPS-32: accounts that are not ACTIVE (disabled/suspended) for the ops overview KPI. */
    long countDisabledUsers();

    /** OPS-32: creation time of the oldest still-OPEN reconciliation item, null when none. */
    java.time.Instant oldestOpenReconCreatedAt();

    long countOutboxByStatus(@Param("status") String status);

    List<AdminUserRow> selectUsers(
            @Param("query") String query, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    List<AdminRequestRow> selectRequests(
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("model") String model,
            @Param("requestId") String requestId,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);
}
