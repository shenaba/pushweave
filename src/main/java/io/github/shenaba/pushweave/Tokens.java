package io.github.shenaba.pushweave;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.server.ResponseStatusException;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.charset.StandardCharsets.UTF_8;

final class Tokens implements Authentication {
    static final int LIFETIME_SECONDS = 3600;
    private static final String ISSUER = "pushweave";
    private final Directory directory;
    private final byte[] adminKey;
    private final JwtEncoder encoder;
    private final NimbusJwtDecoder decoder;

    Tokens(Settings settings, Directory directory) {
        this.directory = directory;
        if (settings.adminKey().isBlank() || settings.adminKey().length() < 32) {
            throw new IllegalStateException("Set PUSHWEAVE_ADMIN_KEY to a random key of at least 32 characters");
        }
        adminKey = settings.adminKey().getBytes(UTF_8);
        byte[] secret;
        if (!settings.redis() && settings.jwtSecret().isEmpty()) {
            secret = new byte[32];
            new SecureRandom().nextBytes(secret);
        } else {
            if (settings.jwtSecret().isBlank() || settings.jwtSecret().length() < 32
                    || settings.jwtSecret().equals(settings.adminKey())) {
                throw new IllegalStateException("Set a separate PUSHWEAVE_JWT_SECRET of at least 32 characters");
            }
            secret = settings.jwtSecret().getBytes(UTF_8);
        }
        var key = new SecretKeySpec(secret, "HmacSHA256");
        encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
    }

    @Override
    public void requireAdmin(String header) {
        if (!MessageDigest.isEqual(adminKey, bearer(header).getBytes(UTF_8))) {
            throw unauthorized();
        }
    }

    @Override
    public Grant issue(String user) {
        if (!directory.contains(user)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown user");
        }
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(ISSUER).subject(user)
                .issuedAt(now).expiresAt(now.plusSeconds(LIFETIME_SECONDS)).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        return new Grant(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), LIFETIME_SECONDS);
    }

    @Override
    public Identity authenticate(String header) {
        try {
            Jwt jwt = decoder.decode(bearer(header));
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())
                    || !directory.contains(jwt.getSubject())) {
                throw unauthorized();
            }
            return new Identity(jwt.getSubject(), jwt.getExpiresAt());
        } catch (JwtException | IllegalArgumentException invalid) {
            throw unauthorized();
        }
    }

    private static String bearer(String header) {
        if (header == null || !header.startsWith("Bearer ") || header.length() == 7) {
            throw unauthorized();
        }
        return header.substring(7);
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or missing bearer token");
    }
}
