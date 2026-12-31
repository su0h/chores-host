package com.su0h.Chores.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Service
public class JwtService {
    private final AuthProperties authProperties;
    private final JwtEncoder jwtEncoder;
    private final JwtDecoder jwtDecoder;

    public JwtService(AuthProperties authProperties) {
        this.authProperties = authProperties;
        byte[] keyBytes = authProperties.getJwt().getSecret().trim().getBytes(StandardCharsets.UTF_8);
        SecretKey secretKey = new SecretKeySpec(keyBytes, "HmacSHA256");

        this.jwtEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(secretKey));

        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(secretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();

        String expectedIssuer = authProperties.getJwt().getIssuer();
        String expectedAudience = authProperties.getJwt().getAudience();

        OAuth2TokenValidator<Jwt> timestampValidator = new JwtTimestampValidator(Duration.ofSeconds(30));
        OAuth2TokenValidator<Jwt> issuerValidator = new JwtIssuerValidator(expectedIssuer);
        OAuth2TokenValidator<Jwt> audienceValidator = token -> {
            List<String> audiences = token.getAudience();
            if (audiences != null && audiences.contains(expectedAudience)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Token audience is invalid", null)
            );
        };

        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                timestampValidator,
                issuerValidator,
                audienceValidator
        ));
        this.jwtDecoder = decoder;
    }

    public JwtDecoder getJwtDecoder() {
        return jwtDecoder;
    }

    public MintedToken mintAccessToken(AuthenticatedIdentity identity) {
        Instant now = Instant.now();
        long ttlSeconds = authProperties.getJwt().getAccessTtlMinutes() * 60L;
        Instant expiresAt = now.plusSeconds(ttlSeconds);

        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(authProperties.getJwt().getIssuer())
                .audience(List.of(authProperties.getJwt().getAudience()))
                .subject(identity.subject())
                .issuedAt(now)
                .notBefore(now)
                .expiresAt(expiresAt)
                .claim("username", identity.username())
                .claim("auth_method", identity.authMethod())
                .claim("roles", identity.roles())
                .build();

        String tokenValue = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new MintedToken(tokenValue, ttlSeconds);
    }

    public record MintedToken(String token, long expiresInSeconds) {}
}
