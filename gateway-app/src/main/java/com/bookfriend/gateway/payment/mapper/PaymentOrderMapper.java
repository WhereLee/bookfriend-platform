package com.bookfriend.gateway.payment.mapper;

import com.bookfriend.gateway.payment.model.PaymentOrderRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code payment_orders}; state transitions are guarded conditional UPDATEs. */
@Mapper
public interface PaymentOrderMapper {

    int insert(PaymentOrderRow row);

    PaymentOrderRow selectByOrderNo(@Param("orderNo") String orderNo);

    PaymentOrderRow selectByOrderNoForUpdate(@Param("orderNo") String orderNo);

    PaymentOrderRow selectLatestByIdempotencyKey(
            @Param("userId") long userId, @Param("idempotencyKey") String idempotencyKey);

    int markPaying(
            @Param("orderNo") String orderNo,
            @Param("channelTradeNo") String channelTradeNo,
            @Param("payUrl") String payUrl,
            @Param("now") Instant now);

    int markPaid(
            @Param("orderNo") String orderNo,
            @Param("channelTradeNo") String channelTradeNo,
            @Param("paidAt") Instant paidAt,
            @Param("now") Instant now);

    int markClosed(@Param("orderNo") String orderNo, @Param("now") Instant now);

    int markRefunded(@Param("orderNo") String orderNo, @Param("status") String status, @Param("now") Instant now);

    int closeOpenRenewals(@Param("userId") long userId, @Param("now") Instant now);

    /** Oldest-significant open (CREATED/PAYING, unexpired) RENEWAL order of the reader, if any. */
    PaymentOrderRow selectOpenRenewal(@Param("userId") long userId, @Param("now") Instant now);

    List<PaymentOrderRow> selectCreatedBefore(
            @Param("createdBefore") Instant createdBefore, @Param("now") Instant now, @Param("limit") int limit);

    int closeExpiredCreated(@Param("now") Instant now);

    List<PaymentOrderRow> selectPayingForQuery(
            @Param("now") Instant now, @Param("createdBefore") Instant createdBefore, @Param("limit") int limit);

    List<PaymentOrderRow> selectPayingExpired(@Param("now") Instant now, @Param("limit") int limit);

    List<PaymentOrderRow> selectByUser(@Param("userId") long userId, @Param("limit") int limit);

    List<PaymentOrderRow> selectPaidBetween(@Param("from") Instant from, @Param("to") Instant to);

    List<PaymentOrderRow> selectForOps(
            @Param("status") String status,
            @Param("userId") Long userId,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);

    /** Ops overview: gross paid amount in fen (orders in PAID / PARTIAL_REFUNDED / REFUNDED). */
    long sumPaidFen();
}
