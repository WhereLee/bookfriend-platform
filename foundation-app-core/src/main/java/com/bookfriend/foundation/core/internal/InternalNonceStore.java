package com.bookfriend.foundation.core.internal;

public interface InternalNonceStore {

    boolean tryRegister(String nonce);
}
