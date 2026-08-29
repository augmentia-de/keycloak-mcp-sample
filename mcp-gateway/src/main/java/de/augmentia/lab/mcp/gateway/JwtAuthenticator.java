package de.augmentia.lab.mcp.gateway;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.jose4j.jwa.AlgorithmConstraints;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.jwt.consumer.JwtConsumer;
import org.jose4j.jwt.consumer.JwtConsumerBuilder;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validates OAuth2 Bearer tokens (JWT) against the Keycloak {@code lab} realm
 * using the realm's JWKS endpoint, and extracts the {@code roles} claim.
 *
 * The gateway runs its own Vert.x HTTP server outside the Quarkus OIDC filter
 * chain, so the JWT is verified here instead of relying on SecurityIdentity.
 */
@ApplicationScoped
public class JwtAuthenticator {

    private static final Logger log = Logger.getLogger(JwtAuthenticator.class);

    private static final String BEARER_PREFIX = "Bearer ";

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile String issuer = "";
    private volatile String jwksUri = "";
    private volatile String expectedAudience = null;

    private final Map<String, JsonWebKey> cachedKeys = new ConcurrentHashMap<>();

    @PostConstruct
    void init() {
        String keycloakUrl = System.getenv().getOrDefault("KEYCLOAK_URL", "http://localhost:8180");
        this.issuer = keycloakUrl + "/realms/lab";
        this.jwksUri = System.getenv().getOrDefault(
                "KEYCLOAK_JWKS_URL", issuer + "/protocol/openid-connect/certs");

        String aud = System.getenv().getOrDefault("QUARKUS_OIDC_TOKEN_AUDIENCE", null);
        if (aud != null && !aud.isBlank()) {
            this.expectedAudience = aud;
        }

        // Piggy-back on the same config keys as quarkus-oidc so one env block covers both.
        String oidcAuthServer = System.getenv().getOrDefault("QUARKUS_OIDC_AUTH_SERVER_URL", null);
        if (oidcAuthServer != null && !oidcAuthServer.isBlank()) {
            this.issuer = oidcAuthServer;
        }
        if (System.getenv("KEYCLOAK_JWKS_URL") == null && oidcAuthServer != null) {
            this.jwksUri = oidcAuthServer + "/protocol/openid-connect/certs";
        }

        log.infof("JwtAuthenticator initialized: issuer='%s', jwksUri='%s', audience='%s'",
                issuer, jwksUri, expectedAudience == null ? "none" : expectedAudience);
    }

    /**
     * Validates the {@code Authorization: Bearer <token>} header and returns the
     * token's {@code roles} claim. Returns {@link Optional#empty()} when the
     * header is missing, malformed, or the token fails validation.
     */
    public Optional<Set<String>> authenticate(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return Optional.empty();
        }

        String token = extractBearerToken(authorizationHeader);
        if (token == null) {
            return Optional.empty();
        }

        try {
            String kid = extractKeyId(token);
            JsonWebKey key = findSigningKey(kid);
            if (key == null) {
                log.warnf("No matching signing key found for kid=%s", kid);
                return Optional.empty();
            }

            JwtConsumerBuilder builder = new JwtConsumerBuilder()
                    .setRequireExpirationTime()
                    .setRequireSubject()
                    .setVerificationKey(key.getPublicKey())
                    .setJwsAlgorithmConstraints(new AlgorithmConstraints(
                            AlgorithmConstraints.ConstraintType.WHITELIST,
                            AlgorithmIdentifiers.RSA_USING_SHA256,
                            AlgorithmIdentifiers.RSA_USING_SHA384,
                            AlgorithmIdentifiers.RSA_USING_SHA512))
                    .setAllowedClockSkewInSeconds(30);

            if (expectedAudience != null) {
                builder.setExpectedAudience(expectedAudience);
            } else {
                builder.setSkipDefaultAudienceValidation();
            }
            if (issuer != null && !issuer.isBlank()) {
                builder.setExpectedIssuer(issuer);
            }

            JwtClaims claims = builder.build().processToClaims(token);

            Set<String> roles = extractRoles(claims);
            log.debugf("Authenticated subject='%s' with roles=%s", claims.getSubject(), roles);
            return Optional.of(roles);
        } catch (InvalidJwtException e) {
            log.debugf("JWT rejected: %s", e.getErrorDetails());
            return Optional.empty();
        } catch (Exception e) {
            log.warnf("JWT validation error: %s", e.getMessage());
            return Optional.empty();
        }
    }

    private String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            String token = authorizationHeader.substring(BEARER_PREFIX.length()).trim();
            return token.isEmpty() ? null : token;
        }
        log.debug("Authorization header is not a Bearer token");
        return null;
    }

    private String extractKeyId(String token) throws Exception {
        String headerSegment = token.substring(0, token.indexOf('.'));
        byte[] headerBytes = Base64.getUrlDecoder().decode(headerSegment);
        String header = new String(headerBytes, StandardCharsets.UTF_8);
        int kidIndex = header.indexOf("\"kid\"");
        if (kidIndex < 0) return null;
        int colonIndex = header.indexOf(':', kidIndex);
        int valueStart = header.indexOf('"', colonIndex + 1);
        if (valueStart < 0) return null;
        int valueEnd = header.indexOf('"', valueStart + 1);
        if (valueEnd < 0) return null;
        return header.substring(valueStart + 1, valueEnd);
    }

    private JsonWebKey findSigningKey(String kid) {
        JsonWebKey key = kid == null ? firstCachedKey() : cachedKeys.get(kid);
        if (key != null) {
            return key;
        }
        refreshKeys();
        return kid == null ? firstCachedKey() : cachedKeys.get(kid);
    }

    private JsonWebKey firstCachedKey() {
        return cachedKeys.values().stream().findFirst().orElse(null);
    }

    private synchronized void refreshKeys() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(jwksUri))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warnf("Failed to fetch JWKS from %s: HTTP %d", jwksUri, response.statusCode());
                return;
            }

            JsonWebKeySet jwkSet = new JsonWebKeySet(response.body());
            Map<String, JsonWebKey> keysByKid = new HashMap<>();
            for (JsonWebKey jwk : jwkSet.getJsonWebKeys()) {
                if (jwk.getPublicKey() != null) {
                    keysByKid.put(jwk.getKeyId(), jwk);
                }
            }

            if (keysByKid.isEmpty()) {
                log.warnf("JWKS from %s contains no usable public keys", jwksUri);
                return;
            }

            cachedKeys.clear();
            cachedKeys.putAll(keysByKid);
            log.infof("Loaded %d signing keys from JWKS %s", keysByKid.size(), jwksUri);
        } catch (Exception e) {
            log.warnf("Failed to load JWKS from %s: %s", jwksUri, e.getMessage());
        }
    }

    private Set<String> extractRoles(JwtClaims claims) {
        Set<String> roles = new HashSet<>();

        addRoles(roles, claims.getClaimValue("roles"));

        if (roles.isEmpty()) {
            Object realmAccess = claims.getClaimValue("realm_access");
            if (realmAccess instanceof Map<?, ?> map) {
                addRoles(roles, map.get("roles"));
            }
        }

        return roles;
    }

    private void addRoles(Set<String> roles, Object claimValue) {
        if (claimValue instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    roles.add(item.toString());
                }
            }
        } else if (claimValue instanceof String value) {
            if (!value.isBlank()) {
                roles.add(value);
            }
        }
    }
}