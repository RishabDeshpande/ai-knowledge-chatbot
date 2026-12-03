package com.company.chatbot.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;

/**
 * Sign-up, login, logout and the current account. A successful sign-up or login sets the session cookie
 * (HttpOnly, SameSite=Strict, Secure on HTTPS); the token itself is never in a response body.
 * Responses carry only the e-mail address and dates, never the password hash or the session token.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    public record Credentials(String email, String password) { }

    public record AccountDto(boolean authenticated, String email, String createdAt, String sessionExpiresAt) { }

    private final AuthService auth;
    private final AuthProperties properties;

    public AuthController(AuthService auth, AuthProperties properties) {
        this.auth = auth;
        this.properties = properties;
    }

    @PostMapping("/signup")
    public ResponseEntity<AccountDto> signup(@RequestBody(required = false) Credentials body, HttpServletRequest http) {
        AuthService.Session s = auth.signup(body == null ? null : body.email(), body == null ? null : body.password());
        return withSession(HttpStatus.CREATED, s, http);
    }

    @PostMapping("/login")
    public ResponseEntity<AccountDto> login(@RequestBody(required = false) Credentials body, HttpServletRequest http) {
        AuthService.Session s = auth.login(body == null ? null : body.email(), body == null ? null : body.password());
        return withSession(HttpStatus.OK, s, http);
    }

    /** Ends the session on the server (the token stops working everywhere) and clears the cookie. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest http) {
        auth.logout(AuthFilter.sessionToken(http, properties.getCookieName()));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO, http).toString()).build();
    }

    @GetMapping("/me")
    public AccountDto me(HttpServletRequest http) {
        String userId = CurrentUser.require(http);
        UserAccount u = auth.account(userId).orElseThrow(() -> new com.company.chatbot.web.ApiException(
                HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to use this endpoint."));
        return new AccountDto(true, u.getEmail(), u.getCreatedAt().toString(), null);
    }

    private ResponseEntity<AccountDto> withSession(HttpStatus status, AuthService.Session s, HttpServletRequest http) {
        Duration maxAge = Duration.between(Instant.now(), s.expiresAt());
        return ResponseEntity.status(status)
                .header(HttpHeaders.SET_COOKIE, cookie(s.token(), maxAge, http).toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new AccountDto(true, s.user().getEmail(), s.user().getCreatedAt().toString(), s.expiresAt().toString()));
    }

    private ResponseCookie cookie(String value, Duration maxAge, HttpServletRequest http) {
        return ResponseCookie.from(properties.getCookieName(), value)
                .httpOnly(true)
                .secure(properties.isCookieSecure() || http.isSecure())
                .sameSite("Strict")
                .path("/")
                .maxAge(maxAge)
                .build();
    }
}
