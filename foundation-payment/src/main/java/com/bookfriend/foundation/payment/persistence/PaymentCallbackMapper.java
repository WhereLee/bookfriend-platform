package com.bookfriend.foundation.payment.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PaymentCallbackMapper {

    @Insert("""
            INSERT IGNORE INTO pay_callbacks
                (payment_no, external_txn_id, payload_sha256, signature, received_at, applied)
            VALUES
                (#{paymentNo}, #{externalTxnId}, #{payloadSha256}, #{signature}, #{receivedAt}, #{applied})
            """)
    int insertIgnore(@Param("paymentNo") String paymentNo,
                     @Param("externalTxnId") String externalTxnId,
                     @Param("payloadSha256") String payloadSha256,
                     @Param("signature") String signature,
                     @Param("receivedAt") LocalDateTime receivedAt,
                     @Param("applied") boolean applied);

    @Update("""
            UPDATE pay_callbacks
            SET applied = TRUE
            WHERE external_txn_id = #{externalTxnId} AND payload_sha256 = #{payloadSha256}
            """)
    int markApplied(@Param("externalTxnId") String externalTxnId,
                    @Param("payloadSha256") String payloadSha256);
}
