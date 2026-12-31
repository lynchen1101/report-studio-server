package com.reportstudio.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Protects URL-bearing configuration and API datasets from SSRF.
 *
 * <p>When {@code report-studio.outbound.allowed-hosts} is configured, only
 * those hosts are allowed (strict allowlist, including private hosts).
 * Otherwise public hosts are allowed and private/loopback/link-local targets
 * are rejected unless {@code allow-private-hosts} is enabled for local
 * development.</p>
 */
@Component
public class OutboundPolicy {
    private final Set<String> allowedHosts;
    private final boolean allowPrivateHosts;

    public OutboundPolicy(
            @Value("${report-studio.outbound.allowed-hosts:}") String allowedHosts,
            @Value("${report-studio.outbound.allow-private-hosts:false}") boolean allowPrivateHosts
    ) {
        this.allowedHosts = Arrays.stream((allowedHosts == null ? "" : allowedHosts).split("[,;\\s]+"))
                .map(OutboundPolicy::normalizeHost)
                .filter(host -> !host.isBlank())
                .collect(Collectors.toUnmodifiableSet());
        this.allowPrivateHosts = allowPrivateHosts;
    }

    public void requireHttpUrlAllowed(String rawUrl) {
        String candidate = rawUrl == null ? "" : rawUrl.trim().replaceAll("\\{[^}]*}", "placeholder");
        URI uri;
        try {
            uri = URI.create(candidate);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("出站 URL 不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("出站 URL 只支持 http 或 https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("出站 URL 不允许包含用户信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("出站 URL 缺少主机名");
        }
        requireHostAllowed(host);
    }

    public void requireJdbcHostAllowed(String jdbcUrl) {
        String host = extractJdbcHost(jdbcUrl);
        if (host.isBlank()) {
            throw new IllegalArgumentException("JDBC 地址缺少主机名");
        }
        requireHostAllowed(host);
    }

    private void requireHostAllowed(String rawHost) {
        String host = normalizeHost(rawHost);
        if (host.isBlank()) {
            throw new IllegalArgumentException("出站主机不能为空");
        }
        if (allowedHosts.contains(host)) {
            return;
        }
        if (!allowedHosts.isEmpty()) {
            throw new IllegalArgumentException("出站主机不在白名单：" + host);
        }
        if (allowPrivateHosts) {
            return;
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("无法解析出站主机：" + host);
        }
        for (InetAddress address : addresses) {
            if (blocked(address)) {
                throw new IllegalArgumentException("不允许访问内网、回环或链路本地地址：" + host);
            }
        }
    }

    static String extractJdbcHost(String jdbcUrl) {
        if (jdbcUrl == null) {
            return "";
        }
        String url = jdbcUrl.trim();
        if (!url.regionMatches(true, 0, "jdbc:", 0, 5)) {
            return "";
        }
        String rest = url.substring(5);
        int colon = rest.indexOf(':');
        if (colon < 0) {
            return "";
        }
        rest = rest.substring(colon + 1);
        if (!rest.startsWith("//")) {
            int at = rest.lastIndexOf('@');
            if (at >= 0) {
                rest = rest.substring(at + 1);
            }
        }
        if (rest.startsWith("//")) {
            rest = rest.substring(2);
        }
        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            rest = rest.substring(at + 1);
        }
        int end = rest.length();
        for (char separator : new char[]{'/', ';', '?', ','}) {
            int index = rest.indexOf(separator);
            if (index >= 0) {
                end = Math.min(end, index);
            }
        }
        String authority = rest.substring(0, end);
        if (authority.startsWith("[")) {
            int closing = authority.indexOf(']');
            if (closing > 0) {
                return authority.substring(1, closing);
            }
        }
        int port = authority.indexOf(':');
        if (port >= 0) {
            authority = authority.substring(0, port);
        }
        return authority.trim();
    }

    private static String normalizeHost(String host) {
        String value = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static boolean blocked(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            int b2 = bytes[2] & 0xff;
            return b0 == 0
                    || b0 == 10
                    || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 169 && b1 == 254)
                    || (b0 == 100 && b1 >= 64 && b1 <= 127)
                    || (b0 == 192 && b1 == 0 && b2 == 0)
                    || (b0 == 198 && (b1 == 18 || b1 == 19))
                    || b0 == 255;
        }
        if (bytes.length == 16) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            return (first & 0xfe) == 0xfc
                    || (first == 0xfe && (second & 0xc0) == 0x80)
                    || first == 0xff;
        }
        return false;
    }
}
