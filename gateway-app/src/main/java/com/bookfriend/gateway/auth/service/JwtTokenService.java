package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.Key;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

/** Issues and verifies HS256 access JWTs with {@code kid}-based key rotation. */
@Service
public class JwtTokenService {

    public static final String ISSUER = "bookfriend-gateway";
    private static final String ACCESS_TYPE = "access";
    private static final int MIN_SECRET_BYTES = 32;

    private final AuthProperties properties;
    private final UserMapper userMapper;
    private final Clock clock;
    private final Map<String, SecretKey> keys;
    private final String activeKid;
    private final JwtEncoder encoder;
    private final Map<String, JwtDecoder> decoders = new ConcurrentHashMap<>();

    public JwtTokenService(AuthProperties properties, UserMapper userMapper, Clock clock) {
        this.properties = properties;
        this.userMapper = userMapper;
        this.clock = clock;
        this.keys = parseKeys(properties.getJwt().getSecrets());
        this.activeKid = keys.keySet().iterator().next();
        OctetSequenceKey activeJwk = new OctetSequenceKey.Builder(keys.get(activeKid))
                .keyID(activeKid)
                .algorithm(JWSAlgorithm.HS256)
                .build();
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(activeJwk)));
    }

    public IssuedAccessToken issue(long userId, String email, String role, int tokenVersion) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.getJwt().getAccessTtl());
        String jti = UUID.randomUUID().toString().replace("-", "");
        JwsHeader header =
                JwsHeader.with(MacAlgorithm.HS256).keyId(activeKid).type("JWT").build();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(expiresAt)
                .id(jti)
                .claim("typ", ACCESS_TYPE)
                .claim("email", email)
                .claim("role", role)
                .claim("tv", tokenVersion)
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedAccessToken(
                token, jti, properties.getJwt().getAccessTtl().toSeconds());
    }

    public AuthPrincipal verify(String token) {
        return verify(token, null);
    }

    /**
     * Verifies an access token for a concrete request path. A temporary password issued by ops
     * ({@code must_change_password=1}) only grants access to the change-password / logout / refresh
     * endpoints until the reader replaces it (AUTH-NEW-3 / OPS-6 / D5).
     */
    public AuthPrincipal verify(String token, String requestPath) {
        try {
            SignedJWT parsed = SignedJWT.parse(token);
            String kid = parsed.getHeader().getKeyID();
            SecretKey key = kid == null ? null : keys.get(kid);
            if (key == null) {
                throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
            }
            Jwt jwt = decoderFor(kid, key).decode(token);
            if (!ACCESS_TYPE.equals(jwt.getClaimAsString("typ"))) {
                throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
            }
            long userId = Long.parseLong(jwt.getSubject());
            UserRow user = userMapper.selectById(userId);
            if (user == null) {
                throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
            }
            if (!"ACTIVE".equals(user.getStatus())) {
                throw new ApiException(ErrorCode.TOKEN_REVOKED, "账号已被停用，请重新登录");
            }
            String claimedRole = jwt.getClaimAsString("role");
            if (claimedRole == null || !claimedRole.equals(user.getRole())) {
                throw new ApiException(ErrorCode.TOKEN_REVOKED, "账号权限已变更，请重新登录");
            }
            Object tvClaim = jwt.getClaim("tv");
            int tokenVersion = tvClaim instanceof Number number ? number.intValue() : -1;
            if (tokenVersion != user.getTokenVersion()) {
                throw new ApiException(ErrorCode.TOKEN_REVOKED, "访问令牌已失效，请重新登录");
            }
            if (user.isMustChangePassword()) {
                if (user.getPwdExpiresAt() != null && user.getPwdExpiresAt().isBefore(clock.instant())) {
                    throw new ApiException(ErrorCode.TOKEN_REVOKED, "临时密码已过期，请联系运营重新重置");
                }
                if (!allowedWhilePasswordChange(requestPath)) {
                    throw new ApiException(ErrorCode.PASSWORD_CHANGE_REQUIRED, "请先修改初始密码");
                }
            }
            return new AuthPrincipal(userId, user.getEmail(), user.getRole(), AuthPrincipal.TOKEN_TYPE_JWT, null);
        } catch (ApiException e) {
            throw e;
        } catch (JwtException | java.text.ParseException | IllegalArgumentException e) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
        }
    }

    private static boolean allowedWhilePasswordChange(String requestPath) {
        if (requestPath == null) {
            return true;
        }
        return requestPath.equals("/api/me/password")
                || requestPath.equals("/api/me")
                || requestPath.equals("/api/auth/logout")
                || requestPath.equals("/api/auth/refresh");
    }

    public long accessTtlSeconds() {
        return properties.getJwt().getAccessTtl().toSeconds();
    }

    private JwtDecoder decoderFor(String kid, SecretKey key) {
        return decoders.computeIfAbsent(kid, ignored -> {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                    .macAlgorithm(MacAlgorithm.HS256)
                    .build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
            return decoder;
        });
    }

    private static Map<String, SecretKey> parseKeys(String secrets) {
        Map<String, SecretKey> parsed = new LinkedHashMap<>();
        for (String entry : secrets.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int separator = trimmed.indexOf(':');
            if (separator <= 0 || separator == trimmed.length() - 1) {
                throw new IllegalStateException("bf.gateway.auth.jwt.secrets entry must be kid:base64");
            }
            String kid = trimmed.substring(0, separator).trim();
            byte[] raw =
                    Base64.getDecoder().decode(trimmed.substring(separator + 1).trim());
            if (raw.length < MIN_SECRET_BYTES) {
                throw new IllegalStateException("JWT secret '" + kid + "' must be at least 256 bits");
            }
            Key key = new SecretKeySpec(raw, "HmacSHA256");
            if (parsed.put(kid, (SecretKey) key) != null) {
                throw new IllegalStateException("duplicate JWT key id: " + kid);
            }
        }
        if (parsed.isEmpty()) {
            throw new IllegalStateException("bf.gateway.auth.jwt.secrets must contain at least one key");
        }
        return Map.copyOf(parsed);
    }

    /** Access token with lifetime metadata. */
    public record IssuedAccessToken(String token, String jti, long expiresInSeconds) {}
}
