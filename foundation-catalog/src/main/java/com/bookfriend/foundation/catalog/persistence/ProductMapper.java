package com.bookfriend.foundation.catalog.persistence;

import com.bookfriend.foundation.catalog.domain.Product;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ProductMapper {

    String COLUMNS = """
            id, sku, name, kind, token_amount AS tokenAmount, price_cents AS priceCents,
            status, version, created_at AS createdAt, updated_at AS updatedAt
            """;

    @Insert("""
            INSERT INTO cat_products
                (sku, name, kind, token_amount, price_cents, status, version, created_at, updated_at)
            VALUES
                (#{sku}, #{name}, #{kind}, #{tokenAmount}, #{priceCents}, #{status}, 0, #{now}, #{now})
            """)
    void insert(
            @Param("sku") String sku,
            @Param("name") String name,
            @Param("kind") String kind,
            @Param("tokenAmount") long tokenAmount,
            @Param("priceCents") long priceCents,
            @Param("status") String status,
            @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM cat_products WHERE id = #{id}")
    Product findById(long id);

    @Select("SELECT " + COLUMNS + " FROM cat_products WHERE id = #{id} FOR UPDATE")
    Product lockById(long id);

    @Select("SELECT " + COLUMNS + " FROM cat_products WHERE sku = #{sku}")
    Product findBySku(String sku);

    @Select("SELECT " + COLUMNS + " FROM cat_products WHERE status = 'ACTIVE' ORDER BY price_cents")
    List<Product> listActive();

    @Select("SELECT " + COLUMNS + " FROM cat_products ORDER BY id DESC")
    List<Product> listAll();

    @Update("""
            UPDATE cat_products
            SET name = #{name}, price_cents = #{priceCents}, status = #{status},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id}
            """)
    int update(@Param("id") long id, @Param("name") String name,
               @Param("priceCents") long priceCents, @Param("status") String status,
               @Param("now") LocalDateTime now);
}
