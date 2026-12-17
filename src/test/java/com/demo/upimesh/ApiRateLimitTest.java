package com.demo.upimesh;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Per-IP limit on the ingest endpoint returns HTTP 429 with Retry-After and the structured error body. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ratelimit;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.ratelimit.ingest-per-ip-per-minute=3"})
@AutoConfigureMockMvc
class ApiRateLimitTest {

    @Autowired private MockMvc mvc;

    @Test
    void the_fourth_ingest_request_in_a_minute_is_429() throws Exception {
        String body = "{\"packetId\":\"p\",\"ttl\":1,\"createdAt\":1,\"ciphertext\":\"AAAA\"}";
        for (int i = 0; i < 3; i++) {
            int s = mvc.perform(post("/api/bridge/ingest").contentType("application/json").content(body))
                    .andReturn().getResponse().getStatus();
            assertNotEquals(429, s, "request " + i + " is within the limit");
        }
        MvcResult limited = mvc.perform(post("/api/bridge/ingest").contentType("application/json").content(body)).andReturn();
        assertEquals(429, limited.getResponse().getStatus());
        assertNotNull(limited.getResponse().getHeader("Retry-After"));
        assertTrue(limited.getResponse().getContentAsString().contains("\"code\":\"RATE_LIMITED\""));
    }

    @Test
    void health_checks_are_never_throttled() throws Exception {
        for (int i = 0; i < 20; i++) {
            assertEquals(200, mvc.perform(get("/api/health")).andReturn().getResponse().getStatus());
        }
    }
}
