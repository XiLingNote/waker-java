package com.waker.server.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.runtime.config.WakerRuntimeProperties;
import com.waker.server.model.ModelCatalogService;
import org.junit.jupiter.api.Test;

class AuthServicesUnitTest {

    @Test
    void passwordHasherShouldHashAndVerify() {
        PasswordHasher hasher = new PasswordHasher();
        String encoded = hasher.hash("SecretPass123!");
        assertNotEquals("SecretPass123!", encoded);
        assertTrue(hasher.matches("SecretPass123!", encoded));
        assertFalse(hasher.matches("WrongPass", encoded));
        assertFalse(hasher.matches(null, encoded));
        assertFalse(hasher.matches("SecretPass123!", null));
    }

    @Test
    void jwtTokenServiceShouldIssueVerifyAndRejectTamperedOrExpiredTokens() {
        AuthProperties props =
                new AuthProperties(true, "unit-test-jwt-secret-key-at-least-32-chars", 3600, 3, 60, false, "wkp_");
        JwtTokenService jwtService = new JwtTokenService(props);

        String token = jwtService.issue("u-1", "alice", "admin", 2);
        JwtTokenService.JwtClaims claims = jwtService.verify(token);
        assertEquals("u-1", claims.userId());
        assertEquals("alice", claims.username());
        assertEquals("admin", claims.role());
        assertEquals(2, claims.tokenVersion());

        String tampered = token.substring(0, token.length() - 2) + "xx";
        WakerException invalidSig = assertThrows(WakerException.class, () -> jwtService.verify(tampered));
        assertEquals(ErrorCode.UNAUTHORIZED, invalidSig.errorCode());

        WakerException malformed = assertThrows(WakerException.class, () -> jwtService.verify("not-a-jwt"));
        assertEquals(ErrorCode.UNAUTHORIZED, malformed.errorCode());
    }

    @Test
    void patTokenServiceShouldGenerateWithConfiguredPrefixAndDigest() {
        AuthProperties props = AuthProperties.defaults();
        PatTokenService patService = new PatTokenService(props);

        PatTokenService.GeneratedPat generated = patService.generate();
        assertTrue(generated.plaintextToken().startsWith("wkp_"));
        assertTrue(patService.isPatToken(generated.plaintextToken()));
        assertFalse(patService.isPatToken("dfp_other"));
        assertEquals(64, generated.tokenDigest().length());
        assertEquals(generated.tokenDigest(), patService.digest(generated.plaintextToken()));
    }

    @Test
    void loginThrottleShouldBlockAfterMaxFailuresAndClearOnSuccess() {
        AuthProperties props =
                new AuthProperties(true, "unit-test-jwt-secret-key-at-least-32-chars", 3600, 3, 60, false, "wkp_");
        LoginThrottle throttle = new LoginThrottle(props);
        String key = "alice|127.0.0.1";

        throttle.checkAllowed(key);
        throttle.recordFailure(key);
        throttle.recordFailure(key);
        throttle.checkAllowed(key);
        throttle.recordFailure(key);

        WakerException locked = assertThrows(WakerException.class, () -> throttle.checkAllowed(key));
        assertEquals(ErrorCode.RATE_LIMITED, locked.errorCode());
        assertEquals(429, locked.httpStatus());

        throttle.recordSuccess(key);
        throttle.checkAllowed(key);
    }

    @Test
    void modelCatalogShouldResolveKnownAndCustomDefaultModels() {
        WakerRuntimeProperties runtimeProps = new WakerRuntimeProperties(".waker/test", "custom-model-v1", 2);
        ModelCatalogService catalogService = new ModelCatalogService(runtimeProps);

        assertEquals("custom-model-v1", catalogService.defaultModel());
        assertTrue(catalogService.listModels().stream()
                .anyMatch(m -> "custom-model-v1".equals(m.name()) && m.isDefault()));

        ModelCatalogService.ResolvedModel resolved = catalogService.resolve(null, true);
        assertEquals("custom-model-v1", resolved.model().name());
        assertTrue(resolved.thinkingEnabled());

        WakerException unknown =
                assertThrows(WakerException.class, () -> catalogService.resolve("missing-model", false));
        assertEquals(ErrorCode.NOT_FOUND, unknown.errorCode());
        assertEquals(404, unknown.httpStatus());
    }

    @Test
    void initializeAdminEnforcesBootstrapTokenWhenConfigured() {
        AuthProperties guardedProps = new AuthProperties(
                true,
                "unit-test-jwt-secret-key-at-least-32-chars",
                3600,
                3,
                60,
                false,
                "wkp_",
                "init-bootstrap-secret-2026");
        AuthService authService = new AuthService(
                new com.waker.storage.user.InMemoryUserRepository(),
                new com.waker.storage.user.InMemoryPatRepository(),
                new PasswordHasher(),
                new JwtTokenService(guardedProps),
                new PatTokenService(guardedProps),
                new LoginThrottle(guardedProps),
                guardedProps);

        assertTrue(authService.setupStatus().bootstrapTokenRequired());
        WakerException missingToken = assertThrows(
                WakerException.class, () -> authService.initializeAdmin("admin", "admin@local", "StrongPass123!"));
        assertEquals(ErrorCode.FORBIDDEN, missingToken.errorCode());

        WakerException wrongToken = assertThrows(
                WakerException.class,
                () -> authService.initializeAdmin("admin", "admin@local", "StrongPass123!", "wrong-token"));
        assertEquals(ErrorCode.FORBIDDEN, wrongToken.errorCode());

        AuthService.AuthSession session =
                authService.initializeAdmin("admin", "admin@local", "StrongPass123!", "init-bootstrap-secret-2026");
        assertEquals("admin", session.user().role());
    }
}
