package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.security.DevSecrets;






final class InternalSecrets {

    private InternalSecrets() {
    }

    static boolean isDevPlaceholder(String secret) {
        return DevSecrets.isPlaceholder(secret);
    }

    static IllegalStateException prodGuardFailure() {
        return new IllegalStateException(
                "生产环境必须设置 BOOKFRIEND_INTERNAL_AUTH_SECRET，禁止使用空白或开发占位值"
                        + "（dev-secret/change-me/dev-only*）");
    }
}
