package com.bookfriend.gateway.auth.security;

import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.auth.service.JwtTokenService;
import com.bookfriend.gateway.auth.service.ServiceTokenService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import org.springframework.stereotype.Service;

/** Dispatches a bearer credential to the service-token or JWT verifier. */
@Service
public class BearerAuthenticator {

    private final JwtTokenService jwtTokenService;
    private final ServiceTokenService serviceTokenService;
    private final String serviceTokenPrefix;

    public BearerAuthenticator(
            JwtTokenService jwtTokenService, ServiceTokenService serviceTokenService, AuthProperties properties) {
        this.jwtTokenService = jwtTokenService;
        this.serviceTokenService = serviceTokenService;
        this.serviceTokenPrefix = properties.getServiceToken().getPrefix();
    }

    public AuthPrincipal authenticate(String token, boolean allowServiceToken) {
        return authenticate(token, allowServiceToken, null);
    }

    public AuthPrincipal authenticate(String token, boolean allowServiceToken, String requestPath) {
        if (token.startsWith(serviceTokenPrefix)) {
            if (!allowServiceToken) {
                throw new ApiException(ErrorCode.TOKEN_INVALID, "该接口仅接受访问令牌");
            }
            return serviceTokenService.authenticate(token);
        }
        return jwtTokenService.verify(token, requestPath);
    }
}
