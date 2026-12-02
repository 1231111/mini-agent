package com.miniagent.config.cloud;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniagent.common.ErrorCode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Uses only synthetic credentials against a loopback account authority. */
class CloudMembershipClientAuthenticationTest {
    private static final String DEVICE = "fixture-device-token";
    private static final String INTERNAL = "fixture-service-key";
    private static final String BILLING = "fixture-billing-key";
    private static final String ADMIN = "fixture-admin-key";
    private final List<ObservedRequest> requests = java.util.Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private String baseUrl;
    private volatile int status = 200;
    private volatile String response = "{\"success\":true,\"data\":{\"allowed\":true,\"planCode\":\"fixture\","
            + "\"dailyLimitTokens\":100,\"usedTokens\":1,\"remainingTokens\":99,\"resetAt\":\"2026-12-03\",\"reason\":\"\"}}";

    @BeforeEach
    void startAuthority() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopAuthority() {
        if (server != null) server.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        requests.add(new ObservedRequest(exchange.getRequestURI().toString(),
                exchange.getRequestHeaders().getFirst("X-Agent-Token"),
                exchange.getRequestHeaders().getFirst("X-Account-Internal-Key"),
                exchange.getRequestHeaders().getFirst("X-Account-Billing-Key"),
                exchange.getRequestHeaders().getFirst("X-Account-Admin-Key")));
        exchange.getRequestBody().readAllBytes();
        byte[] body = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private CloudMembershipClient client(String internal, String token) {
        CloudMembershipClient client = new CloudMembershipClient(new ObjectMapper(), baseUrl, internal, 1000, 1000);
        CloudAccountIdentity identity = mock(CloudAccountIdentity.class);
        when(identity.resolve(4L)).thenReturn(new CloudAccountIdentity.Identity(4, 9001, token));
        ReflectionTestUtils.setField(client, "identities", identity);
        return client;
    }

    @Test
    void deviceAuthenticatedEntitlementReachesAuthorityWithoutAnEmptyInternalHeader() {
        CloudMembershipClient client = client("", DEVICE);
        assertThat(client.configured()).isTrue();
        assertThat(client.available()).isFalse(); // Service reporting semantics stay unchanged.
        CloudMembershipClient.EntitlementView view = client.entitlementForLocalUser(4L);
        assertThat(view.allowed()).isTrue();
        assertThat(view.remainingTokens()).isEqualTo(99);
        assertThat(requests).containsExactly(new ObservedRequest("/api/membership/entitlement?userId=9001",
                DEVICE, null, null, null));
    }

    @Test
    void missingDeviceAndServiceCredentialsRejectWithoutSendingHttp() {
        CloudMembershipClient client = client("", "  ");
        assertThatThrownBy(() -> client.entitlementForLocalUser(4L))
                .isInstanceOfSatisfying(CloudAccountException.class,
                        failure -> assertThat(failure.errorCode()).isEqualTo(ErrorCode.MEMBER_INTERNAL_KEY_MISSING));
        assertThat(requests).isEmpty();
    }

    @Test
    void serviceKeyStillAuthenticatesARequestWithoutADeviceToken() {
        CloudMembershipClient client = client(INTERNAL, null);
        assertThat(client.available()).isTrue();
        assertThat(client.entitlementForLocalUser(4L).allowed()).isTrue();
        assertThat(requests).containsExactly(new ObservedRequest("/api/membership/entitlement?userId=9001",
                null, INTERNAL, null, null));
    }

    @Test
    void invalidDeviceTokenRemainsSubjectToTheAuthorityRatherThanLocalAcceptance() {
        status = 401;
        response = "{\"success\":false,\"code\":\"AUTH.01.03\",\"message\":\"fixture token rejected\"}";
        CloudMembershipClient client = client("", DEVICE);
        assertThatThrownBy(() -> client.entitlementForLocalUser(4L))
                .isInstanceOfSatisfying(CloudAccountException.class,
                        failure -> assertThat(failure.errorCode()).isEqualTo(ErrorCode.AUTH_CLOUD_REJECTED));
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().device()).isEqualTo(DEVICE);
    }

    @Test
    void deviceIdentityCannotSubstituteForBillingOrAdministrationCredentials() {
        CloudMembershipClient client = client("", DEVICE);
        assertThatThrownBy(() -> client.reserveBudget(4L, "fixture-request", 20))
                .isInstanceOf(CloudAccountException.class).hasMessageContaining("计费凭证");
        assertThatThrownBy(() -> client.pendingBudgetReservations(4L))
                .isInstanceOf(CloudAccountException.class).hasMessageContaining("管理凭证");
        assertThatThrownBy(() -> client.reportUsage("fixture-event", 9001, 1, 1, 1, true))
                .isInstanceOf(CloudAccountException.class).hasMessageContaining("计费凭证");
        assertThat(requests).isEmpty();
    }

    @Test
    void billingRequestUsesOnlyItsTrustedCredentialEvenWhenIdentityHasADeviceToken() {
        response = "{\"success\":true,\"data\":{\"requestId\":\"fixture-request\",\"status\":\"RESERVED\","
                + "\"reservedTokens\":20,\"actualTokens\":0}}";
        CloudMembershipClient client = client("", DEVICE);
        ReflectionTestUtils.setField(client, "billingKey", BILLING);
        assertThat(client.reserveBudget(4L, "fixture-request", 20).status()).isEqualTo("RESERVED");
        assertThat(client.available()).isFalse();
        assertThat(requests).containsExactly(new ObservedRequest("/api/membership/token-budget/reserve",
                null, null, BILLING, null));
    }

    @Test
    void adminRequestUsesOnlyItsIndependentCredentialWithoutADeviceToken() {
        response = "{\"success\":true,\"data\":[]}";
        CloudMembershipClient client = client("", DEVICE);
        ReflectionTestUtils.setField(client, "adminKey", ADMIN);
        assertThat(client.pendingBudgetReservations(4L)).isEmpty();
        assertThat(requests).containsExactly(new ObservedRequest("/api/membership/admin/token-budget/pending?userId=9001",
                null, null, null, ADMIN));
    }

    @Test
    void trustedUsageRequiresAndSendsBothServiceAndBillingCredentialsWithoutDeviceIdentity() {
        response = "{\"success\":true,\"data\":null}";
        CloudMembershipClient client = client(INTERNAL, DEVICE);
        assertThatThrownBy(() -> client.reportCallUsage(Map.of("userId", 4L, "requestId", "fixture-request")))
                .isInstanceOf(CloudAccountException.class).hasMessageContaining("计费凭证");
        ReflectionTestUtils.setField(client, "billingKey", BILLING);
        client.reportCallUsage(Map.of("userId", 4L, "requestId", "fixture-request"));
        assertThat(requests).containsExactly(new ObservedRequest("/api/membership/usage/calls/record",
                null, INTERNAL, BILLING, null));

        CloudMembershipClient billingOnly = client("", DEVICE);
        ReflectionTestUtils.setField(billingOnly, "billingKey", BILLING);
        assertThatThrownBy(() -> billingOnly.reportUsage("fixture-event", 9001, 1, 1, 1, true))
                .isInstanceOf(CloudAccountException.class);
        assertThat(requests).hasSize(1);
    }

    private record ObservedRequest(String path, String device, String internal, String billing, String admin) { }
}
