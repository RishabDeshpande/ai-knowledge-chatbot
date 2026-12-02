package com.company.chatbot.web;

import jakarta.servlet.http.HttpServletRequest;

import java.util.regex.Pattern;

/**
 * Identifies the caller. There is no login in this assignment: the UI sends a stable anonymous id in
 * {@code X-User-Id}; otherwise the client IP is used. The id drives rate limits, budgets and conversation ownership.
 */
public final class ClientIdentity {

    public static final String HEADER = "X-User-Id";
    private static final Pattern VALID = Pattern.compile("^[A-Za-z0-9_.@-]{1,64}$");

    private ClientIdentity() { }

    public static String resolve(HttpServletRequest request) {
        String header = request.getHeader(HEADER);
        if (header != null && VALID.matcher(header.strip()).matches()) {
            return header.strip();
        }
        return "ip:" + request.getRemoteAddr();
    }
}
