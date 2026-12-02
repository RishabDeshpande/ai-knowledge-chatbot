package com.company.chatbot;

import com.company.chatbot.config.RateLimitProperties;
import com.company.chatbot.ratelimit.RateLimitService;
import com.company.chatbot.usage.RequestStatus;
import com.company.chatbot.usage.UsageRecordRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;

/** Test profile: 5 requests per minute per user. */
class RateLimitTest extends AbstractIntegrationTest {

    @Autowired UsageRecordRepository usage;

    @Test
    void sixthRequestWithinAMinuteGets429() throws Exception {
        String user = newUser();
        for (int i = 0; i < 5; i++) {
            MvcResult ok = chatRaw(user, null, "What is the domestic meal reimbursement limit?");
            assertThat(ok.getResponse().getStatus()).isEqualTo(200);
            assertThat(ok.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo(String.valueOf(4 - i));
        }
        MvcResult limited = chatRaw(user, null, "What is the domestic meal reimbursement limit?");
        assertThat(limited.getResponse().getStatus()).isEqualTo(429);
        assertThat(limited.getResponse().getHeader("Retry-After")).isNotBlank();
        assertThat(limited.getResponse().getContentAsString()).contains("RATE_LIMITED");
        assertThat(usage.findByUserId(user)).filteredOn(r -> r.getStatus() == RequestStatus.RATE_LIMITED).hasSize(1);

        // a different user has an independent bucket
        assertThat(chatRaw(newUser(), null, "How many sick leave days are provided?").getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void bucketRefusesAfterCapacity() {
        RateLimitProperties p = new RateLimitProperties();
        p.setRequestsPerMinute(3);
        RateLimitService service = new RateLimitService(p);
        assertThat(service.tryConsume("a").allowed()).isTrue();
        assertThat(service.tryConsume("a").allowed()).isTrue();
        assertThat(service.tryConsume("a").allowed()).isTrue();
        RateLimitService.Result r = service.tryConsume("a");
        assertThat(r.allowed()).isFalse();
        assertThat(r.retryAfterSeconds()).isBetween(1L, 61L);
        assertThat(service.tryConsume("b").allowed()).isTrue();
    }
}
