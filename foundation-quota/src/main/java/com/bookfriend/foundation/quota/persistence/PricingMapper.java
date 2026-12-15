package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.domain.PricingRuleAdmin;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PricingMapper {

    String COLUMNS = """
            id, provider, model, input_credits_per_k AS inputCreditsPerK,
            output_credits_per_k AS outputCreditsPerK,
            reasoning_credits_per_k AS reasoningCreditsPerK,
            cached_credits_per_k AS cachedCreditsPerK
            """;

    String ADMIN_COLUMNS = COLUMNS + """
            , effective_from AS effectiveFrom, active, created_at AS createdAt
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

    @Select("SELECT " + ADMIN_COLUMNS + """
             FROM qt_pricing_rules
            ORDER BY provider, model, effective_from DESC, id DESC
            """)
    List<PricingRuleAdmin> listAll();

    @Select("SELECT " + ADMIN_COLUMNS + " FROM qt_pricing_rules WHERE id = #{id}")
    PricingRuleAdmin findAdminById(long id);

    @Insert("""
            INSERT INTO qt_pricing_rules
                (provider, model, input_credits_per_k, output_credits_per_k,
                 reasoning_credits_per_k, cached_credits_per_k, effective_from, active, created_at)
            VALUES
                (#{provider}, #{model}, #{inputCreditsPerK}, #{outputCreditsPerK},
                 #{reasoningCreditsPerK}, #{cachedCreditsPerK}, #{effectiveFrom}, #{active}, #{now})
            """)
    void insertAdmin(@Param("provider") String provider, @Param("model") String model,
                     @Param("inputCreditsPerK") long inputCreditsPerK,
                     @Param("outputCreditsPerK") long outputCreditsPerK,
                     @Param("reasoningCreditsPerK") long reasoningCreditsPerK,
                     @Param("cachedCreditsPerK") long cachedCreditsPerK,
                     @Param("effectiveFrom") LocalDateTime effectiveFrom,
                     @Param("active") boolean active, @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Update("UPDATE qt_pricing_rules SET active = FALSE WHERE id = #{id} AND active = TRUE")
    int deactivate(long id);
}
