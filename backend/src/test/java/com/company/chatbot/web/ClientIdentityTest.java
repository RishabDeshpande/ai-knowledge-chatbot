package com.company.chatbot.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIdentityTest {

    private static MockHttpServletRequest from(String remote) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/api/chat");
        r.setRemoteAddr(remote);
        return r;
    }

    @ParameterizedTest
    @CsvSource({
            "203.0.113.7, 203.0.113.7",
            "' 203.0.113.7 ', 203.0.113.7",
            "0.0.0.0, 0.0.0.0",
            "255.255.255.255, 255.255.255.255",
            "2001:db8::1, 2001:db8:0:0:0:0:0:1",
            "2001:DB8:0::1, 2001:db8:0:0:0:0:0:1",
            "::1, 0:0:0:0:0:0:0:1",
            "::ffff:203.0.113.7, 203.0.113.7",          // IPv4-mapped IPv6 is the same client as the IPv4 address
    })
    void validLiteralsAreNormalised(String raw, String expected) {
        assertThat(ClientIdentity.normalise(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "unknown", "localhost", "example.com", "203.0.113", "203.0.113.7.8", "256.1.1.1",
            "01.2.3.4", "1.2.3.04", "203.0.113.7, 198.51.100.1", "203.0.113.7 198.51.100.1", "1:2", "1::2::3",
            "2001:db8::1%eth0", "[2001:db8::1]", "fe80::1%1", "::ffff:999.1.1.1", "12345::1",
            "0x7f.0.0.1", "203.0.113.7:8080", "1.2.3.4\r\nX-Evil: 1",
            "aaaa:aaaa:aaaa:aaaa:aaaa:aaaa:aaaa:aaaa:aaaa:aaaa"})
    void anythingButOneIpLiteralIsRejected(String raw) {
        assertThat(ClientIdentity.normalise(raw)).isNull();
    }

    @Test
    void aValidHeaderIsUsedOnlyWhenConfigured() {
        MockHttpServletRequest r = from("100.64.0.9");
        r.addHeader("X-Real-IP", "203.0.113.7");
        assertThat(ClientIdentity.clientIp(r, "X-Real-IP")).isEqualTo("203.0.113.7");
        assertThat(ClientIdentity.clientIp(r, "")).isEqualTo("100.64.0.9");
        assertThat(ClientIdentity.clientIp(r)).isEqualTo("100.64.0.9");
    }

    @Test
    void absentMalformedOrRepeatedHeadersFallBackToTheConnectionAddress() {
        assertThat(ClientIdentity.clientIp(from("100.64.0.9"), "X-Real-IP")).isEqualTo("100.64.0.9");
        for (String bad : new String[] {"", "garbage", "203.0.113.7, 198.51.100.1", "evil.example"}) {
            MockHttpServletRequest r = from("100.64.0.9");
            r.addHeader("X-Real-IP", bad);
            assertThat(ClientIdentity.clientIp(r, "X-Real-IP")).as(bad).isEqualTo("100.64.0.9");
        }
        MockHttpServletRequest twice = from("100.64.0.9");
        twice.addHeader("X-Real-IP", "203.0.113.7");
        twice.addHeader("X-Real-IP", "198.51.100.1");
        assertThat(ClientIdentity.clientIp(twice, "X-Real-IP")).isEqualTo("100.64.0.9");
    }

    @Test
    void forwardedForIsNeverRead() {
        MockHttpServletRequest r = from("100.64.0.9");
        r.addHeader("X-Forwarded-For", "198.51.100.1");
        assertThat(ClientIdentity.clientIp(r, "X-Real-IP")).isEqualTo("100.64.0.9");
        r.addHeader("X-Real-IP", "203.0.113.7");
        assertThat(ClientIdentity.clientIp(r, "X-Real-IP")).isEqualTo("203.0.113.7");
    }

    @Test
    void connectionAddressIsNormalisedToo() {
        assertThat(ClientIdentity.clientIp(from("::ffff:203.0.113.7"), "X-Real-IP")).isEqualTo("203.0.113.7");
        assertThat(ClientIdentity.clientIp(from(""), "X-Real-IP")).isEqualTo("unknown");
    }
}
