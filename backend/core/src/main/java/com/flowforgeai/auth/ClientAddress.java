package com.flowforgeai.auth;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;

@Component
class ClientAddress {
    private final List<IpAddressMatcher> trustedProxies;

    ClientAddress(@Value("${flowforge.auth.trusted-client-proxies:}") String proxies) {
        trustedProxies = Arrays.stream(proxies.split(",")).map(String::strip).filter(value -> !value.isEmpty())
                .map(IpAddressMatcher::new).toList();
    }

    String identity(HttpServletRequest request) {
        // Spring's forwarded-header wrapper is intended for URL construction. Read the transport peer instead.
        ServletRequest transport = request;
        while (transport instanceof ServletRequestWrapper wrapper) transport = wrapper.getRequest();
        InetAddress peer = literal(transport.getRemoteAddr());
        if (peer == null) return "unknown";

        if (transport instanceof HttpServletRequest raw
                && trustedProxies.stream().anyMatch(proxy -> proxy.matches(peer.getHostAddress()))) {
            var headers = raw.getHeaders("X-Real-IP");
            if (headers.hasMoreElements()) {
                InetAddress forwarded = literal(headers.nextElement());
                if (forwarded != null && !headers.hasMoreElements()) return bucket(forwarded);
            }
        }
        return bucket(peer);
    }

    private static String bucket(InetAddress address) {
        byte[] bytes = address.getAddress();
        // IPv6 clients can rotate interface addresses within a subnet. Group them by /64.
        return bytes.length == 16 ? "ipv6:" + HexFormat.of().formatHex(bytes, 0, 8) : address.getHostAddress();
    }

    private static InetAddress literal(String value) {
        if (value == null || value.length() > 45) return null;
        try {
            if (value.indexOf(':') >= 0 && value.matches("[0-9a-fA-F:.]+")) {
                return InetAddress.getByName(value);
            }
            if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return null;
            byte[] bytes = new byte[4];
            String[] parts = value.split("\\.");
            for (int i = 0; i < bytes.length; i++) {
                int octet = Integer.parseInt(parts[i]);
                if (octet > 255) return null;
                bytes[i] = (byte) octet;
            }
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}
