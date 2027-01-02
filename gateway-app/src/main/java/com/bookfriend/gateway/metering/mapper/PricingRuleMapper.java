package com.bookfriend.gateway.metering.mapper;

import com.bookfriend.gateway.metering.model.PricingRuleRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** MyBatis mapper for {@code pricing_rules} (append-only price versions). */
@Mapper
public interface PricingRuleMapper {

    int insert(PricingRuleRow row);

    PricingRuleRow selectEffective(@Param("model") String model, @Param("now") Instant now);

    List<PricingRuleRow> selectByModel(@Param("model") String model);

    List<PricingRuleRow> selectAll(@Param("model") String model, @Param("limit") int limit);
}
