package dev.weft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.sun.net.httpserver.HttpServer;
import dev.weft.support.AbstractEndToEndIT;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Full-stack OAuth2 resource-server mode ({@code weft.security.mode=jwt}): Boot builds a
 * Nimbus {@code JwtDecoder} from a test JWKS endpoint, the resource-server filter validates
 * real RS256 bearer tokens, {@code WeftJwtAuthenticationConverter} maps {@code roles} /
 * {@code groups} / {@code scope} claims to authorities, and the resulting identity drives
 * endpoint gates, approval roles, and separation of duties over HTTP.
 */
@TestPropertySource(properties = "weft.security.mode=jwt")
class JwtSecurityIT extends AbstractEndToEndIT {

    private static final String KEY_ID = "weft-test-key";
    private static final RSAKey SIGNING_KEY;
    private static final JwtEncoder ENCODER;
    private static final HttpServer JWKS_SERVER;

    static {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            SIGNING_KEY = new RSAKey.Builder((RSAPublicKey) pair.getPublic())
                    .privateKey((RSAPrivateKey) pair.getPrivate())
                    .keyID(KEY_ID)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(com.nimbusds.jose.JWSAlgorithm.RS256)
                    .build();
            ENCODER = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(SIGNING_KEY)));

            byte[] jwks = new JWKSet(SIGNING_KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            JWKS_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            JWKS_SERVER.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
                exchange.close();
            });
            JWKS_SERVER.start();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void jwtProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://127.0.0.1:" + JWKS_SERVER.getAddress().getPort() + "/jwks");
    }

    @AfterAll
    static void stopJwksServer() {
        JWKS_SERVER.stop(0);
    }

    @Autowired
    TestRestTemplate rest;

    private static String token(String subject, Map<String, Object> claims) {
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .subject(subject)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        claims.forEach(builder::claim);
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(KEY_ID).build();
        return ENCODER.encode(JwtEncoderParameters.from(header, builder.build())).getTokenValue();
    }

    private static HttpHeaders headers(String bearer, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return headers;
    }

    private static Map<String, Object> refundInput(int amount) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("orderId", "ORD-1042");
        input.put("customerName", "Aarav Sharma");
        input.put("amount", amount);
        input.put("message", "The headphones are faulty. Please refund.");
        input.put("fault", "none");
        return input;
    }

    private ResponseEntity<JsonNode> getAs(String path, String bearer) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(bearer, null)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> postRun(String bearer, Map<String, Object> input, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workflow", "refund-triage");
        body.put("input", input);
        return rest.exchange("/api/runs", HttpMethod.POST, new HttpEntity<>(body, headers(bearer, key)),
                JsonNode.class);
    }

    private ResponseEntity<JsonNode> decide(String bearer, String runId, String stepId, String decision,
                                            String comment) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("comment", comment);
        return rest.exchange("/api/runs/" + runId + "/steps/" + stepId + "/decision", HttpMethod.POST,
                new HttpEntity<>(body, headers(bearer, null)), JsonNode.class);
    }

    private JsonNode awaitStatus(String bearer, String runId, String expected, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            ResponseEntity<JsonNode> response = getAs("/api/runs/" + runId, bearer);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            last = response.getBody();
            if (expected.equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(40);
        }
        fail("Run " + runId + " did not reach " + expected + " within " + timeout + "; last state: " + last);
        return null;
    }

    private static JsonNode step(JsonNode run, String key) {
        for (JsonNode step : run.path("steps")) {
            if (key.equals(step.path("stepKey").asText()) || key.equals(step.path("key").asText())) {
                return step;
            }
        }
        return null;
    }

    @Test
    void bearerTokensAreValidatedAndClaimsMapToEndpointRoles() throws Exception {
        // No token and a malformed token both get the JSON 401 envelope (no Basic challenge in JWT mode).
        ResponseEntity<JsonNode> anonymous = getAs("/api/runs", null);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);
        assertThat(anonymous.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(anonymous.getBody().path("requestId").asText()).isNotBlank();
        assertThat(anonymous.getHeaders().getFirst("WWW-Authenticate")).isNull();

        ResponseEntity<JsonNode> malformed = getAs("/api/runs", "not-a-jwt");
        assertThat(malformed.getStatusCode().value()).isEqualTo(401);
        assertThat(malformed.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");

        // roles claim -> ROLE_RUNNER -> allowed to submit; subject becomes createdBy.
        String alice = token("alice", Map.of("roles", List.of("RUNNER")));
        ResponseEntity<JsonNode> aliceRun = postRun(alice, refundInput(199), "jwt-alice-" + UUID.randomUUID());
        assertThat(aliceRun.getStatusCode().value()).as("alice submit: %s", aliceRun.getBody()).isEqualTo(201);
        assertThat(aliceRun.getBody().path("createdBy").asText()).isEqualTo("alice");
        awaitStatus(alice, aliceRun.getBody().path("id").asText(), "SUCCEEDED", Duration.ofSeconds(15));

        // groups claim also maps to roles.
        String gina = token("gina", Map.of("groups", List.of("runner")));
        ResponseEntity<JsonNode> ginaRun = postRun(gina, refundInput(199), "jwt-gina-" + UUID.randomUUID());
        assertThat(ginaRun.getStatusCode().value()).as("gina submit: %s", ginaRun.getBody()).isEqualTo(201);
        assertThat(ginaRun.getBody().path("createdBy").asText()).isEqualTo("gina");
        awaitStatus(gina, ginaRun.getBody().path("id").asText(), "SUCCEEDED", Duration.ofSeconds(15));

        // scope claim maps to roles too.
        String scott = token("scott", Map.of("scope", "RUNNER"));
        ResponseEntity<JsonNode> scottRun = postRun(scott, refundInput(199), "jwt-scott-" + UUID.randomUUID());
        assertThat(scottRun.getStatusCode().value()).as("scott submit: %s", scottRun.getBody()).isEqualTo(201);
        assertThat(scottRun.getBody().path("createdBy").asText()).isEqualTo("scott");
        awaitStatus(scott, scottRun.getBody().path("id").asText(), "SUCCEEDED", Duration.ofSeconds(15));

        // Authenticated but without RUNNER/ADMIN: URL gate answers 403 FORBIDDEN.
        String financeOnly = token("finance-only", Map.of("roles", List.of("FINANCE")));
        ResponseEntity<JsonNode> deniedSubmit = postRun(financeOnly, refundInput(199), "jwt-fin-" + UUID.randomUUID());
        assertThat(deniedSubmit.getStatusCode().value()).isEqualTo(403);
        assertThat(deniedSubmit.getBody().path("error").path("code").asText()).isEqualTo("FORBIDDEN");

        // Prometheus requires ADMIN; an authenticated RUNNER is forbidden, ADMIN succeeds.
        ResponseEntity<JsonNode> runnerMetrics = getAs("/actuator/prometheus", alice);
        assertThat(runnerMetrics.getStatusCode().value()).isEqualTo(403);
        assertThat(runnerMetrics.getBody().path("error").path("code").asText()).isEqualTo("FORBIDDEN");
        String admin = token("ops-admin", Map.of("roles", List.of("ADMIN")));
        ResponseEntity<String> adminMetrics = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers(admin, null)), String.class);
        assertThat(adminMetrics.getStatusCode().value()).isEqualTo(200);
        assertThat(adminMetrics.getBody()).contains("weft_approvals_pending");
    }

    @Test
    void jwtIdentityDrivesApprovalRolesQuorumAndSeparationOfDuties() throws Exception {
        String alice = token("alice", Map.of("roles", List.of("RUNNER")));
        ResponseEntity<JsonNode> created = postRun(alice, refundInput(1499), "jwt-approval-" + UUID.randomUUID());
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody().path("createdBy").asText()).isEqualTo("alice");
        String runId = created.getBody().path("id").asText();

        JsonNode waiting = awaitStatus(alice, runId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        String approvalStepId = step(waiting, "approval").path("id").asText();

        // alice has RUNNER only: no REVIEWER/FINANCE role -> 403 ROLE_REQUIRED.
        ResponseEntity<JsonNode> ineligible = decide(alice, runId, approvalStepId, "approve", "self");
        assertThat(ineligible.getStatusCode().value()).isEqualTo(403);
        assertThat(ineligible.getBody().path("error").path("code").asText()).isEqualTo("ROLE_REQUIRED");

        // bob's ROLE_REVIEWER (from roles claim) records the first of two approvals.
        String bob = token("bob", Map.of("roles", List.of("RUNNER", "REVIEWER")));
        ResponseEntity<JsonNode> first = decide(bob, runId, approvalStepId, "approve", "Looks right");
        assertThat(first.getStatusCode().value()).as("bob vote: %s", first.getBody()).isEqualTo(200);
        assertThat(first.getBody().path("status").asText()).isEqualTo("WAITING_APPROVAL");
        JsonNode approval = step(first.getBody(), "approval");
        assertThat(approval.path("approvalDecisions")).hasSize(1);
        assertThat(approval.path("approvalDecisions").get(0).path("subject").asText()).isEqualTo("bob");
        List<String> votedRoles = new java.util.ArrayList<>();
        approval.path("approvalDecisions").get(0).path("roles").forEach(n -> votedRoles.add(n.asText()));
        assertThat(votedRoles).containsExactlyInAnyOrder("REVIEWER", "RUNNER");

        // carol's ROLE_FINANCE completes the quorum; the run proceeds to refund and completes.
        String carol = token("carol", Map.of("roles", List.of("FINANCE")));
        ResponseEntity<JsonNode> second = decide(carol, runId, approvalStepId, "approve", "Budget ok");
        assertThat(second.getStatusCode().value()).as("carol vote: %s", second.getBody()).isEqualTo(200);
        JsonNode done = awaitStatus(alice, runId, "SUCCEEDED", Duration.ofSeconds(15));
        JsonNode approvalDone = step(done, "approval");
        assertThat(approvalDone.path("approvedBy").asText()).isEqualTo("carol");
        assertThat(approvalDone.path("output").path("approvers")).hasSize(2);
        assertThat(approvalDone.path("output").path("approvers").get(0).asText()).isEqualTo("bob");
        assertThat(approvalDone.path("output").path("approvers").get(1).asText()).isEqualTo("carol");
        assertThat(jdbc.sql("SELECT count(*) FROM demo_refunds WHERE idempotency_key = ?")
                .param(runId + ":issue_refund").query(Long.class).single()).isEqualTo(1);

        // bob submits their own run as RUNNER; SoD blocks bob from approving it using the JWT subject.
        ResponseEntity<JsonNode> bobRun = postRun(bob, refundInput(1499), "jwt-sod-" + UUID.randomUUID());
        assertThat(bobRun.getStatusCode().value()).isEqualTo(201);
        assertThat(bobRun.getBody().path("createdBy").asText()).isEqualTo("bob");
        String ownRunId = bobRun.getBody().path("id").asText();
        JsonNode bobWaiting = awaitStatus(bob, ownRunId, "WAITING_APPROVAL", Duration.ofSeconds(20));
        String ownApprovalStepId = step(bobWaiting, "approval").path("id").asText();

        ResponseEntity<JsonNode> selfApproval = decide(bob, ownRunId, ownApprovalStepId, "approve", "my own run");
        assertThat(selfApproval.getStatusCode().value()).isEqualTo(403);
        assertThat(selfApproval.getBody().path("error").path("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");
        assertThat(step(getAs("/api/runs/" + ownRunId, bob).getBody(), "approval").path("approvalDecisions"))
                .isEmpty();
    }
}
