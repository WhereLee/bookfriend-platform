package com.bookfriend.gateway.billing.mapper;

import com.bookfriend.gateway.billing.model.SubscriptionRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code subscriptions}. */
@Mapper
public interface SubscriptionMapper {

    int insert(SubscriptionRow row);

    SubscriptionRow selectById(@Param("id") long id);

    SubscriptionRow selectByIdForUpdate(@Param("id") long id);

    SubscriptionRow selectActiveByUserId(@Param("userId") long userId);

    SubscriptionRow selectActiveByUserIdForUpdate(@Param("userId") long userId);

    SubscriptionRow selectLatestByUserId(@Param("userId") long userId);

    SubscriptionRow selectLatestByUserIdForUpdate(@Param("userId") long userId);

    List<SubscriptionRow> selectDueActive(@Param("now") Instant now, @Param("limit") int limit);

    List<SubscriptionRow> selectUpcomingForReminders(
            @Param("now") Instant now, @Param("until") Instant until, @Param("limit") int limit);

    int advancePeriod(
            @Param("id") long id,
            @Param("planId") long planId,
            @Param("periodStart") Instant periodStart,
            @Param("periodEnd") Instant periodEnd,
            @Param("now") Instant now);

    int reactivate(
            @Param("id") long id,
            @Param("planId") long planId,
            @Param("periodStart") Instant periodStart,
            @Param("periodEnd") Instant periodEnd,
            @Param("now") Instant now);

    int requestPlanChange(@Param("id") long id, @Param("planId") long planId, @Param("now") Instant now);

    int clearPlanChange(@Param("id") long id, @Param("now") Instant now);

    int enterGrace(@Param("id") long id, @Param("graceUntil") Instant graceUntil, @Param("now") Instant now);

    int markRenewalFailure(@Param("id") long id, @Param("graceUntil") Instant graceUntil, @Param("now") Instant now);

    int expire(@Param("id") long id, @Param("now") Instant now);

    int cancelAutoRenew(@Param("id") long id, @Param("now") Instant now);

    int bindAutoRenew(@Param("id") long id, @Param("agreementNo") String agreementNo, @Param("now") Instant now);

    int requestCancel(@Param("id") long id, @Param("now") Instant now);

    int markAgreementCancelled(@Param("id") long id, @Param("now") Instant now);

    int markAgreementCancelAttempt(@Param("id") long id, @Param("now") Instant now);

    List<SubscriptionRow> selectPendingAgreementReleases(@Param("limit") int limit);

    /** Active subscriptions currently on this plan (as current or pending plan). */
    long countActiveByPlanId(@Param("planId") long planId);
}
