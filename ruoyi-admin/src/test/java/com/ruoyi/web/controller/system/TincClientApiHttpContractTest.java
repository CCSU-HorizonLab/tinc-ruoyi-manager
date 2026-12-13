package com.ruoyi.web.controller.system;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.client.TincClientNetworkResolver;
import com.ruoyi.tinc.client.TincClientLoginService;
import com.ruoyi.tinc.client.TincClientRouteSnapshot;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_network.service.ITincNetworkMangeService;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.service.ITincNodeMangeService;
import com.ruoyi.tinc_server.service.IMangeServerService;
import com.ruoyi.tinc_server.domain.MangeServer;
import com.ruoyi.common.utils.RsaUtils;
import com.ruoyi.common.tinc.runtime.TincNetworkStatus;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Spring MVC HTTP/JSON contract with isolated in-memory member fixtures. */
class TincClientApiHttpContractTest {
    private final ITincNodeMangeService nodes = mock(ITincNodeMangeService.class);
    private final ITincNetworkMangeService networks = mock(ITincNetworkMangeService.class);
    private final TincClientSessionStore sessions = mock(TincClientSessionStore.class);
    private final TincClientLoginLimiter limiter = mock(TincClientLoginLimiter.class);
    private final IMangeServerService servers = mock(IMangeServerService.class);
    private final TincRuntimeRouter runtime = mock(TincRuntimeRouter.class);
    private MockMvc http;
    private TincNodeMange self;
    private TincNodeMange peer;
    private final AtomicReference<java.util.List<TincNodeMange>> members = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        self = node(5L, "client_a", "10.0.11.211");
        self.setAccessCode("TL-7K9M-2Q4F");
        peer = node(6L, "client_b", "10.0.11.212");
        members.set(Arrays.asList(self, peer));
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L);
        network.setNetworkName("new_network");
        network.setSegment("10.0.11");
        when(nodes.selectByAccessCode("TL-7K9M-2Q4F")).thenReturn(self);
        when(nodes.verifyClientPassword(eq(self), anyString())).thenReturn(true);
        when(nodes.selectByNodeNameExact("client_a")).thenReturn(Collections.singletonList(self));
        when(nodes.selectTincNodeMangeList(any())).thenAnswer(call -> members.get());
        when(nodes.updateClientStatus(5L, null, "在线")).thenReturn(1);
        when(networks.selectTincNetworkMangeById(8L)).thenReturn(network);
        when(sessions.issue(5L)).thenReturn("integration-test-token");
        when(sessions.isValid(5L, "integration-test-token")).thenReturn(true);
        when(sessions.renew(5L, "integration-test-token")).thenReturn(true);
        when(limiter.consume(anyString())).thenReturn(0L);

        TincClientRouteSnapshot routeSnapshot = new TincClientRouteSnapshot(nodes);
        TincClientApiController controller = new TincClientApiController();
        ReflectionTestUtils.setField(controller, "nodeMangeService", nodes);
        TincClientNetworkResolver resolver = new TincClientNetworkResolver(networks);
        ReflectionTestUtils.setField(controller, "networkResolver", resolver);
        ReflectionTestUtils.setField(controller, "mangeServerService", servers);
        ReflectionTestUtils.setField(controller, "tincRuntimeRouter", runtime);
        ReflectionTestUtils.setField(controller, "sessionStore", sessions);
        ReflectionTestUtils.setField(controller, "loginService",
                new TincClientLoginService(nodes, resolver, routeSnapshot, limiter, sessions));
        ReflectionTestUtils.setField(controller, "routeSnapshot", routeSnapshot);
        http = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void actualLoginAndKeepaliveHttpJsonPreserveLegacyFieldsAndRevision() throws Exception {
        MvcResult loginResponse = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accessCode\":\"TL-7K9M-2Q4F\",\"password\":\"test-password\"}"))
                .andExpect(status().isOk()).andReturn();
        JSONObject login = body(loginResponse);
        assertEquals(1, login.getIntValue("status"));
        assertEquals("client_a", login.getString("sid"));
        assertEquals("TL-7K9M-2Q4F", login.getString("access_code"));
        assertEquals("integration-test-token", login.getString("token"));
        assertEquals("new_network", login.getString("net_name"));
        assertEquals(8, login.getIntValue("network_id"));
        assertEquals(5, login.getIntValue("node_id"));
        assertEquals("10.0.11.211", login.getString("node_ip"));
        assertEquals("登录成功", login.getString("msg"));
        assertRoutesAndRevision(login, "10.0.11.1/32", "10.0.11.212/32");
        assertEquals(120, login.getIntValue("route_lease_seconds"));
        System.out.println("PHASE1C_LOGIN_JSON=" + login.toJSONString().replace("integration-test-token", "<redacted>"));

        MvcResult keepaliveResponse = http.perform(post("/api/tinc/client/keepalive")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sid\":\"client_a\",\"token\":\"integration-test-token\"}"))
                .andExpect(status().isOk()).andReturn();
        assertEquals("no-store", keepaliveResponse.getResponse().getHeader("Cache-Control"));
        java.util.UUID.fromString(keepaliveResponse.getResponse().getHeader("X-Tinc-Request-Id"));
        JSONObject keepalive = body(keepaliveResponse);
        assertEquals("success", keepalive.getString("status"));
        assertEquals("心跳成功", keepalive.getString("msg"));
        assertRoutesAndRevision(keepalive, "10.0.11.1/32", "10.0.11.212/32");
        assertEquals(login.getString("route_revision"), keepalive.getString("route_revision"));
        System.out.println("PHASE1C_KEEPALIVE_JSON=" + keepalive.toJSONString());
    }

    @Test
    void httpRejectsInvalidRevokedAndUnavailableSessionsWithoutNewLease() throws Exception {
        String request = "{\"sid\":\"client_a\",\"token\":\"bad-token\"}";
        JSONObject invalid = response(request, 401);
        assertEquals("CLIENT_TOKEN_INVALID", invalid.getString("code"));
        assertNoLease(invalid);

        when(sessions.isRevoked("bad-token")).thenReturn(true);
        JSONObject revoked = response(request, 410);
        assertEquals("CLIENT_NODE_REVOKED", revoked.getString("code"));
        assertNoLease(revoked);

        when(sessions.isRevoked("bad-token")).thenThrow(new IllegalStateException("Redis offline"));
        JSONObject unavailable = response(request, 503);
        assertEquals("CLIENT_KEEPALIVE_FAILED", unavailable.getString("code"));
        assertNoLease(unavailable);
        verify(sessions, never()).renew(eq(5L), eq("bad-token"));
    }

    @Test
    void keepaliveRejectsJsonNullWithStableErrorAndRequestId() throws Exception {
        MvcResult result = http.perform(post("/api/tinc/client/keepalive")
                .contentType(MediaType.APPLICATION_JSON).content("null"))
                .andExpect(status().isBadRequest()).andReturn();

        assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        java.util.UUID.fromString(result.getResponse().getHeader("X-Tinc-Request-Id"));
        JSONObject error = body(result);
        assertEquals("CLIENT_REQUEST_INVALID", error.getString("code"));
        assertNoLease(error);
        verifyNoInteractions(nodes, networks);
        verify(sessions, never()).renew(anyLong(), anyString());
    }

    @Test
    void revokedMemberChangesAuthenticatedHttpRouteSnapshot() throws Exception {
        String request = "{\"sid\":\"client_a\",\"token\":\"integration-test-token\"}";
        JSONObject before = response(request, 200);
        assertRoutesAndRevision(before, "10.0.11.1/32", "10.0.11.212/32");
        peer.setStatus("已撤销");
        JSONObject after = response(request, 200);
        assertRoutesAndRevision(after, "10.0.11.1/32");
        assertNotEquals(before.getString("route_revision"), after.getString("route_revision"));
        members.set(Collections.singletonList(self));
        assertEquals(after.getString("route_revision"), response(request, 200).getString("route_revision"));
    }

    @Test
    void loginPreservesRetryHeaderAndBudgetWhenUsingAccessCodeAlias() throws Exception {
        when(limiter.consume("access:TL-7K9M-2Q4F")).thenReturn(39L);
        MvcResult result = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"access_code\":\" tl-7k9m-2q4f \",\"password\":\"test\"}"))
                .andExpect(status().isTooManyRequests()).andReturn();
        assertEquals("39", result.getResponse().getHeader("Retry-After"));
        assertEquals(39, body(result).getIntValue("retry_after"));
        assertLoginDenied(result, "CLIENT_LOGIN_RATE_LIMITED");
        verifyNoInteractions(nodes, networks, sessions);
    }

    @Test
    void loginDoesNotFallBackToValidSidAfterInvalidAccessCode() throws Exception {
        MvcResult result = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accessCode\":\"unknown\",\"sid\":\"client_a\",\"password\":\"test\"}"))
                .andExpect(status().isOk()).andReturn();
        assertLoginDenied(result, "CLIENT_CREDENTIAL_INVALID");
        verify(nodes, never()).selectByNodeNameExact(anyString());
        verifyNoInteractions(networks, sessions);
    }

    @Test
    void revokedLoginReturnsGoneBeforeNetworkQuery() throws Exception {
        self.setStatus("已撤销");
        MvcResult result = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"sid\":\"client_a\",\"password\":\"test\"}"))
                .andExpect(status().isGone()).andReturn();
        assertLoginDenied(result, "CLIENT_NODE_REVOKED");
        verifyNoInteractions(networks, sessions);
    }

    private static void assertLoginDenied(MvcResult result, String code) {
        assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        JSONObject error = body(result);
        assertEquals(0, error.get("status"));
        assertEquals(code, error.getString("code"));
        assertFalse(error.containsKey("token"));
        assertFalse(error.containsKey("allowed_routes"));
        assertFalse(error.containsKey("route_revision"));
        assertFalse(error.containsKey("route_lease_seconds"));
    }

    @Test
    void loginRouteQueryFailureReturns503WithoutTokenOrLease() throws Exception {
        when(nodes.selectTincNodeMangeList(any())).thenThrow(new IllegalStateException("isolated query failure"));
        MvcResult result = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accessCode\":\"TL-7K9M-2Q4F\",\"password\":\"test-password\"}"))
                .andExpect(status().isServiceUnavailable()).andReturn();
        JSONObject error = body(result);
        assertEquals(0, error.getIntValue("status"));
        assertEquals("CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE", error.getString("code"));
        assertFalse(error.containsKey("token"));
        assertFalse(error.containsKey("allowed_routes"));
        assertFalse(error.containsKey("route_revision"));
        assertFalse(error.containsKey("route_lease_seconds"));
        verify(sessions, never()).issue(anyLong());
    }

    @Test
    void loginRejectsJsonNullWithoutInvokingAuthenticationServices() throws Exception {
        MvcResult result = http.perform(post("/api/tinc/client/login")
                .contentType(MediaType.APPLICATION_JSON).content("null"))
                .andExpect(status().isBadRequest()).andReturn();

        assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        JSONObject error = body(result);
        assertEquals(0, error.getIntValue("status"));
        assertEquals("CLIENT_REQUEST_INVALID", error.getString("code"));
        assertFalse(error.containsKey("token"));
        assertFalse(error.containsKey("allowed_routes"));
        assertFalse(error.containsKey("route_revision"));
        assertFalse(error.containsKey("route_lease_seconds"));
        verifyNoInteractions(nodes, networks, limiter);
        verify(sessions, never()).issue(anyLong());
    }

    @Test
    void configDownloadRejectsMissingOrNullBodyWithoutInspectingNodeOrRuntime() throws Exception {
        for (String requestBody : Arrays.asList("null", "")) {
            MvcResult result = http.perform(post("/api/tinc/client/config/download")
                    .contentType(MediaType.APPLICATION_JSON).content(requestBody))
                    .andExpect(status().isBadRequest()).andReturn();

            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            assertTrue(result.getResponse().getContentType().startsWith("application/json"));
            JSONObject error = body(result);
            assertEquals("CLIENT_REQUEST_INVALID", error.getString("code"));
            assertEquals("请求体必须为 JSON 对象", error.getString("msg"));
            assertEquals(2, error.size());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void statusUpdateRejectsMissingOrNullBodyWithoutChangingNodeState() throws Exception {
        for (String requestBody : Arrays.asList("null", "")) {
            MvcResult result = http.perform(post("/api/tinc/client/status/update")
                    .contentType(MediaType.APPLICATION_JSON).content(requestBody))
                    .andExpect(status().isBadRequest()).andReturn();

            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            JSONObject error = body(result);
            assertEquals("error", error.getString("status"));
            assertEquals("CLIENT_REQUEST_INVALID", error.getString("code"));
            assertEquals("请求体必须为 JSON 对象", error.getString("msg"));
            assertEquals(3, error.size());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void whitespaceBodiesAreRejectedBeforeBusinessServices() throws Exception {
        for (String path : Arrays.asList("/config/download", "/status/update")) {
            http.perform(post("/api/tinc/client" + path)
                    .contentType(MediaType.APPLICATION_JSON).content(" \t\r\n"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void invalidClientKeysAreRejectedWithoutAccessingGateway() throws Exception {
        String publicKey = configureGatewayHostFixture();
        for (String content : Arrays.asList(null, "", "not-a-key",
                "Subnet = 10.0.11.212/32\n\n" + publicKey,
                "Subnet = 10.0.11.211/32\n\n-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----",
                "Subnet = 10.0.11.211/32\n\n-----BEGIN RSA PUBLIC KEY-----\nAAAA\n-----END RSA PUBLIC KEY-----")) {
            JSONObject request = new JSONObject();
            request.put("sid", "client_a");
            request.put("token", "integration-test-token");
            request.put("action", "exchangeFile");
            request.put("content", content);
            MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                    .contentType(MediaType.APPLICATION_JSON).content(request.toJSONString()))
                    .andExpect(status().isBadRequest()).andReturn();
            assertEquals("CLIENT_PUBLIC_KEY_INVALID", body(result).getString("code"));
            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        }
        verifyNoInteractions(servers, runtime);
        verify(nodes, never()).markClientConfigured(anyLong());
    }

    @Test
    void keyValidationDoesNotOverrideInvalidOrRevokedSessionErrors() throws Exception {
        String request = "{\"sid\":\"client_a\",\"token\":\"bad-token\",\"action\":\"exchangeFile\",\"content\":\"not-a-key\"}";
        MvcResult invalid = http.perform(post("/api/tinc/client/key/upload")
                .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isUnauthorized()).andReturn();
        assertEquals("CLIENT_TOKEN_INVALID", body(invalid).getString("code"));
        when(sessions.isRevoked("bad-token")).thenReturn(true);
        MvcResult revoked = http.perform(post("/api/tinc/client/key/upload")
                .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isGone()).andReturn();
        assertEquals("CLIENT_NODE_REVOKED", body(revoked).getString("code"));
        verifyNoInteractions(networks, servers, runtime);
        verify(nodes, never()).markClientConfigured(anyLong());
    }

    @Test
    void invalidGatewayPortsBlockDownloadAndKeyExchangeBeforePeerWrite() throws Exception {
        String publicKey = configureGatewayHostFixture();
        for (String port : Arrays.asList("+600", "６００", "٦٠٠", "0", "65536", "-1", "600 ")) {
            when(runtime.readServerMaster(any(), eq("new_network"))).thenReturn(
                    "Address = 203.0.113.10\nPort = " + port + "\nSubnet = 10.0.11.1/32\n\n" + publicKey);
            for (String path : Arrays.asList("/config/download", "/key/upload")) {
                JSONObject request = new JSONObject();
                request.put("sid", "client_a");
                request.put("token", "integration-test-token");
                request.put("action", "exchangeFile");
                request.put("content", "Subnet = 10.0.11.211/32\n\n" + publicKey);
                MvcResult result = http.perform(post("/api/tinc/client" + path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request.toJSONString()))
                        .andExpect(status().isServiceUnavailable()).andReturn();
                assertEquals("GATEWAY_HOST_UNAVAILABLE", body(result).getString("code"));
                assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            }
        }
        verify(runtime, never()).upsertPeer(any(), anyString(), any());
        verify(nodes, never()).markClientConfigured(anyLong());
    }

    @Test
    void gatewayAsciiPortBoundariesRemainDownloadable() throws Exception {
        String publicKey = configureGatewayHostFixture();
        for (String port : Arrays.asList("1", "600", "65535")) {
            when(runtime.readServerMaster(any(), eq("new_network"))).thenReturn(
                    "Address = 203.0.113.10\nPort = " + port + "\nSubnet = 10.0.11.1/32\n\n" + publicKey);
            MvcResult result = http.perform(post("/api/tinc/client/config/download")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"sid\":\"client_a\",\"token\":\"integration-test-token\"}"))
                    .andExpect(status().isOk()).andReturn();
            assertEquals("application/zip", result.getResponse().getContentType());
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                    new java.io.ByteArrayInputStream(result.getResponse().getContentAsByteArray()))) {
                assertEquals("new_network/tinc.conf", zip.getNextEntry().getName());
                assertEquals("new_network/hosts/server_master", zip.getNextEntry().getName());
                java.io.ByteArrayOutputStream host = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int count;
                while ((count = zip.read(buffer)) != -1) host.write(buffer, 0, count);
                assertTrue(new String(host.toByteArray(), StandardCharsets.UTF_8).contains("Port = " + port + "\n"));
                assertNull(zip.getNextEntry());
            }
        }
    }

    private String configureGatewayHostFixture() {
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L);
        network.setNetworkName("new_network");
        network.setServerId(3L);
        when(networks.selectTincNetworkMangeById(8L)).thenReturn(network);
        MangeServer server = new MangeServer();
        server.setId(3L);
        server.setServerIp("203.0.113.10");
        when(servers.selectMangeServerById(3L)).thenReturn(server);
        TincNetworkStatus ready = new TincNetworkStatus();
        ready.setReadiness("READY");
        when(runtime.inspectNetwork(server, "new_network")).thenReturn(ready);
        return RsaUtils.generateKeys().get("publicKey");
    }

    @Test
    void keyUploadRejectsWildcardAndNonJsonMediaTypesBeforeBusinessServices() throws Exception {
        for (String contentType : Arrays.asList("*/*", "application/*", "application/*+json",
                "text/plain", "application/octet-stream", "application/problem+json")) {
            MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                    .contentType(contentType).content("{}"))
                    .andExpect(status().isUnsupportedMediaType()).andReturn();
            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            JSONObject error = body(result);
            assertEquals("CLIENT_CONTENT_TYPE_INVALID", error.getString("code"));
            assertEquals("Content-Type 必须为 application/json", error.getString("msg"));
            assertEquals(2, error.size());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void keyUploadAcceptsConcreteJsonMediaTypeWithCharsetAndCaseVariants() throws Exception {
        for (String contentType : Arrays.asList("application/json", "application/json;charset=UTF-8",
                "Application/JSON; charset=UTF-8")) {
            MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                    .contentType(contentType).content("{}"))
                    .andExpect(status().isBadRequest()).andReturn();
            assertEquals("CLIENT_ACTION_INVALID", body(result).getString("code"));
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void keyUploadRejectsEmptyOrNullBodyAsInvalidRatherThanOversized() throws Exception {
        for (String requestBody : Arrays.asList("", "null", " \t\r\n")) {
            MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                    .contentType(MediaType.APPLICATION_JSON).content(requestBody))
                    .andExpect(status().isBadRequest()).andReturn();
            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            JSONObject error = body(result);
            assertEquals("CLIENT_REQUEST_INVALID", error.getString("code"));
            assertEquals("请求体必须为 JSON 对象", error.getString("msg"));
            assertEquals(2, error.size());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void keyUploadEnforcesUtf8ByteLimitBeforeBusinessServices() throws Exception {
        char[] ascii = new char[64 * 1024 + 1];
        Arrays.fill(ascii, 'x');
        char[] multibyte = new char[22000];
        Arrays.fill(multibyte, '界');
        for (String requestBody : Arrays.asList(new String(ascii), new String(multibyte))) {
            byte[] bytes = requestBody.getBytes(StandardCharsets.UTF_8);
            assertTrue(bytes.length > 64 * 1024);
            MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                    .contentType("application/json;charset=UTF-8").content(bytes))
                    .andExpect(status().isPayloadTooLarge()).andReturn();
            assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
            JSONObject error = body(result);
            assertEquals("CLIENT_REQUEST_TOO_LARGE", error.getString("code"));
            assertEquals(2, error.size());
        }
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    @Test
    void keyUploadAtByteLimitContinuesJsonFieldValidation() throws Exception {
        char[] padding = new char[64 * 1024 - 2];
        Arrays.fill(padding, ' ');
        byte[] bytes = ("{}" + new String(padding)).getBytes(StandardCharsets.UTF_8);
        assertEquals(64 * 1024, bytes.length);
        MvcResult result = http.perform(post("/api/tinc/client/key/upload")
                .contentType(MediaType.APPLICATION_JSON).content(bytes))
                .andExpect(status().isBadRequest()).andReturn();
        assertEquals("CLIENT_ACTION_INVALID", body(result).getString("code"));
        verifyNoInteractions(nodes, networks, servers, runtime, sessions);
    }

    private JSONObject response(String request, int expectedHttpStatus) throws Exception {
        MvcResult result = http.perform(post("/api/tinc/client/keepalive")
                .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().is(expectedHttpStatus)).andReturn();
        assertEquals("no-store", result.getResponse().getHeader("Cache-Control"));
        java.util.UUID.fromString(result.getResponse().getHeader("X-Tinc-Request-Id"));
        return body(result);
    }

    private static JSONObject body(MvcResult result) {
        return JSONObject.parseObject(new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8));
    }

    private static void assertNoLease(JSONObject body) {
        assertEquals("error", body.getString("status"));
        assertFalse(body.containsKey("allowed_routes"));
        assertFalse(body.containsKey("route_revision"));
        assertFalse(body.containsKey("route_lease_seconds"));
    }

    private static void assertRoutesAndRevision(JSONObject body, String... expected) throws Exception {
        JSONArray routes = body.getJSONArray("allowed_routes");
        assertNotNull(routes);
        assertEquals(expected.length, routes.size());
        StringBuilder canonical = new StringBuilder();
        for (int i = 0; i < expected.length; i++) {
            assertTrue(routes.get(i) instanceof String, "route must be a JSON string");
            assertEquals(expected[i], routes.getString(i));
            canonical.append(i == 0 ? "gateway=" : "peer=").append(expected[i]).append('\n');
        }
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder("routes-");
        for (byte b : digest) hex.append(String.format("%02x", b & 255));
        assertEquals(hex.toString(), body.getString("route_revision"));
    }

    private static TincNodeMange node(Long id, String name, String ip) {
        TincNodeMange result = new TincNodeMange();
        result.setId(id);
        result.setNetworkId(8L);
        result.setNetworkName("new_network");
        result.setNodeName(name);
        result.setNetworkIp(ip);
        return result;
    }
}
