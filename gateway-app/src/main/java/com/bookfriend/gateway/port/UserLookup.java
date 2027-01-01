package com.bookfriend.gateway.port;

/** Minimal read-only user existence check (auth implements). */
public interface UserLookup {

    boolean exists(long userId);
}
