package io.agenthub.runtime.agentscope;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Trace 文本脱敏与按 UTF-8 字节边界安全截断，防止大结果或意外回显的凭据写入持久化层。
 */
final class TraceSanitizer {
    static final int MAX_INPUT_BYTES = 16 * 1024;
    static final int MAX_OUTPUT_BYTES = 32 * 1024;

    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{6,}");
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|passwd|secret|credential)\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern KV_SECRET = Pattern.compile(
            "(?i)(\\b(?:api[_-]?key|access[_-]?token|refresh[_-]?token|password|passwd|secret)\\s*[=:]\\s*)([^\\s,;\"'&}]{4,})");

    record Sanitized(String value, boolean truncated) {}

    private TraceSanitizer() {}

    static Sanitized sanitize(String raw, int maxBytes) {
        if (raw == null || raw.isEmpty()) return new Sanitized(raw == null ? null : "", false);
        String masked = BEARER.matcher(raw).replaceAll("$1***");
        masked = JSON_SECRET.matcher(masked).replaceAll("$1***$3");
        masked = KV_SECRET.matcher(masked).replaceAll("$1***");
        byte[] bytes = masked.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return new Sanitized(masked, false);
        return new Sanitized(truncateUtf8(masked, maxBytes), true);
    }

    private static String truncateUtf8(String text, int maxBytes) {
        int used = 0;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int charCount = Character.charCount(codePoint);
            int utf8Len = utf8Length(codePoint);
            if (used + utf8Len > maxBytes) break;
            used += utf8Len;
            index += charCount;
        }
        return text.substring(0, index);
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) return 1;
        if (codePoint <= 0x7FF) return 2;
        if (codePoint <= 0xFFFF) return 3;
        return 4;
    }
}
