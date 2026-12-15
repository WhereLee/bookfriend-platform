package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.account.domain.User;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

@Service
public class JwtIssuer {

    private final JwtEncoder encoder;
    private final long ttlSeconds;

    public JwtIssuer(JwtEncoder encoder,
                     @Value("${bookfriend.security.access-ttl-seconds:900}") long ttlSeconds) {
        this.encoder = encoder;
        this.ttlSeconds = ttlSeconds;
    }

    public Issued issue(User user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("bookfriend")
                .subject(Long.toString(user.id()))
                .issuedAt(now)
                .expiresAt(now.plus(Duration.ofSeconds(ttlSeconds)))
                .claim("username", user.username())
                .claim("roles", List.of(user.role().name()))
                .claim("must_change_password", user.mustChangePassword())
                .claim("ver", user.tokenVersion())
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new Issued(token, ttlSeconds);
    }

    public record Issued(String token, long expiresInSeconds) {
    }
}
