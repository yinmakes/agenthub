package io.agenthub.server.security;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 外部能力出站安全守卫：
 * <ul>
 *   <li>HTTP/MCP：无条件拦截云元数据、链路本地、未指定地址与组播地址；开启私网拦截时拒绝回环/内网/ULA/CGNAT（可配置白名单）。</li>
 *   <li>JDBC：协议白名单（默认仅放行常见关系型/分析库及可选内存 H2），并无条件拦截可触发 RCE 或服务端文件读写的危险连接参数。</li>
 * </ul>
 */
@Component
public class OutboundGuard {
    private static final Set<String> METADATA_HOSTS = Set.of(
            "metadata.google.internal",
            "metadata.goog",
            "169.254.169.254",
            "fd00:ec2::254");

    private static final List<String> ALLOWED_JDBC_PREFIXES = List.of(
            "jdbc:postgresql:",
            "jdbc:mysql:",
            "jdbc:mariadb:",
            "jdbc:sqlserver:",
            "jdbc:oracle:",
            "jdbc:clickhouse:");

    private static final List<String> FORBIDDEN_H2_PREFIXES = List.of(
            "jdbc:h2:file:",
            "jdbc:h2:tcp:",
            "jdbc:h2:ssl:",
            "jdbc:h2:zip:",
            "jdbc:h2:nio:");

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\r\\n\\u0000]");
    private static final Pattern EMBEDDED_PASSWORD = Pattern.compile("(?i).*password=.*");
    private static final Pattern DANGEROUS_H2_PARAM = Pattern.compile(
            "(?i)(?:^|[;&?])(init|script|auto_server|trace_level_file)\\s*=");
    private static final Pattern DANGEROUS_H2_RUNSCRIPT = Pattern.compile("(?i)\\brunscript\\b");
    private static final Pattern DANGEROUS_DRIVER_PARAM = Pattern.compile(
            "(?i)(?:^|[;&?])(socketfactory|socketfactoryarg|sslfactory|sslfactoryarg|sslpasswordcallback"
                    + "|loggerfile|authenticationpluginclassname|autodeserialize|queryinterceptors"
                    + "|statementinterceptors|allowloadlocalinfile|allowurlinlocalinfile)\\s*=");

    private final boolean blockPrivateNetwork;
    private final Set<String> allowedHosts;
    private final boolean allowH2External;

    public OutboundGuard(
            @Value("${agenthub.security.block-private-network:false}") boolean blockPrivateNetwork,
            @Value("${agenthub.security.allowed-outbound-hosts:}") String allowedHosts,
            @Value("${agenthub.security.allow-h2-external:true}") boolean allowH2External) {
        this.blockPrivateNetwork = blockPrivateNetwork;
        this.allowedHosts = parseHosts(allowedHosts);
        this.allowH2External = allowH2External;
    }

    /** 校验外部 HTTP/MCP 目标 URI 是否安全。 */
    public void checkHttpUri(URI uri, String label) {
        if (uri == null) return;
        String safeLabel = label == null || label.isBlank() ? "外部" : label;
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException(safeLabel + " 地址缺少有效主机名");
        }
        String host = stripBrackets(rawHost.strip().toLowerCase(Locale.ROOT));
        if (METADATA_HOSTS.contains(host)) {
            throw new IllegalArgumentException(safeLabel + " 地址禁止访问云元数据服务：" + host);
        }

        boolean allowlisted = isAllowedHost(host);
        if (blockPrivateNetwork && !allowlisted) {
            if ("localhost".equals(host) || host.endsWith(".localhost") || host.endsWith(".local")) {
                throw new IllegalArgumentException(safeLabel + " 地址禁止访问本机或内网主机：" + host);
            }
        }

        InetAddress[] addresses = resolveIfPossible(host);
        for (InetAddress address : addresses) {
            if (address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
                throw new IllegalArgumentException(safeLabel + " 地址禁止访问链路本地、未指定或组播地址：" + host);
            }
            if (blockPrivateNetwork && !allowlisted && isPrivateAddress(address)) {
                throw new IllegalArgumentException(safeLabel + " 地址禁止访问本机或私网地址：" + host);
            }
        }
    }

    /** 校验外部数据源 JDBC URL 协议白名单与危险参数。 */
    public void checkJdbcUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("JDBC 地址不能为空");
        }
        String url = rawUrl.strip();
        if (CONTROL_CHARS.matcher(url).find()) {
            throw new IllegalArgumentException("JDBC 地址包含非法控制字符");
        }
        if (EMBEDDED_PASSWORD.matcher(url).matches()) {
            throw new IllegalArgumentException("JDBC 地址不能内嵌密码；密码请使用加密保存或凭据引用名");
        }
        String lower = url.toLowerCase(Locale.ROOT);
        for (String forbidden : FORBIDDEN_H2_PREFIXES) {
            if (lower.startsWith(forbidden)) {
                throw new IllegalArgumentException("出于安全限制，外部数据源不支持该 H2 JDBC 协议：" + forbidden);
            }
        }
        boolean isH2Mem = lower.startsWith("jdbc:h2:mem:");
        boolean allowedPrefix = (allowH2External && isH2Mem)
                || ALLOWED_JDBC_PREFIXES.stream().anyMatch(lower::startsWith);
        if (!allowedPrefix) {
            if (isH2Mem) {
                throw new IllegalArgumentException("当前部署已禁用外部 H2 数据源（agenthub.security.allow-h2-external=false）");
            }
            throw new IllegalArgumentException("不支持的外部 JDBC 协议；请使用 PostgreSQL、MySQL、MariaDB、SQL Server、Oracle 或 ClickHouse");
        }
        if (isH2Mem && (DANGEROUS_H2_PARAM.matcher(url).find() || DANGEROUS_H2_RUNSCRIPT.matcher(url).find())) {
            throw new IllegalArgumentException("JDBC 地址包含禁止的 H2 危险参数");
        }
        if (DANGEROUS_DRIVER_PARAM.matcher(url).find()) {
            throw new IllegalArgumentException("JDBC 地址包含禁止的危险连接参数");
        }
    }

    private boolean isAllowedHost(String host) {
        for (String entry : allowedHosts) {
            if (entry.startsWith(".")) {
                if (host.endsWith(entry) && host.length() > entry.length()) {
                    return true;
                }
            } else if (host.equals(entry)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> parseHosts(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        return Arrays.stream(raw.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .map(s -> stripBrackets(s.toLowerCase(Locale.ROOT)))
                .collect(Collectors.toUnmodifiableSet());
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static InetAddress[] resolveIfPossible(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            return new InetAddress[0];
        }
    }

    private static boolean isPrivateAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isSiteLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xFF;
            int second = bytes[1] & 0xFF;
            // CGNAT 100.64.0.0/10
            if (first == 100 && (second & 0xC0) == 64) {
                return true;
            }
        } else if (bytes.length == 16) {
            // IPv6 Unique Local Address fc00::/7
            if ((bytes[0] & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                int first = bytes[12] & 0xFF;
                int second = bytes[13] & 0xFF;
                if (first == 127 || first == 10 || first == 0
                        || (first == 172 && second >= 16 && second <= 31)
                        || (first == 192 && second == 168)
                        || (first == 169 && second == 254)
                        || (first == 100 && (second & 0xC0) == 64)) {
                    return true;
                }
            }
        }
        return false;
    }
}
