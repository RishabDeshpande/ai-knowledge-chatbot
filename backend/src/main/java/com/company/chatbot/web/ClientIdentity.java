package com.company.chatbot.web;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.regex.Pattern;

/**
 * The caller's network address, used as the key of the per-IP rate limits. User identity is NOT derived from the
 * request: it comes only from the authenticated session ({@link com.company.chatbot.auth.CurrentUser}); a client
 * supplied X-User-Id header is ignored.
 * <p>
 * With a client-IP header configured ({@code rate-limit.client-ip-header}; production: {@code X-Real-IP}, which
 * Railway's public edge sets to the client address), the address is taken from that header, but only if the request
 * carries exactly one such header whose value is a single valid IPv4 or IPv6 literal. Anything else (absent, repeated,
 * a list, a host name, garbage, a zone id) falls back to the connection address, so a malformed value cannot select a
 * fresh bucket. {@code X-Forwarded-For} is never read here. Addresses are normalised, so different spellings of one
 * address ({@code ::ffff:192.0.2.1}, {@code 2001:DB8::1}) share one bucket. No DNS lookup is ever made.
 */
public final class ClientIdentity {

    private static final Pattern IPV4 = Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9A-Fa-f:.]+");
    /** Longest textual IPv6 address (IPv4-mapped, fully expanded). */
    private static final int MAX_LENGTH = 45;

    private ClientIdentity() { }

    /** The connection address (no header trusted). */
    public static String clientIp(HttpServletRequest request) {
        return clientIp(request, null);
    }

    /** The address from {@code headerName} when it holds exactly one valid IP literal, otherwise the connection address. */
    public static String clientIp(HttpServletRequest request, String headerName) {
        if (headerName != null && !headerName.isBlank()) {
            Enumeration<String> values = request.getHeaders(headerName);
            if (values != null && values.hasMoreElements()) {
                String value = values.nextElement();
                if (!values.hasMoreElements()) {
                    String ip = normalise(value);
                    if (ip != null) {
                        return ip;
                    }
                }
            }
        }
        String remote = request.getRemoteAddr();
        if (remote == null || remote.isBlank()) {
            return "unknown";
        }
        String ip = normalise(remote);
        return ip != null ? ip : remote.trim();
    }

    /**
     * The canonical text of an IPv4 or IPv6 literal (IPv4-mapped IPv6 becomes IPv4), or {@code null} if the value is
     * not exactly one IP literal.
     */
    static String normalise(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        if (v.isEmpty() || v.length() > MAX_LENGTH) {
            return null;
        }
        try {
            if (IPV4.matcher(v).matches()) {
                return InetAddress.getByName(v).getHostAddress();   // a dotted-quad literal: parsed, never resolved
            }
            if (v.indexOf(':') >= 0 && IPV6_CHARS.matcher(v).matches()) {
                // brackets make the JDK treat it strictly as an IPv6 literal: invalid input throws, no DNS lookup
                return InetAddress.getByName("[" + v + "]").getHostAddress();
            }
        } catch (UnknownHostException e) {
            return null;
        }
        return null;
    }
}
