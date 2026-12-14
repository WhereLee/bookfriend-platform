package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.PricingRule;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface PricingMapper {

    String COLUMNS = """
            id, provider, model, input_credits_per_k AS inputCreditsPerK,
            output_credits_per_k AS outputCreditsPerK,
            reasoning_credits_per_k AS reasoningCreditsPerK,
            cached_credits_per_k AS cachedCreditsPerK
            """;

    @Select("SELECT " + COLUMNS + """
            FROM qt_pricing_rules
            WHERE active = TRUE AND effective_from <= #{now}
                  AND provider = #{provider} AND model = #{model}
            ORDER BY effective_from DESC, id DESC
            LIMIT 1
            """)
    PricingRule findForModel(@Param("provider") String provider, @Param("model") String model,
                             @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
            FROM qt_pricing_rules
            WHERE active = TRUE AND effective_from <= #{now}
                  AND provider = 'default' AND model = 'default'
            ORDER BY effective_from DESC, id DESC
            LIMIT 1
            """)
    PricingRule findDefault(@Param("now") LocalDateTime now);
}
