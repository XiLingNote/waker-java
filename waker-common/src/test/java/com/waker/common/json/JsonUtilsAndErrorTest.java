package com.waker.common.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonUtilsAndErrorTest {

    record SamplePayload(String id, Instant createdAt) {}

    @Test
    void shouldSerializeAndDeserializeInstantAsIso8601() {
        Instant now = Instant.parse("2026-12-11T06:30:00Z");
        String json = JsonUtils.toJson(new SamplePayload("p-1", now));
        assertTrue(json.contains("2026-12-11T06:30:00Z"));

        SamplePayload parsed = JsonUtils.fromJson(
                "{\"id\":\"p-1\",\"createdAt\":\"2026-12-11T06:30:00Z\",\"extra\":123}", SamplePayload.class);
        assertEquals("p-1", parsed.id());
        assertEquals(now, parsed.createdAt());
    }

    @Test
    void shouldPreserveRetryableAndImmutableDetailsOnWakerException() {
        Map<String, Object> raw = new HashMap<>();
        raw.put("attempt", 1);
        WakerException retryable = new WakerException(ErrorCode.UPSTREAM_LLM_ERROR, "Upstream 502", raw, null);
        raw.put("attempt", 99);

        assertEquals(ErrorCode.UPSTREAM_LLM_ERROR, retryable.errorCode());
        assertEquals("UPSTREAM_LLM_ERROR", retryable.code());
        assertTrue(retryable.retryable());
        assertEquals(502, retryable.httpStatus());
        assertEquals(1, retryable.details().get("attempt"));
        assertThrows(
                UnsupportedOperationException.class, () -> retryable.details().put("k", "v"));

        WakerException nonRetryable = WakerException.invalidArgument("bad input");
        assertFalse(nonRetryable.retryable());
        assertEquals(400, nonRetryable.httpStatus());
    }

    @Test
    void shouldRemainCompatibleWithLegacyStringCodeConstructors() {
        WakerException legacy = new WakerException("EMPLOYEE_NOT_FOUND", "missing employee");
        assertEquals("EMPLOYEE_NOT_FOUND", legacy.code());
        assertEquals(ErrorCode.NOT_FOUND, legacy.errorCode());
        assertEquals(404, legacy.httpStatus());
        assertFalse(legacy.retryable());

        WakerException timeout =
                new WakerException("LLM_CONCURRENCY_TIMEOUT", "timeout", new RuntimeException("cause"));
        assertEquals("LLM_CONCURRENCY_TIMEOUT", timeout.code());
        assertEquals(ErrorCode.UPSTREAM_TIMEOUT, timeout.errorCode());
        assertEquals(504, timeout.httpStatus());
        assertTrue(timeout.retryable());
    }
}
