package com.bookfriend.foundation.payment.channel;

public interface PaymentChannelClient {

    ChannelPayment createPayment(CreatePaymentCommand command);

    ChannelPayment confirmPayment(String channelPaymentNo, ConfirmPaymentCommand command);

    ChannelPayment queryPayment(String channelPaymentNo);

    ChannelPayment queryPaymentByMerchantNo(String merchantPaymentNo);

    ChannelRefund createRefund(CreateRefundCommand command);

    ChannelRefund queryRefund(String channelRefundNo);

    ChannelRefund queryRefundByMerchantNo(String merchantRefundNo);

    ChannelReconPage<ChannelPaymentSnapshot> reconPayments(long updatedAfterMillis, long afterId,
                                                           int limit);

    ChannelReconPage<ChannelRefundSnapshot> reconRefunds(long updatedAfterMillis, long afterId,
                                                         int limit);

    ChannelReconPage<ChannelCallbackDeliverySnapshot> reconCallbacks(long updatedAfterMillis,
                                                                      long afterId, int limit);
}
