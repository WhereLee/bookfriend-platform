package com.bookfriend.foundation.order.persistence;

import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OrderMapper {

    String COLUMNS = """
            id, order_no AS orderNo, user_id AS userId, product_id AS productId,
            product_snapshot_json AS productSnapshotJson, quantity, amount_cents AS amountCents,
            status, idempotency_key AS idempotencyKey, paid_at AS paidAt,
            fulfilled_at AS fulfilledAt, closed_at AS closedAt,
            refunded_at AS refundedAt, version, created_at AS createdAt,
            expires_at AS expiresAt, request_hash AS requestHash
            """;

    @Insert("""
            INSERT INTO ord_orders
                (order_no, user_id, product_id, product_snapshot_json, quantity, amount_cents,
                 status, idempotency_key, request_hash, version, created_at, updated_at, expires_at)
            VALUES
                (#{orderNo}, #{userId}, #{productId}, #{snapshotJson}, #{quantity}, #{amountCents},
                 #{status}, #{idempotencyKey}, #{requestHash}, 0, #{now}, #{now}, #{expiresAt})
            """)
    void insert(@Param("orderNo") String orderNo, @Param("userId") long userId,
                @Param("productId") long productId, @Param("snapshotJson") String snapshotJson,
                @Param("quantity") int quantity, @Param("amountCents") long amountCents,
                @Param("status") String status, @Param("idempotencyKey") String idempotencyKey,
                @Param("requestHash") String requestHash,
                @Param("now") LocalDateTime now, @Param("expiresAt") LocalDateTime expiresAt);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Insert("""
            INSERT INTO ord_order_items
                (order_id, product_id, sku, name, token_amount, quantity, unit_price_cents)
            VALUES
                (#{orderId}, #{productId}, #{sku}, #{name}, #{tokenAmount}, #{quantity}, #{unitPriceCents})
            """)
    void insertItem(@Param("orderId") long orderId, @Param("productId") long productId,
                    @Param("sku") String sku, @Param("name") String name,
                    @Param("tokenAmount") long tokenAmount, @Param("quantity") int quantity,
                    @Param("unitPriceCents") long unitPriceCents);

    @Select("SELECT " + COLUMNS + " FROM ord_orders WHERE id = #{id}")
    Order findById(long id);

    @Select("SELECT " + COLUMNS + " FROM ord_orders WHERE id = #{id} FOR UPDATE")
    Order lockById(long id);

    @Select("SELECT " + COLUMNS + " FROM ord_orders WHERE user_id = #{userId} AND idempotency_key = #{key}")
    Order findByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS
            + " FROM ord_orders WHERE user_id = #{userId} AND idempotency_key = #{key} FOR SHARE")
    Order findForShareByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS + " FROM ord_orders WHERE user_id = #{userId} ORDER BY id DESC")
    List<Order> listByUser(long userId);

    @Select("<script>SELECT " + COLUMNS
            + " FROM ord_orders WHERE user_id = #{userId}"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Order> searchByUser(@Param("userId") long userId, @Param("status") String status,
                             @Param("from") LocalDateTime from, @Param("to") LocalDateTime to,
                             @Param("limit") int limit, @Param("offset") long offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ord_orders
            WHERE user_id = #{userId}
            <if test="status != null"> AND status = #{status}</if>
            <if test="from != null"> AND created_at &gt;= #{from}</if>
            <if test="to != null"> AND created_at &lt;= #{to}</if>
            </script>
            """)
    long countByUser(@Param("userId") long userId, @Param("status") String status,
                     @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Select("<script>SELECT " + COLUMNS
            + " FROM ord_orders WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderNo != null'> AND order_no = #{orderNo}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Order> searchAdmin(@Param("userId") Long userId, @Param("orderNo") String orderNo,
                            @Param("status") String status, @Param("from") LocalDateTime from,
                            @Param("to") LocalDateTime to, @Param("limit") int limit,
                            @Param("offset") long offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM ord_orders
            WHERE 1 = 1
            <if test="userId != null"> AND user_id = #{userId}</if>
            <if test="orderNo != null"> AND order_no = #{orderNo}</if>
            <if test="status != null"> AND status = #{status}</if>
            <if test="from != null"> AND created_at &gt;= #{from}</if>
            <if test="to != null"> AND created_at &lt;= #{to}</if>
            </script>
            """)
    long countAdmin(@Param("userId") Long userId, @Param("orderNo") String orderNo,
                    @Param("status") String status, @Param("from") LocalDateTime from,
                    @Param("to") LocalDateTime to);

    @Select("<script>SELECT " + COLUMNS
            + " FROM ord_orders WHERE status = 'PENDING_PAYMENT'"
            + " AND ((expires_at IS NOT NULL AND expires_at &lt;= #{now})"
            + " OR (expires_at IS NULL AND created_at &lt; #{cutoff}))"
            + " ORDER BY id LIMIT #{limit}</script>")
    List<Order> findExpired(@Param("cutoff") LocalDateTime cutoff, @Param("now") LocalDateTime now,
                            @Param("limit") int limit);

    @Select("""
            SELECT id, order_id AS orderId, product_id AS productId, sku, name,
                   token_amount AS tokenAmount, quantity, unit_price_cents AS unitPriceCents
            FROM ord_order_items WHERE order_id = #{orderId} LIMIT 1
            """)
    OrderItem findItem(long orderId);

    @Update("""
            UPDATE ord_orders SET status = 'PAID', paid_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'PENDING_PAYMENT'
            """)
    int markPaid(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ord_orders
            SET status = 'FULFILLED', fulfilled_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'PAID'
            """)
    int markFulfilled(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ord_orders
            SET status = 'REFUNDED', refunded_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('PAID','FULFILLED')
            """)
    int markRefunded(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE ord_orders
            SET status = 'CLOSED', closed_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('CREATED','PENDING_PAYMENT')
            """)
    int close(@Param("id") long id, @Param("now") LocalDateTime now);
}
