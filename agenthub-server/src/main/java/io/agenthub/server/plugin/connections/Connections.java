package io.agenthub.server.plugin.connections;

import java.net.URI;
import java.util.List;

/** 连接地址的公共解析：只接受无内嵌凭据、无查询串的 HTTP(S) 地址。 */
final class Connections {
    private Connections() {}

    static URI optionalUri(String value) {
        if (value == null || value.isBlank()) return null;
        URI uri = URI.create(value.strip());
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null) {
            throw new IllegalArgumentException("连接地址必须是无内嵌凭据和查询参数的 HTTP(S) URL");
        }
        return uri;
    }

    static URI requireEndpoint(URI endpoint, String type) {
        if (endpoint == null) throw new IllegalArgumentException("尚未配置 " + type + " 来源");
        return endpoint;
    }
}
