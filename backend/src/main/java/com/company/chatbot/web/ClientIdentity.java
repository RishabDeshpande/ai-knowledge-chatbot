package com.company.chatbot.web;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The caller's network address, used as the key of the per-IP rate limits. User identity is NOT derived from the
 * request: it comes only from the authenticated session ({@link com.company.chatbot.auth.CurrentUser}); a client
 * supplied X-User-Id header is ignored.
 * <p>
 * Proxy headers are never read here. Locally {@code getRemoteAddr()} is the TCP peer. In the {@code prod} profile
 * ({@code server.forward-headers-strategy: native}) Tomcat's RemoteIpValve has already set it from
 * {@code X-Forwarded-For}, but only for requests that arrive from a trusted internal proxy address, and it takes the
 * right-most address that is not such a proxy; values a client prepends to the header cannot select the key.
 */
public final class ClientIdentity {

    private ClientIdentity() { }

    public static String clientIp(HttpServletRequest request) {
        String ip = request.getRemoteAddr();
        return ip == null || ip.isBlank() ? "unknown" : ip;
    }
}
