package com.bookfriend.gateway.payment.mapper;

import com.bookfriend.gateway.payment.model.PaymentCallbackRow;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code payment_callbacks} (UNIQUE channel + notify_id is the callback anchor). */
@Mapper
public interface PaymentCallbackMapper {

    int insert(
            @Param("channel") String channel,
            @Param("eventType") String eventType,
            @Param("notifyId") String notifyId,
            @Param("channelTradeNo") String channelTradeNo,
            @Param("signatureValid") boolean signatureValid,
            @Param("payloadHash") String payloadHash,
            @Param("payloadJson") String payloadJson,
            @Param("result") String result,
            @Param("processedAt") Instant processedAt);

    PaymentCallbackRow selectByNotifyId(@Param("channel") String channel, @Param("notifyId") String notifyId);

    /** PAY-10: promotes an earlier rejected row to PROCESSED when a verified callback arrives. */
    int promoteRejected(
            @Param("channel") String channel,
            @Param("notifyId") String notifyId,
            @Param("payloadHash") String payloadHash,
            @Param("payloadJson") String payloadJson,
            @Param("processedAt") Instant processedAt);
}
