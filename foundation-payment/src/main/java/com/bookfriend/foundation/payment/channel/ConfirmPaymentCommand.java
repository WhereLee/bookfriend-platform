package com.bookfriend.foundation.payment.channel;

public record ConfirmPaymentCommand(String result, String reason) {
}
