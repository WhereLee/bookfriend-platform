package com.bookfriend.foundation.wallet.persistence;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PayLedgerMapper {

    @Select("SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = #{key}")
    int countByKey(String key);

    @Insert("""
            INSERT INTO wlt_pay_txns
                (txn_no, type, ref_type, ref_id, user_id, idempotency_key, status, created_at)
            VALUES (#{txnNo}, #{type}, #{refType}, #{refId}, #{userId}, #{key}, 'POSTED', #{now})
            """)
    void insertTxn(@Param("txnNo") String txnNo, @Param("type") String type,
                   @Param("refType") String refType, @Param("refId") long refId,
                   @Param("userId") long userId, @Param("key") String key,
                   @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Insert("""
            INSERT INTO wlt_pay_entries (txn_id, account_code, direction, amount_cents)
            VALUES (#{txnId}, #{accountCode}, #{direction}, #{amount})
            """)
    void insertEntry(@Param("txnId") long txnId, @Param("accountCode") String accountCode,
                     @Param("direction") String direction, @Param("amount") long amount);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_cents ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_cents ELSE 0 END), 0)
            FROM wlt_pay_entries
            """)
    long imbalance();
}
