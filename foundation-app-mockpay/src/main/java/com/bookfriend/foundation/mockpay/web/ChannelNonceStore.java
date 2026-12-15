package com.bookfriend.foundation.mockpay.web;

@FunctionalInterface
public interface ChannelNonceStore {

    boolean tryRegister(String nonce);
}
