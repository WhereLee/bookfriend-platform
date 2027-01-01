package com.bookfriend.gateway.port;

/** Read-only identity lookup for other domains (auth implements); no password/status mutation. */
public interface UserDirectory {

    boolean isOps(long userId);

    /** Email of the account, or {@code null} when it does not exist. */
    String emailOf(long userId);
}
