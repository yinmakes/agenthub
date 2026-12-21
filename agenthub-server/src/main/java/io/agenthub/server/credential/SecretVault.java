package io.agenthub.server.credential;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 服务端加密凭据存储：使用 AES-256-GCM 加密后持久化到 {@code secrets} 表。
 * 主密钥优先取 {@code agenthub.secret-key}（SHA-256 派生为 32 字节）；
 * 未配置时在 {@code workspace/.secret.key} 自动生成并复用。
 */
@Component
public class SecretVault {
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final String VERSION = "v1";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_SECRET_LENGTH = 2048;

    private final JdbcTemplate jdbc;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    SecretVault(JdbcTemplate jdbc,
                @Value("${agenthub.secret-key:}") String configuredKey,
                @Value("${agenthub.workspace}") String workspace) {
        this.jdbc = jdbc;
        this.key = new SecretKeySpec(loadOrCreateKey(configuredKey, Path.of(workspace)), "AES");
    }

    /** 保存或覆盖加密凭据，并返回脱敏提示（如 {@code ****5cfc}）。 */
    public String put(String id, String plaintext) {
        requireId(id);
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        String stripped = plaintext.strip();
        if (stripped.length() > MAX_SECRET_LENGTH) {
            throw new IllegalArgumentException("API Key 长度不能超过 " + MAX_SECRET_LENGTH + " 个字符");
        }
        String ciphertext = encrypt(stripped);
        String hint = mask(stripped);
        long now = System.currentTimeMillis();
        int updated = jdbc.update(
                "UPDATE secrets SET ciphertext = ?, hint = ?, updated_at = ? WHERE id = ?",
                ciphertext, hint, now, id);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO secrets (id, ciphertext, hint, updated_at) VALUES (?, ?, ?, ?)",
                    id, ciphertext, hint, now);
        }
        return hint;
    }

    public Optional<String> get(String id) {
        requireId(id);
        return jdbc.query("SELECT ciphertext FROM secrets WHERE id = ?",
                (rs, row) -> rs.getString(1), id).stream().findFirst().map(this::decrypt);
    }

    public Optional<String> hint(String id) {
        requireId(id);
        return jdbc.query("SELECT hint FROM secrets WHERE id = ?",
                (rs, row) -> rs.getString(1), id).stream().findFirst();
    }

    public void delete(String id) {
        requireId(id);
        jdbc.update("DELETE FROM secrets WHERE id = ?", id);
    }

    /** 仅保留后 4 位作为脱敏提示；长度不足 6 时全部掩码。 */
    public static String mask(String secret) {
        if (secret == null || secret.length() < 6) return "****";
        return "****" + secret.substring(secret.length() - 4);
    }

    private String encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder encoder = Base64.getEncoder();
            return VERSION + ":" + encoder.encodeToString(iv) + ":" + encoder.encodeToString(encrypted);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("加密凭据失败", e);
        }
    }

    private String decrypt(String encoded) {
        try {
            String[] parts = encoded == null ? new String[0] : encoded.split(":", 3);
            if (parts.length != 3 || !VERSION.equals(parts[0])) {
                throw new IllegalStateException("无法解密已保存的凭据，请检查 AGENTHUB_SECRET_KEY 或重新输入 API Key");
            }
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] iv = decoder.decode(parts[1]);
            byte[] data = decoder.decode(parts[2]);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("无法解密已保存的凭据，请检查 AGENTHUB_SECRET_KEY 或重新输入 API Key", e);
        }
    }

    private static byte[] loadOrCreateKey(String configuredKey, Path workspace) {
        if (configuredKey != null && !configuredKey.isBlank()) {
            try {
                return MessageDigest.getInstance("SHA-256")
                        .digest(configuredKey.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("无法初始化凭据加密密钥", e);
            }
        }
        Path keyFile = workspace.resolve(".secret.key");
        try {
            if (Files.exists(keyFile)) {
                byte[] decoded = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.UTF_8).strip());
                if (decoded.length != KEY_BYTES) {
                    throw new IllegalStateException("凭据主密钥文件格式无效：" + keyFile);
                }
                return decoded;
            }
            Files.createDirectories(keyFile.getParent());
            byte[] generated = new byte[KEY_BYTES];
            new SecureRandom().nextBytes(generated);
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(generated), StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Windows 文件系统不支持 POSIX 权限属性
            }
            return generated;
        } catch (IOException e) {
            throw new IllegalStateException("无法读写凭据主密钥文件：" + keyFile, e);
        }
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException("凭据标识无效");
        }
    }
}
