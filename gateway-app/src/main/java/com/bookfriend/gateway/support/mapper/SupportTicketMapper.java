package com.bookfriend.gateway.support.mapper;

import com.bookfriend.gateway.support.model.SupportMetricsRow;
import com.bookfriend.gateway.support.model.SupportTicketMessageRow;
import com.bookfriend.gateway.support.model.SupportTicketRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for reader dispute tickets and their message threads. */
@Mapper
public interface SupportTicketMapper {

    int insertTicket(SupportTicketRow row);

    int insertMessage(SupportTicketMessageRow row);

    SupportTicketRow selectByTicketNo(@Param("ticketNo") String ticketNo);

    SupportTicketRow selectByTicketNoForUpdate(@Param("ticketNo") String ticketNo);

    List<SupportTicketRow> listByUser(
            @Param("userId") long userId, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    /** SUP-23: duplicate-detection candidates within the 24h window (newest first, hard cap). */
    List<SupportTicketRow> listDuplicateCandidates(
            @Param("userId") long userId,
            @Param("category") String category,
            @Param("since") Instant since,
            @Param("limit") int limit);

    List<SupportTicketRow> listForOps(
            @Param("status") String status, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    List<SupportTicketMessageRow> listMessages(@Param("ticketId") long ticketId);

    int countOpenByUser(@Param("userId") long userId);

    /** Row-locks the reader account so the open-ticket cap cannot be raced by concurrent creates. */
    int lockReader(@Param("userId") long userId);

    int claimOpen(@Param("id") long id, @Param("opsId") long opsId, @Param("now") Instant now);

    int assignOpsIfUnassigned(@Param("id") long id, @Param("opsId") long opsId, @Param("now") Instant now);

    int resolve(
            @Param("id") long id,
            @Param("resolution") String resolution,
            @Param("note") String note,
            @Param("now") Instant now);

    int close(@Param("id") long id, @Param("now") Instant now);

    int reopenResolved(
            @Param("id") long id,
            @Param("status") String status,
            @Param("now") Instant now,
            @Param("resolveDueAt") Instant resolveDueAt);

    /** SUP-10: reopens a recently CLOSED ticket (within the grace window) back into the queue. */
    int reopenClosed(
            @Param("id") long id,
            @Param("status") String status,
            @Param("now") Instant now,
            @Param("resolveDueAt") Instant resolveDueAt,
            @Param("closedAfter") Instant closedAfter);

    /** SUP-10: RESOLVED tickets entering the 24h close-soon window and not reminded yet. */
    List<SupportTicketRow> listCloseSoon(
            @Param("remindBefore") Instant remindBefore,
            @Param("closeCutoff") Instant closeCutoff,
            @Param("limit") int limit);

    int markCloseReminder(@Param("id") long id, @Param("now") Instant now);

    int touch(@Param("id") long id, @Param("now") Instant now);

    int markFirstResponded(@Param("id") long id, @Param("now") Instant now);

    int setRefundNo(
            @Param("id") long id,
            @Param("refundNo") String refundNo,
            @Param("previousRefundNo") String previousRefundNo,
            @Param("now") Instant now);

    List<SupportTicketRow> listFirstResponseOverdue(@Param("now") Instant now, @Param("limit") int limit);

    List<SupportTicketRow> listResolveOverdue(@Param("now") Instant now, @Param("limit") int limit);

    int markFirstResponseBreached(@Param("id") long id, @Param("now") Instant now);

    int markResolveBreached(@Param("id") long id, @Param("now") Instant now);

    int assign(@Param("id") long id, @Param("opsId") long opsId, @Param("now") Instant now);

    int release(@Param("id") long id, @Param("now") Instant now);

    int releaseEscalated(@Param("id") long id, @Param("now") Instant now);

    int updateTriageByOps(
            @Param("id") long id,
            @Param("category") String category,
            @Param("priority") String priority,
            @Param("tags") String tags,
            @Param("resolveDueAt") Instant resolveDueAt,
            @Param("now") Instant now);

    int rate(
            @Param("id") long id,
            @Param("satisfaction") int satisfaction,
            @Param("note") String note,
            @Param("now") Instant now);

    SupportMetricsRow selectMetrics();

    List<Long> selectFirstResponseSeconds();

    List<Long> selectResolveSeconds();

    int closeResolvedBefore(@Param("cutoff") Instant cutoff, @Param("now") Instant now, @Param("limit") int limit);

    int setMessageAssistantRun(@Param("id") long id, @Param("assistantRunId") long assistantRunId);
}
