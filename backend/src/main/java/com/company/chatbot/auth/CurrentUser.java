package com.company.chatbot.auth;

import com.company.chatbot.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;

/**
 * The authenticated account of a request, as established by {@link AuthFilter} from the session cookie.
 * This is the only source of user identity: request headers such as X-User-Id are ignored.
 */
public final class CurrentUser {

    static final String ATTRIBUTE = CurrentUser.class.getName() + ".userId";

    private CurrentUser() { }

    /** The account id ("u:..."), or null when the request carries no valid session. */
    public static String userId(HttpServletRequest request) {
        Object id = request.getAttribute(ATTRIBUTE);
        return id instanceof String s ? s : null;
    }

    /** The account id; 401 AUTH_REQUIRED when the request is not signed in. */
    public static String require(HttpServletRequest request) {
        String id = userId(request);
        if (id == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to use this endpoint.");
        }
        return id;
    }
}
