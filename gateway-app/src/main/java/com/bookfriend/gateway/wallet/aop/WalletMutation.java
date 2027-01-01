package com.bookfriend.gateway.wallet.aop;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Guards a wallet balance mutation: asserts an active transaction, checks bucket invariants after
 * the method returns and records method latency (order 400, inside the transaction).
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface WalletMutation {}
