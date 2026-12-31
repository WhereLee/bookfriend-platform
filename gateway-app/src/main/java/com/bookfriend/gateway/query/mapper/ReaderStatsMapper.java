package com.bookfriend.gateway.query.mapper;

import com.bookfriend.gateway.query.model.UsageClientRow;
import com.bookfriend.gateway.query.model.UsageDailyRow;
import com.bookfriend.gateway.query.model.UsageFailedRow;
import com.bookfriend.gateway.query.model.UsageModelRow;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Read-only aggregate queries backing reader subscription and usage summaries. */
@Mapper
public interface ReaderStatsMapper {

    /** Sum of consumption (positive micros) on one wallet bucket account within {@code [from, to)}. */
    long sumConsumption(
            @Param("userId") long userId,
            @Param("accountType") String accountType,
            @Param("from") Instant from,
            @Param("to") Instant to);

    List<UsageModelRow> sumByModel(@Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    List<UsageClientRow> sumByClient(
            @Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    List<UsageDailyRow> sumDaily(
            @Param("userId") long userId,
            @Param("from") Instant from,
            @Param("to") Instant to,
            @Param("offsetMinutes") int offsetMinutes);

    UsageFailedRow failedStats(@Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    long sumCost(@Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);
}
