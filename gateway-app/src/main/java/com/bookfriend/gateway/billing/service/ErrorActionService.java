package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.common.api.ErrorAction;
import com.bookfriend.gateway.common.api.ErrorActionProvider;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Builds the optional {@code error.actions} list for actionable errors: top-up packs, upgrade
 * plans (excluding the reader's current plan) and the current period reset time.
 */
@Service
public class ErrorActionService implements ErrorActionProvider {

    private final PlanMapper planMapper;
    private final CreditPackMapper creditPackMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final Clock clock;

    public ErrorActionService(
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            SubscriptionMapper subscriptionMapper,
            Clock clock) {
        this.planMapper = planMapper;
        this.creditPackMapper = creditPackMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.clock = clock;
    }

    /** Same as {@link #insufficientBalanceActions(long)} for the authenticated caller, or empty. */
    @Override
    public List<ErrorAction> insufficientBalanceActionsForCurrentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return insufficientBalanceActions(principal.userId());
        }
        return List.of();
    }

    @Override
    public List<ErrorAction> insufficientBalanceActions(long userId) {
        List<ErrorAction> actions = new ArrayList<>();
        List<String> packCodes = creditPackMapper.selectActiveAll().stream()
                .map(CreditPackRow::getCode)
                .toList();
        if (!packCodes.isEmpty()) {
            actions.add(ErrorAction.topUp(packCodes));
        }
        SubscriptionRow active = subscriptionMapper.selectActiveByUserId(userId, clock.instant());
        String currentPlanCode = null;
        if (active != null) {
            PlanRow current = planMapper.selectById(active.getPlanId());
            currentPlanCode = current == null ? null : current.getCode();
        }
        final String exclude = currentPlanCode;
        List<String> planCodes = planMapper.selectActiveAll().stream()
                .map(PlanRow::getCode)
                .filter(code -> !code.equals(exclude))
                .toList();
        if (!planCodes.isEmpty()) {
            actions.add(ErrorAction.upgrade(planCodes));
        }
        if (active != null) {
            actions.add(ErrorAction.waitReset(active.getPeriodEnd()));
        }
        return actions;
    }
}
