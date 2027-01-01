package com.bookfriend.gateway.notify.adapter;

import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.port.BillingAlertNotifier;
import org.springframework.stereotype.Service;

/** Notify-owned adapter for {@link BillingAlertNotifier}. */
@Service
public class BillingAlertNotifierImpl implements BillingAlertNotifier {

    private final NotificationService notificationService;

    public BillingAlertNotifierImpl(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @Override
    public void maybeLowBalance(long userId) {
        notificationService.maybeLowBalance(userId);
    }

    @Override
    public void maybeQuotaWarn(long userId) {
        notificationService.maybeQuotaWarn(userId);
    }
}
