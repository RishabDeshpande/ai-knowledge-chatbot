package com.company.chatbot.auth;

import com.company.chatbot.ratelimit.RateLimitService;
import com.company.chatbot.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Registration, login, logout and session validation.
 * <ul>
 *   <li>Passwords are hashed with BCrypt ({@code app.auth.bcrypt-strength}); the hash is never returned or logged.</li>
 *   <li>A session token is 256 random bits (SecureRandom), sent to the browser once, in an HttpOnly cookie; the
 *       database keeps only its SHA-256 hash.</li>
 *   <li>Wrong password and unknown e-mail give the same answer and take about the same time (a dummy BCrypt check
 *       runs for unknown e-mails), so login does not reveal which e-mails are registered.</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]{1,64}@[^@\\s.]+(?:\\.[^@\\s.]+)+$");
    private static final int MAX_EMAIL_LENGTH = 254;
    /** BCrypt uses at most 72 bytes of a password; longer ones are refused rather than silently truncated. */
    static final int MAX_PASSWORD_BYTES = 72;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Session(UserAccount user, String token, Instant expiresAt) { }

    private final UserAccountRepository users;
    private final UserSessionRepository sessions;
    private final AuthProperties properties;
    private final RateLimitService rateLimits;
    private final BCryptPasswordEncoder encoder;
    private final String dummyHash;

    public AuthService(UserAccountRepository users, UserSessionRepository sessions, AuthProperties properties,
                       RateLimitService rateLimits) {
        this.users = users;
        this.sessions = sessions;
        this.properties = properties;
        this.rateLimits = rateLimits;
        this.encoder = new BCryptPasswordEncoder(properties.getBcryptStrength(), RANDOM);
        this.dummyHash = encoder.encode("dummy-password-for-timing");
    }

    @Transactional
    public Session signup(String rawEmail, String password) {
        if (!properties.isSignupEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SIGNUP_DISABLED", "New accounts cannot be created at the moment.");
        }
        String email = normalizeEmail(rawEmail);
        validatePassword(password, email);
        if (users.existsByEmail(email)) {
            throw duplicate();
        }
        UserAccount user = new UserAccount(email, encoder.encode(password));
        try {
            users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {   // a concurrent signup with the same e-mail won the race
            throw duplicate();
        }
        log.info("Account created: {}", user.getId());
        return newSession(user);
    }

    @Transactional
    public Session login(String rawEmail, String password) {
        String email = rawEmail == null ? "" : rawEmail.strip().toLowerCase(Locale.ROOT);
        if (email.isEmpty() || password == null || password.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "E-mail and password are required.");
        }
        if (email.length() > MAX_EMAIL_LENGTH) {
            // No account can have this name. Refuse before it becomes a rate-limit key (an unbounded string held
            // for the whole login window would let a client exhaust memory), with the usual answer and work.
            encoder.matches(password, dummyHash);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Incorrect e-mail or password.");
        }
        RateLimitService.Admission attempt = rateLimits.admitLoginAttempt(email);
        if (!attempt.allowed()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Too many login attempts for this account. Try again in " + attempt.retryAfterSeconds() + " seconds.",
                    attempt.retryAfterSeconds());
        }
        Optional<UserAccount> found = users.findByEmail(email);
        boolean ok;
        if (found.isPresent()) {
            ok = passwordFits(password) && encoder.matches(password, found.get().getPasswordHash());
        } else {
            encoder.matches(password, dummyHash);   // same work as for a real account
            ok = false;
        }
        if (!ok) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Incorrect e-mail or password.");
        }
        UserAccount user = found.get();
        user.setLastLoginAt(Instant.now());
        users.save(user);
        return newSession(user);
    }

    @Transactional
    public void logout(String token) {
        if (token != null && !token.isBlank()) {
            sessions.deleteById(hash(token));
        }
    }

    /** The account id of a valid, unexpired session token; expired sessions are deleted on sight. */
    public Optional<String> authenticate(String token) {
        if (token == null || token.isBlank() || token.length() > 100) {
            return Optional.empty();
        }
        Optional<UserSession> s = sessions.findById(hash(token));
        if (s.isEmpty()) {
            return Optional.empty();
        }
        if (s.get().getExpiresAt().isBefore(Instant.now())) {
            sessions.deleteById(s.get().getTokenHash());
            return Optional.empty();
        }
        return Optional.of(s.get().getUserId());
    }

    public Optional<UserAccount> account(String userId) {
        return users.findById(userId);
    }

    private Session newSession(UserAccount user) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = Instant.now();
        Instant expires = now.plus(properties.getSessionTtl());
        sessions.save(new UserSession(hash(token), user.getId(), now, expires));
        List<UserSession> all = sessions.findByUserIdOrderByCreatedAtDesc(user.getId());
        if (all.size() > properties.getMaxSessionsPerUser()) {
            sessions.deleteAll(all.subList(Math.max(1, properties.getMaxSessionsPerUser()), all.size()));
        }
        return new Session(user, token, expires);
    }

    /** Hourly: delete expired sessions (they are already refused when presented). */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    public void purgeExpiredSessions() {
        int n = sessions.deleteExpired(Instant.now());
        if (n > 0) {
            log.info("Deleted {} expired login sessions", n);
        }
    }

    static String normalizeEmail(String raw) {
        String email = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (email.isEmpty() || email.length() > MAX_EMAIL_LENGTH || !EMAIL.matcher(email).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Enter a valid e-mail address.");
        }
        return email;
    }

    private void validatePassword(String password, String email) {
        int min = properties.getMinPasswordLength();
        if (password == null || password.codePointCount(0, password.length()) < min) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "The password must have at least " + min + " characters.");
        }
        if (!passwordFits(password)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "The password is too long (at most " + MAX_PASSWORD_BYTES + " bytes).");
        }
        if (password.isBlank() || password.equalsIgnoreCase(email)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Choose a password that is not your e-mail address.");
        }
    }

    private static boolean passwordFits(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }

    private static ApiException duplicate() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_REGISTERED",
                "An account with this e-mail address already exists. Log in instead.");
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
