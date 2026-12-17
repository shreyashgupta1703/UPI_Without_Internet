package com.demo.upimesh;

import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.DemoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.UUID;

import static com.demo.upimesh.TestFixtures.newAccount;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level behaviour: authorization of admin endpoints, structured errors without internals,
 * status-code mapping of the ingest endpoint, and the retry lookup.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:apisec;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.security.admin-token=test-admin-token-0123456789abcdef"})
@AutoConfigureMockMvc
class ApiSecurityTest {

    private static final String TOKEN = "test-admin-token-0123456789abcdef";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private DemoService demo;

    // ------------------------------------------------------------ authorization

    @Test
    void admin_endpoints_require_the_token() throws Exception {
        for (String path : new String[]{"/api/accounts", "/api/transactions", "/api/audit", "/api/metrics", "/api/mesh/state"}) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("X-Admin-Token", "wrong-token-wrong-token")).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("X-Admin-Token", TOKEN)).andExpect(status().isOk());
        }
        mvc.perform(post("/api/mesh/reset")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/demo/send").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }

    @Test
    void public_endpoints_stay_open() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
        mvc.perform(get("/api/server-key")).andExpect(status().isOk());
    }

    @Test
    void path_tricks_do_not_bypass_the_token() throws Exception {
        for (String path : new String[]{"/api//accounts", "/api/accounts;x=1", "/api/./accounts"}) {
            int s = mvc.perform(get(path)).andReturn().getResponse().getStatus();
            assertTrue(s == 401 || s == 404 || s == 400, path + " must not be served without a token, got " + s);
        }
    }

    // ------------------------------------------------------------ error handling

    @Test
    void errors_are_structured_and_leak_nothing() throws Exception {
        MvcResult r = mvc.perform(get("/api/accounts")).andReturn();
        String body = r.getResponse().getContentAsString();
        assertTrue(body.contains("\"code\":\"UNAUTHORIZED\""));
        assertTrue(body.contains("\"requestId\""));
        assertNoInternals(body);
        assertNotNull(r.getResponse().getHeader("X-Request-Id"));
    }

    @Test
    void malformed_json_is_400() throws Exception {
        MvcResult r = mvc.perform(post("/api/bridge/ingest").contentType("application/json").content("{not json"))
                .andExpect(status().isBadRequest()).andReturn();
        assertTrue(r.getResponse().getContentAsString().contains("MALFORMED_REQUEST"));
        assertNoInternals(r.getResponse().getContentAsString());
    }

    @Test
    void validation_failure_is_422_and_names_fields_only() throws Exception {
        MvcResult r = mvc.perform(post("/api/bridge/ingest").contentType("application/json")
                        .content("{\"packetId\":\"p\",\"ttl\":1,\"createdAt\":1}"))
                .andExpect(status().isUnprocessableEntity()).andReturn();
        String body = r.getResponse().getContentAsString();
        assertTrue(body.contains("VALIDATION_FAILED"));
        assertTrue(body.contains("ciphertext"));
    }

    @Test
    void wrong_method_is_405_unknown_path_is_404_bad_header_is_400() throws Exception {
        mvc.perform(get("/api/bridge/ingest")).andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/api/does-not-exist").header("X-Admin-Token", TOKEN)).andExpect(status().isNotFound());
        mvc.perform(post("/api/bridge/ingest").header("X-Hop-Count", "abc").contentType("application/json")
                .content("{}")).andExpect(status().isBadRequest());
    }

    @Test
    void client_supplied_request_id_is_echoed_only_if_safe() throws Exception {
        MvcResult ok = mvc.perform(get("/api/health").header("X-Request-Id", "trace-12345678")).andReturn();
        assertEquals("trace-12345678", ok.getResponse().getHeader("X-Request-Id"));
        MvcResult bad = mvc.perform(get("/api/health").header("X-Request-Id", "x y\tz")).andReturn();
        assertNotEquals("x y\tz", bad.getResponse().getHeader("X-Request-Id"));
    }

    // ------------------------------------------------------------ ingest status codes

    private MvcResult ingest(MeshPacket p) throws Exception {
        return mvc.perform(post("/api/bridge/ingest").contentType("application/json")
                .header("X-Bridge-Node-Id", "bridge-http").header("X-Hop-Count", "2")
                .content(json.writeValueAsString(p))).andReturn();
    }

    @Test
    void ingest_maps_outcomes_to_http_status_codes() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        String nonce = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();

        MeshPacket good = demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), nonce, now), 5);
        MvcResult settled = ingest(good);
        assertEquals(200, settled.getResponse().getStatus());
        assertTrue(settled.getResponse().getContentAsString().contains("\"outcome\":\"SETTLED\""));

        MvcResult dup = ingest(good);                                   // retry of the same request
        assertEquals(200, dup.getResponse().getStatus());
        assertTrue(dup.getResponse().getContentAsString().contains("DUPLICATE_DROPPED"));

        MeshPacket conflict = demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("99.00"), nonce, now), 5);
        assertEquals(409, ingest(conflict).getResponse().getStatus());   // same payment id, different content

        PaymentInstruction forged = new PaymentInstruction(a.getVpa(), b.getVpa(), new BigDecimal("1.00"), null,
                UUID.randomUUID().toString(), now);
        forged.setSignature(PaymentSigner.sign(forged, PaymentSigner.generateKeyPair().getPrivate()));
        assertEquals(401, ingest(demo.wrap(forged, 5)).getResponse().getStatus());

        MeshPacket stale = demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("1.00"),
                UUID.randomUUID().toString(), now - 3L * 86_400_000L), 5);
        assertEquals(422, ingest(stale).getResponse().getStatus());

        MeshPacket garbage = demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("1.00"),
                UUID.randomUUID().toString(), now), 5);
        garbage.setCiphertext("AAAA" + garbage.getCiphertext().substring(4));
        assertEquals(400, ingest(garbage).getResponse().getStatus());
    }

    @Test
    void lost_response_can_be_resolved_by_looking_up_the_packet() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5);
        MvcResult r = ingest(p);
        String hash = json.readTree(r.getResponse().getContentAsString()).get("packetHash").asText();

        MvcResult lookup = mvc.perform(get("/api/transactions/by-packet/" + hash)).andExpect(status().isOk()).andReturn();
        String body = lookup.getResponse().getContentAsString();
        assertTrue(body.contains("SETTLED"));
        assertFalse(body.contains(a.getVpa()), "lookup must not reveal accounts");

        mvc.perform(get("/api/transactions/by-packet/" + "0".repeat(64))).andExpect(status().isNotFound());
    }

    private static void assertNoInternals(String body) {
        for (String leak : new String[]{"Exception", "org.springframework", "com.demo", ".java", "SQL", "stackTrace", "at java."}) {
            assertFalse(body.contains(leak), "response leaks '" + leak + "': " + body);
        }
    }
}
