package com.bookfriend.gateway.common.api;

import java.util.List;

/**
 * Port implemented by a feature module (billing) that builds the actionable {@code error.actions}
 * list for a 402 response. Keeps {@code common} a pure leaf package.
 */
public interface ErrorActionProvider {

    List<ErrorAction> insufficientBalanceActionsForCurrentUser();

    List<ErrorAction> insufficientBalanceActions(long userId);
}
