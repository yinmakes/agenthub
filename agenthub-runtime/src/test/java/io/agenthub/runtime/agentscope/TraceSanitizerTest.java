package io.agenthub.runtime.agentscope;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TraceSanitizerTest {
    @Test
    void masksSecretsAndBearerTokens() {
        String raw = "{\"authorization\":\"Bearer secret-token-12345\",\"api_key\":\"sk-abcdef\",\"station\":\"ST-001\",\"note\":\"password=supersecret\"}";
        var result = TraceSanitizer.sanitize(raw, 4096);
        assertFalse(result.truncated());
        assertFalse(result.value().contains("secret-token-12345"));
        assertFalse(result.value().contains("sk-abcdef"));
        assertFalse(result.value().contains("supersecret"));
        assertTrue(result.value().contains("ST-001"));
        assertTrue(result.value().contains("\"authorization\":\"***\""));
        assertTrue(TraceSanitizer.sanitize("Header: Bearer secret-token-12345", 4096).value().contains("Bearer ***"));
    }

    @Test
    void truncatesSafelyOnUtf8Boundary() {
        String raw = "中文".repeat(50); // 300 UTF-8 bytes
        var result = TraceSanitizer.sanitize(raw, 20);
        assertTrue(result.truncated());
        assertTrue(result.value().getBytes(StandardCharsets.UTF_8).length <= 20);
        assertEquals("中文中文中文", result.value());
    }
}
