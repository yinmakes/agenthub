package io.agenthub.runtime.api;

import java.util.List;
import java.util.Objects;

/**
 * Docker 容器沙箱执行配置。纯 Java 数据对象，不依赖 Spring 或 AgentScope。
 */
public record DockerSandboxConfig(
        boolean enabled,
        String image,
        String workspaceRoot,
        String network,
        int memoryMb,
        long cpuCount,
        List<String> additionalRunArgs) {

    public static final String DEFAULT_IMAGE = "python:3.12-slim";
    public static final String DEFAULT_WORKSPACE_ROOT = "/workspace";
    public static final String DEFAULT_NETWORK = "none";
    public static final int DEFAULT_MEMORY_MB = 512;
    public static final long DEFAULT_CPU_COUNT = 1L;
    public static final List<String> DEFAULT_ADDITIONAL_RUN_ARGS =
            List.of("--pids-limit=128", "--security-opt=no-new-privileges");

    public DockerSandboxConfig {
        image = normalize(image, DEFAULT_IMAGE);
        workspaceRoot = normalize(workspaceRoot, DEFAULT_WORKSPACE_ROOT);
        network = normalize(network, DEFAULT_NETWORK);
        additionalRunArgs = additionalRunArgs == null
                ? List.of()
                : additionalRunArgs.stream()
                        .filter(Objects::nonNull)
                        .map(String::strip)
                        .filter(s -> !s.isEmpty())
                        .toList();

        if (enabled) {
            if (image.length() > 200 || hasWhitespace(image)) {
                throw new IllegalArgumentException("Docker 沙箱镜像名无效（长度 <= 200 且不含空白字符）");
            }
            if (!workspaceRoot.startsWith("/") || workspaceRoot.contains("..") || hasWhitespace(workspaceRoot)) {
                throw new IllegalArgumentException("Docker 沙箱工作目录必须是以 / 开头的安全绝对路径且不含 .. 或空白字符");
            }
            if (hasWhitespace(network)) {
                throw new IllegalArgumentException("Docker 沙箱网络模式不能包含空白字符");
            }
            if (memoryMb < 64 || memoryMb > 16384) {
                throw new IllegalArgumentException("Docker 沙箱内存限制须在 64 至 16384 MiB 之间");
            }
            if (cpuCount < 1L || cpuCount > 16L) {
                throw new IllegalArgumentException("Docker 沙箱 CPU 核心数须在 1 至 16 之间");
            }
        } else {
            if (memoryMb <= 0) memoryMb = DEFAULT_MEMORY_MB;
            if (cpuCount <= 0L) cpuCount = DEFAULT_CPU_COUNT;
        }
    }

    public static DockerSandboxConfig disabled() {
        return new DockerSandboxConfig(false, DEFAULT_IMAGE, DEFAULT_WORKSPACE_ROOT, DEFAULT_NETWORK,
                DEFAULT_MEMORY_MB, DEFAULT_CPU_COUNT, DEFAULT_ADDITIONAL_RUN_ARGS);
    }

    private static String normalize(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        return value.strip();
    }

    private static boolean hasWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) return true;
        }
        return false;
    }
}
