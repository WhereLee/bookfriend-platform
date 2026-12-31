package com.bookfriend.gateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Explicit aspect ordering: {@code @AuditLog} (100) outside {@code @Idempotent} (200) outside
 * {@code @Transactional} (300) outside {@code @WalletMutation} (400); CGLIB proxies everywhere.
 */
@Configuration
@EnableAspectJAutoProxy(proxyTargetClass = true)
@EnableTransactionManagement(order = 300)
public class AopConfig {}
