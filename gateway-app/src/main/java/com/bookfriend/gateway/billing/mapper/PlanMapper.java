package com.bookfriend.gateway.billing.mapper;

import com.bookfriend.gateway.billing.model.PlanRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code plans}. */
@Mapper
public interface PlanMapper {

    int insert(PlanRow row);

    PlanRow selectByCode(@Param("code") String code);

    PlanRow selectById(@Param("id") long id);

    java.util.List<PlanRow> selectActiveAll();

    java.util.List<PlanRow> selectAll();

    int update(PlanRow row);
}
