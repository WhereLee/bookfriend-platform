package com.bookfriend.gateway.billing.mapper;

import com.bookfriend.gateway.billing.model.CreditPackRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code credit_packs}. */
@Mapper
public interface CreditPackMapper {

    int insert(CreditPackRow row);

    CreditPackRow selectByCode(@Param("code") String code);

    CreditPackRow selectById(@Param("id") long id);

    java.util.List<CreditPackRow> selectActiveAll();

    java.util.List<CreditPackRow> selectAll();

    int update(CreditPackRow row);
}
