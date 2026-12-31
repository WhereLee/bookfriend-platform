package com.bookfriend.gateway.config;

import java.util.Properties;
import net.logstash.logback.argument.StructuredArguments;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Logs {@code slow_sql} warnings (mapperId, elapsedMs, rows) without ever printing SQL parameters. */
@Component
@Intercepts({
    @Signature(
            type = Executor.class,
            method = "query",
            args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
    @Signature(
            type = Executor.class,
            method = "query",
            args = {
                MappedStatement.class,
                Object.class,
                RowBounds.class,
                ResultHandler.class,
                CacheKey.class,
                BoundSql.class
            }),
    @Signature(
            type = Executor.class,
            method = "update",
            args = {MappedStatement.class, Object.class})
})
public class SlowSqlInterceptor implements Interceptor {

    private static final Logger log = LoggerFactory.getLogger(SlowSqlInterceptor.class);

    private final GatewayProperties properties;

    public SlowSqlInterceptor(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        long started = System.nanoTime();
        try {
            return invocation.proceed();
        } finally {
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            if (elapsedMs >= properties.getLog().getSlowSqlMs()) {
                MappedStatement statement = (MappedStatement) invocation.getArgs()[0];
                log.warn(
                        "slow sql",
                        StructuredArguments.kv("event", "slow_sql"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("mapperId", statement.getId()),
                        StructuredArguments.kv("elapsedMs", elapsedMs));
            }
        }
    }

    @Override
    public void setProperties(Properties properties) {
        // no external configuration
    }
}
