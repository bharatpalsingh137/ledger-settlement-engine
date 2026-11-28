package com.example.ledger.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenProviderTest {

    private static final String SECRET = "unit-test-secret-unit-test-secret-0123456789";

    private final JwtTokenProvider provider = new JwtTokenProvider(SECRET, 60_000);

    @Test
    void generatesAndParsesAValidToken() {
        String token = provider.generateToken("alice", List.of("ROLE_USER", "ROLE_AUDITOR"));

        assertThat(provider.validateToken(token)).isTrue();
        assertThat(provider.getUsername(token)).isEqualTo("alice");
        assertThat(provider.getRoles(token)).containsExactly("ROLE_USER", "ROLE_AUDITOR");
        assertThat(provider.getExpirationSeconds()).isEqualTo(60);
    }

    @Test
    void rejectsExpiredToken() {
        JwtTokenProvider expiring = new JwtTokenProvider(SECRET, -1_000);
        String token = expiring.generateToken("alice", List.of("ROLE_USER"));

        assertThat(expiring.validateToken(token)).isFalse();
        assertThat(provider.validateToken(token)).isFalse();
    }

    @Test
    void rejectsMalformedTokens() {
        assertThat(provider.validateToken("not-a-jwt")).isFalse();
        assertThat(provider.validateToken("a.b.c")).isFalse();
        assertThat(provider.validateToken("")).isFalse();
        assertThat(provider.validateToken("   ")).isFalse();
        assertThat(provider.validateToken(null)).isFalse();
    }

    @Test
    void rejectsTokenSignedWithADifferentSecret() {
        JwtTokenProvider other = new JwtTokenProvider("another-secret-another-secret-another-secret-99", 60_000);
        String forged = other.generateToken("alice", List.of("ROLE_ADMIN"));

        assertThat(provider.validateToken(forged)).isFalse();
    }

    @Test
    void rejectsTamperedPayload() {
        String token = provider.generateToken("alice", List.of("ROLE_USER"));
        String[] parts = token.split("\\.");
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"sub\":\"alice\",\"roles\":[\"ROLE_ADMIN\"],\"exp\":9999999999}".getBytes(StandardCharsets.UTF_8));
        String tampered = parts[0] + "." + forgedPayload + "." + parts[2];

        assertThat(provider.validateToken(tampered)).isFalse();
    }

    @Test
    void rejectsUnsignedToken() {
        String unsigned = Jwts.builder().subject("alice").claim("roles", List.of("ROLE_ADMIN"))
                .expiration(new Date(System.currentTimeMillis() + 60_000)).compact();

        assertThat(provider.validateToken(unsigned)).isFalse();
    }

    @Test
    void rejectsTokenSignedWithADifferentAlgorithmKeyLength() {
        SecretKey otherKey = Keys.hmacShaKeyFor("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz".getBytes(StandardCharsets.UTF_8));
        String token = Jwts.builder().subject("alice").expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(otherKey).compact();

        assertThat(provider.validateToken(token)).isFalse();
    }

    @Test
    void refusesWeakSecrets() {
        assertThatThrownBy(() -> new JwtTokenProvider("too-short", 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtTokenProvider(null, 1000))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
