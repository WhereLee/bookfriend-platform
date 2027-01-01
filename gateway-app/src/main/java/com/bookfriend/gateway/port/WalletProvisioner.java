package com.bookfriend.gateway.port;

/** Port: creates the two-bucket wallet row for a new account (idempotent). Implemented by wallet. */
public interface WalletProvisioner {

    void openWallet(long userId);
}
