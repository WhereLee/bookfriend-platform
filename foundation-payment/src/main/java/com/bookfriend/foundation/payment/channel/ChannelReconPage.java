package com.bookfriend.foundation.payment.channel;

import java.util.List;

public record ChannelReconPage<T>(List<T> items, Long nextAfterId) {
}
