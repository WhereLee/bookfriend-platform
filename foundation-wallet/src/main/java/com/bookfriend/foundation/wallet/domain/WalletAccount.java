package com.bookfriend.foundation.wallet.domain;

public record WalletAccount(long id, long userId, long availableCredits, long frozenCredits, int version) {
}
