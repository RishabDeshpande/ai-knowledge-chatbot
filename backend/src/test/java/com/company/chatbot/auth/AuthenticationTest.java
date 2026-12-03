package com.company.chatbot.auth;

import com.company.chatbot.AbstractIntegrationTest;
import com.company.chatbot.conversation.ChatMessage;
import com.company.chatbot.conversation.ChatMessageRepository;
import com.company.chatbot.conversation.Conversation;
import com.company.chatbot.conversation.ConversationRepository;
import com.company.chatbot.ratelimit.RateLimitService;
import com.company.chatbot.config.RateLimitProperties;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Sign-up, login, logout, sessions, protected endpoints and per-account isolation. */
@TestPropertySource(properties = "app.admin-token=auth-test-admin-token-0123456789")
class AuthenticationTest extends AbstractIntegrationTest {

    @Autowired UserAccountRepository users;
    @Autowired UserSessionRepository sessionRepo;
    @Autowired ConversationRepository conversationRepo;
    @Autowired ChatMessageRepository messageRepo;
    @Autowired RateLimitService rateLimits;
    @Autowired RateLimitProperties rateLimitProperties;

    @AfterEach
    void restoreLimits() {
        rateLimitProperties.setLoginAttemptsPerEmail(10);
        rateLimits.reset();
    }

    private static String email() {
        return "person-" + UUID.randomUUID() + "@example.test";
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder req) throws Exception {
        return perform(req).getResponse();
    }

    private MockHttpServletResponse credentials(String path, String email, String password) throws Exception {
        return send(post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("email", email, "password", password))));
    }

    private Cookie sessionCookie(MockHttpServletResponse r) {
        Cookie c = r.getCookie(authProperties.getCookieName());
        assertThat(c).isNotNull();
        return c;
    }

    @Test
    void signupCreatesAnAccountAndASecureSession() throws Exception {
        String email = email();
        MockHttpServletResponse r = credentials("/api/auth/signup", "  " + email.toUpperCase() + " ", TEST_PASSWORD);
        assertThat(r.getStatus()).isEqualTo(201);
        JsonNode body = json.readTree(r.getContentAsString());
        assertThat(body.path("authenticated").asBoolean()).isTrue();
        assertThat(body.path("email").asText()).isEqualTo(email);   // normalised: trimmed, lower-case

        String setCookie = r.getHeader("Set-Cookie");
        assertThat(setCookie).contains(authProperties.getCookieName() + "=").contains("HttpOnly").contains("SameSite=Strict")
                .contains("Path=/").contains("Max-Age=");
        String token = sessionCookie(r).getValue();
        assertThat(token).hasSizeGreaterThanOrEqualTo(43);   // 256 random bits, base64url

        // nothing secret in the response; the database has only hashes
        UserAccount stored = users.findByEmail(email).orElseThrow();
        assertThat(stored.getPasswordHash()).startsWith("$2").doesNotContain(TEST_PASSWORD);
        assertThat(r.getContentAsString()).doesNotContain(stored.getPasswordHash()).doesNotContain(token)
                .doesNotContain("password").doesNotContain(stored.getId());
        assertThat(sessionRepo.findById(AuthService.hash(token))).isPresent();
        assertThat(sessionRepo.findById(token)).isEmpty();

        // the session works: /me and a protected endpoint
        JsonNode me = json.readTree(send(get("/api/auth/me").cookie(sessionCookie(r))).getContentAsString());
        assertThat(me.path("email").asText()).isEqualTo(email);
        assertThat(me.toString()).doesNotContain("$2").doesNotContain("passwordHash");
        assertThat(send(get("/api/conversations").cookie(sessionCookie(r))).getStatus()).isEqualTo(200);
    }

    @Test
    void duplicateSignupIsRejectedWhateverTheCase() throws Exception {
        String email = email();
        assertThat(credentials("/api/auth/signup", email, TEST_PASSWORD).getStatus()).isEqualTo(201);
        MockHttpServletResponse dup = credentials("/api/auth/signup", email.toUpperCase(), "another-password-1");
        assertThat(dup.getStatus()).isEqualTo(409);
        assertThat(dup.getContentAsString()).contains("EMAIL_ALREADY_REGISTERED");
        assertThat(dup.getCookie(authProperties.getCookieName())).isNull();
        assertThat(users.findAll()).filteredOn(u -> u.getEmail().equals(email)).hasSize(1);
        // the first password still works, the second was never stored
        assertThat(credentials("/api/auth/login", email, TEST_PASSWORD).getStatus()).isEqualTo(200);
        assertThat(credentials("/api/auth/login", email, "another-password-1").getStatus()).isEqualTo(401);
    }

    @Test
    void signupValidatesInput() throws Exception {
        for (String bad : List.of("", "not-an-email", "a@b", "two@@example.test", "x".repeat(250) + "@example.test")) {
            assertThat(credentials("/api/auth/signup", bad, TEST_PASSWORD).getStatus()).as(bad).isEqualTo(400);
        }
        assertThat(credentials("/api/auth/signup", email(), "short").getStatus()).isEqualTo(400);
        assertThat(credentials("/api/auth/signup", email(), "p".repeat(73)).getStatus()).isEqualTo(400);  // > 72 bytes for BCrypt
        String e = email();
        assertThat(credentials("/api/auth/signup", e, e).getStatus()).isEqualTo(400);
        assertThat(send(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content("{}")).getStatus()).isEqualTo(400);
        assertThat(send(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content("not json")).getStatus()).isEqualTo(400);
    }

    @Test
    void loginSucceedsWithTheRightPasswordOnly() throws Exception {
        String email = email();
        credentials("/api/auth/signup", email, TEST_PASSWORD);

        MockHttpServletResponse ok = credentials("/api/auth/login", email.toUpperCase(), TEST_PASSWORD);
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(json.readTree(ok.getContentAsString()).path("email").asText()).isEqualTo(email);
        assertThat(send(get("/api/usage").cookie(sessionCookie(ok))).getStatus()).isEqualTo(200);
        assertThat(users.findByEmail(email).orElseThrow().getLastLoginAt()).isNotNull();

        MockHttpServletResponse wrong = credentials("/api/auth/login", email, TEST_PASSWORD + "x");
        MockHttpServletResponse unknown = credentials("/api/auth/login", email(), TEST_PASSWORD);
        assertThat(wrong.getStatus()).isEqualTo(401);
        assertThat(unknown.getStatus()).isEqualTo(401);
        // the same answer for a wrong password and an unknown e-mail (no account enumeration through login)
        assertThat(json.readTree(wrong.getContentAsString()).path("message").asText())
                .isEqualTo(json.readTree(unknown.getContentAsString()).path("message").asText())
                .isEqualTo("Incorrect e-mail or password.");
        assertThat(wrong.getCookie(authProperties.getCookieName())).isNull();
    }

    @Test
    void logoutEndsTheSessionOnTheServer() throws Exception {
        MockHttpServletResponse signup = credentials("/api/auth/signup", email(), TEST_PASSWORD);
        Cookie session = sessionCookie(signup);
        assertThat(send(get("/api/auth/me").cookie(session)).getStatus()).isEqualTo(200);

        MockHttpServletResponse out = send(post("/api/auth/logout").cookie(session));
        assertThat(out.getStatus()).isEqualTo(204);
        assertThat(out.getHeader("Set-Cookie")).contains("Max-Age=0");
        // the old token no longer works anywhere, even if the browser kept it
        assertThat(send(get("/api/auth/me").cookie(session)).getStatus()).isEqualTo(401);
        assertThat(send(get("/api/conversations").cookie(session)).getStatus()).isEqualTo(401);
        assertThat(chatWithCookie(session, "How many sick leave days are provided?").getStatus()).isEqualTo(401);
        assertThat(sessionRepo.findById(AuthService.hash(session.getValue()))).isEmpty();
    }

    @Test
    void expiredAndForgedSessionsAreRejected() throws Exception {
        String user = newUser();
        UserSession expired = new UserSession(AuthService.hash("expired-token"), user, Instant.now().minusSeconds(7200),
                Instant.now().minusSeconds(60));
        sessionRepo.save(expired);
        Cookie old = new Cookie(authProperties.getCookieName(), "expired-token");
        assertThat(send(get("/api/conversations").cookie(old)).getStatus()).isEqualTo(401);
        assertThat(sessionRepo.findById(expired.getTokenHash())).isEmpty();   // removed on sight
        Cookie forged = new Cookie(authProperties.getCookieName(), "x".repeat(43));
        assertThat(send(get("/api/conversations").cookie(forged)).getStatus()).isEqualTo(401);
    }

    private MockHttpServletResponse chatWithCookie(Cookie cookie, String message) throws Exception {
        MockHttpServletRequestBuilder req = post("/api/chat").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("message", message)));
        return send(cookie == null ? req : req.cookie(cookie));
    }

    @Test
    void protectedEndpointsRequireASession() throws Exception {
        for (MockHttpServletRequestBuilder req : List.of(get("/api/conversations"), post("/api/conversations"),
                get("/api/conversations/some-id"), post("/api/conversations/some-id/clear"), delete("/api/conversations/some-id"),
                get("/api/usage"), get("/api/usage/records"), get("/api/usage/budget"), get("/api/auth/me"))) {
            MockHttpServletResponse r = send(req);
            assertThat(r.getStatus()).isEqualTo(401);
            assertThat(r.getContentAsString()).contains("AUTH_REQUIRED");
        }
        MockHttpServletResponse chat = chatWithCookie(null, "How many sick leave days are provided?");
        assertThat(chat.getStatus()).isEqualTo(401);
        // public endpoints stay public
        assertThat(send(get("/api/config")).getStatus()).isEqualTo(200);
        assertThat(send(get("/api/health")).getStatus()).isEqualTo(200);
        assertThat(send(get("/api/knowledge-base")).getStatus()).isEqualTo(200);
    }

    @Test
    void aClientSuppliedUserIdHeaderIsNeverTrusted() throws Exception {
        String victim = newUser();
        String conversation = chat(victim, null, "How many sick leave days are provided?").path("conversationId").asText();

        // the victim's account id as X-User-Id: no session, so no access at all
        assertThat(send(get("/api/conversations").header("X-User-Id", victim)).getStatus()).isEqualTo(401);
        assertThat(send(get("/api/conversations/" + conversation).header("X-User-Id", victim)).getStatus()).isEqualTo(401);
        assertThat(send(get("/api/usage").header("X-User-Id", victim)).getStatus()).isEqualTo(401);
        // signed in as someone else: the header is ignored, the session decides
        String attacker = newUser();
        assertThat(send(get("/api/conversations/" + conversation).with(as(attacker)).header("X-User-Id", victim)).getStatus())
                .isEqualTo(404);
        JsonNode attackerUsage = json.readTree(send(get("/api/usage").with(as(attacker)).header("X-User-Id", victim)).getContentAsString());
        assertThat(attackerUsage.path("scope").asText()).isEqualTo("user:" + attacker);
        assertThat(attackerUsage.path("requests").asLong()).isZero();
    }

    @Test
    void usersCannotReachEachOthersConversationsOrRecords() throws Exception {
        String owner = newUser();
        JsonNode r = chat(owner, null, "How many annual leave days are provided each year?");
        String id = r.path("conversationId").asText();
        String other = newUser();

        assertThat(send(get("/api/conversations/" + id).with(as(other))).getStatus()).isEqualTo(404);
        assertThat(send(post("/api/conversations/" + id + "/clear").with(as(other))).getStatus()).isEqualTo(404);
        assertThat(send(delete("/api/conversations/" + id).with(as(other))).getStatus()).isEqualTo(404);
        assertThat(chatRaw(other, id, "And sick leave?").getResponse().getStatus()).isEqualTo(404);
        assertThat(send(get("/api/conversations").with(as(other))).getContentAsString()).doesNotContain(id);
        assertThat(send(get("/api/usage/records").with(as(other))).getContentAsString()).doesNotContain(id).doesNotContain(owner);
        assertThat(json.readTree(send(get("/api/usage/budget").with(as(other))).getContentAsString())
                .path("tokensUsedToday").asLong()).isZero();

        // the owner still has everything
        JsonNode detail = json.readTree(send(get("/api/conversations/" + id).with(as(owner))).getContentAsString());
        assertThat(detail.path("messages").size()).isEqualTo(2);
        assertThat(json.readTree(send(get("/api/usage/budget").with(as(owner))).getContentAsString())
                .path("tokensUsedToday").asLong()).isEqualTo(r.path("usage").path("totalTokens").asLong());
    }

    @Test
    void dataRecordedBeforeAccountsIsKeptButNotClaimableByAHeader() throws Exception {
        // a conversation created before V4, owned by an anonymous browser id
        Conversation legacy = conversationRepo.save(new Conversation(UUID.randomUUID().toString(), "user-legacy0123456789", "Old chat"));
        messageRepo.save(ChatMessage.user(legacy.getId(), "old question", "req-legacy"));
        String someone = newUser();
        assertThat(send(get("/api/conversations/" + legacy.getId()).with(as(someone)).header("X-User-Id", "user-legacy0123456789"))
                .getStatus()).isEqualTo(404);
        assertThat(conversationRepo.findById(legacy.getId())).isPresent();   // preserved, untouched
        assertThat(someone).startsWith(UserAccount.ID_PREFIX).doesNotStartWith("user-");
    }

    @Test
    void adminEndpointsStillNeedTheAdminToken() throws Exception {
        String user = newUser();
        // a signed-in user is not an admin
        assertThat(send(get("/api/usage?scope=all").with(as(user))).getStatus()).isEqualTo(403);
        assertThat(send(post("/api/admin/backup").with(as(user))).getStatus()).isEqualTo(403);
        assertThat(send(post("/api/knowledge-base/reindex").with(as(user))).getStatus()).isEqualTo(403);
        // the admin token works as before (no login needed for admin analytics)
        assertThat(send(get("/api/usage?scope=all").header("X-Admin-Token", "auth-test-admin-token-0123456789")).getStatus())
                .isEqualTo(200);
    }

    @Test
    void crossSiteStateChangingRequestsAreRefused() throws Exception {
        String user = newUser();
        MockHttpServletResponse r = send(post("/api/conversations").with(as(user)).header("Origin", "https://evil.example"));
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(r.getContentAsString()).contains("CROSS_SITE_REQUEST");
        assertThat(credentials("/api/auth/login", email(), TEST_PASSWORD).getStatus()).isEqualTo(401);   // no Origin: fine
        // the application's own origin and configured origins are allowed
        assertThat(send(post("/api/conversations").with(as(user)).header("Origin", "http://localhost")).getStatus()).isEqualTo(201);
        assertThat(send(post("/api/conversations").with(as(user)).header("Origin", "http://localhost:8080")).getStatus()).isEqualTo(201);
    }

    @Test
    void repeatedLoginAttemptsForOneAccountAreLimited() throws Exception {
        rateLimitProperties.setLoginAttemptsPerEmail(3);
        rateLimits.reset();
        String email = email();
        credentials("/api/auth/signup", email, TEST_PASSWORD);
        for (int i = 0; i < 3; i++) {
            assertThat(credentials("/api/auth/login", email, "wrong-password-" + i).getStatus()).isEqualTo(401);
        }
        // even the right password is refused until the window passes: guessing cannot continue
        MockHttpServletResponse limited = credentials("/api/auth/login", email, TEST_PASSWORD);
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        // another account is not affected
        String other = email();
        credentials("/api/auth/signup", other, TEST_PASSWORD);
        assertThat(credentials("/api/auth/login", other, TEST_PASSWORD).getStatus()).isEqualTo(200);
    }

    @Test
    void secureCookieAttribute() throws Exception {
        String body = "{\"email\":\"%s\",\"password\":\"" + TEST_PASSWORD + "\"}";
        // plain http, default settings (local development): no Secure, so http://localhost works
        String plain = send(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body.formatted(email())))
                .getHeader("Set-Cookie");
        assertThat(plain).contains("HttpOnly").contains("SameSite=Strict").doesNotContain("Secure");
        // an HTTPS request (directly, or via a trusted proxy's X-Forwarded-Proto): Secure
        String https = send(post("/api/auth/signup").secure(true).contentType(MediaType.APPLICATION_JSON).content(body.formatted(email())))
                .getHeader("Set-Cookie");
        assertThat(https).contains("Secure");
        // app.auth.cookie-secure=true (the prod profile): Secure even if the request looks like plain http,
        // e.g. when the edge proxy is not trusted for X-Forwarded-Proto
        authProperties.setCookieSecure(true);
        try {
            String forced = send(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body.formatted(email())))
                    .getHeader("Set-Cookie");
            assertThat(forced).contains("Secure").contains("HttpOnly").contains("SameSite=Strict");
            String cleared = send(post("/api/auth/logout")).getHeader("Set-Cookie");
            assertThat(cleared).contains("Secure").contains("Max-Age=0");
        } finally {
            authProperties.setCookieSecure(false);
        }
    }

    @Test
    void stateChangingRequestsWithoutAnOriginFromAnotherSiteAreStillProtected() throws Exception {
        // Browsers send Origin on cross-site POST/DELETE. Requests without it (curl, same-origin GET navigations)
        // carry no ambient cookie from another site: the session cookie is SameSite=Strict.
        String user = newUser();
        assertThat(send(delete("/api/conversations/x").with(as(user)).header("Origin", "https://evil.example")).getStatus())
                .isEqualTo(403);
        assertThat(send(post("/api/auth/logout").with(as(user)).header("Origin", "null")).getStatus()).isEqualTo(403);
        assertThat(send(post("/api/auth/login").header("Origin", "https://evil.example").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"a@b.co\",\"password\":\"x\"}")).getStatus()).isEqualTo(403);   // login CSRF
        assertThat(send(post("/api/conversations").with(as(user)).header("Origin", "http://localhost.evil.example"))
                .getStatus()).isEqualTo(403);
    }

    @Test
    void oversizedLoginNamesAreRefusedBeforeTheyBecomeRateLimitKeys() throws Exception {
        // A login "e-mail" can be arbitrarily long JSON; it must not be stored as a limiter key (memory exhaustion).
        int before = rateLimits.trackedKeys().get("loginPerEmail");
        String huge = "a".repeat(200_000) + "@example.test";
        MockHttpServletResponse r = credentials("/api/auth/login", huge, TEST_PASSWORD);
        assertThat(r.getStatus()).isEqualTo(401);
        assertThat(r.getContentAsString()).contains("INVALID_CREDENTIALS").doesNotContain("aaaaaaaaaa");
        assertThat(rateLimits.trackedKeys().get("loginPerEmail")).isEqualTo(before);
    }

    @Test
    void sessionsPerAccountAreBounded() throws Exception {
        String email = email();
        credentials("/api/auth/signup", email, TEST_PASSWORD);
        rateLimitProperties.setLoginAttemptsPerEmail(100);
        rateLimits.reset();
        for (int i = 0; i < authProperties.getMaxSessionsPerUser() + 5; i++) {
            assertThat(credentials("/api/auth/login", email, TEST_PASSWORD).getStatus()).isEqualTo(200);
        }
        String id = users.findByEmail(email).orElseThrow().getId();
        assertThat(sessionRepo.findByUserIdOrderByCreatedAtDesc(id)).hasSize(authProperties.getMaxSessionsPerUser());
    }
}
