package com.bookfriend.gateway.payment.mapper;

import com.bookfriend.gateway.payment.model.RefundOrderRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code refund_orders}. */
@Mapper
public interface RefundOrderMapper {

    int insert(RefundOrderRow row);

    RefundOrderRow selectByRefundNo(@Param("refundNo") String refundNo);

    RefundOrderRow selectByRefundNoForUpdate(@Param("refundNo") String refundNo);

    RefundOrderRow selectActiveByOrderNo(@Param("orderNo") String orderNo);

    long sumActiveByOrder(@Param("orderNo") String orderNo);

    /** D3: total amount already refunded successfully (used to compute the remaining refundable). */
    long sumSuccessByOrder(@Param("orderNo") String orderNo);

    int updateChannelRefundNo(@Param("refundNo") String refundNo, @Param("channelRefundNo") String channelRefundNo);

    int markSuccess(
            @Param("refundNo") String refundNo,
            @Param("channelRefundNo") String channelRefundNo,
            @Param("now") Instant now);

    int markFailed(
            @Param("refundNo") String refundNo,
            @Param("channelRefundNo") String channelRefundNo,
            @Param("failReason") String failReason,
            @Param("now") Instant now);

    List<RefundOrderRow> selectApplyingBefore(@Param("createdBefore") Instant createdBefore, @Param("limit") int limit);

    List<RefundOrderRow> selectSuccessBetween(@Param("from") Instant from, @Param("to") Instant to);

    List<RefundOrderRow> selectForOps(
            @Param("orderNo") String orderNo,
            @Param("status") String status,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);

    /** Ops overview: total amount in fen of refunds that reached SUCCESS. */
    long sumSuccessFen();
}
