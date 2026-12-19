package com.demo.upimesh;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Failed-attempt limiting with lockout: guessing the admin token gets the caller locked out (429). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:adminlock;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.security.admin-token=test-admin-token-0123456789abcdef",
        "upi.ratelimit.admin-failures-before-lockout=3"})
@AutoConfigureMockMvc
class ApiAdminLockoutTest {

    @Autowired private MockMvc mvc;

    @Test
    void repeated_wrong_tokens_lock_the_client_out_even_for_the_correct_token() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertEquals(401, mvc.perform(get("/api/accounts").header("X-Admin-Token", "guess-" + i + "-xxxxxxxxxxxxxxxx"))
                    .andReturn().getResponse().getStatus());
        }
        MvcResult locked = mvc.perform(get("/api/accounts").header("X-Admin-Token", "test-admin-token-0123456789abcdef")).andReturn();
        assertEquals(429, locked.getResponse().getStatus());
        assertNotNull(locked.getResponse().getHeader("Retry-After"));
        assertTrue(locked.getResponse().getContentAsString().contains("RATE_LIMITED"));

        // Regression: the lockout must protect EVERY admin endpoint, not only the first ones that were listed.
        for (String path : new String[]{"/api/audit", "/api/metrics", "/api/transactions"}) {
            MvcResult r = mvc.perform(get(path).header("X-Admin-Token", "test-admin-token-0123456789abcdef")).andReturn();
            assertEquals(429, r.getResponse().getStatus(), path + " must also honour the lockout");
        }
    }
}
