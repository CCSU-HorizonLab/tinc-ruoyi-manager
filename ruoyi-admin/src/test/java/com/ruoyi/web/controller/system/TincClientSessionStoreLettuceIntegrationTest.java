package com.ruoyi.web.controller.system;

import com.ruoyi.tinc_node.service.ITincNodeMangeService;
import com.ruoyi.tinc_network.service.ITincNetworkMangeService;
import com.ruoyi.tinc_server.service.IMangeServerService;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_server.domain.MangeServer;
import com.ruoyi.common.utils.RsaUtils;
import com.ruoyi.common.tinc.runtime.TincNetworkStatus;
import com.ruoyi.common.tinc.access.AccessOperationResult;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.MediaType;
import com.alibaba.fastjson2.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ruoyi.common.core.redis.RedisCache;
import com.ruoyi.framework.config.RedisConfig;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.client.TincClientNetworkResolver;
import com.ruoyi.tinc.client.TincClientLoginService;
import com.ruoyi.tinc.client.TincClientRouteSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in production RedisTemplate/Lettuce path against a disposable loopback Redis. */
class TincClientSessionStoreLettuceIntegrationTest {
    private LettuceConnectionFactory connection;
    private RedisTemplate<Object, Object> redis;
    private TincClientSessionStore sessions;
    private AnnotationConfigApplicationContext admission;
    private boolean connectionDestroyed;

    @BeforeEach
    void connect() {
        assumeTrue(Boolean.getBoolean("tinclink.test.redis.lettuce"), "isolated Redis not requested");
        connection = new LettuceConnectionFactory("127.0.0.1", 16379);
        connection.afterPropertiesSet();
        redis = new RedisConfig().redisTemplate(connection);
        RedisCache cache = new RedisCache();
        cache.redisTemplate = redis;
        sessions = new TincClientSessionStore();
        ReflectionTestUtils.setField(sessions, "redisCache", cache);
        assertNotNull(redis.getConnectionFactory().getConnection().ping());
    }

    @AfterEach
    void close() {
        if (admission != null) admission.close();
        if (connection != null && !connectionDestroyed) connection.destroy();
    }

    @Test
    void realTemplateIssueRenewExpiryRevokeAndTombstone() throws Exception {
        long nodeId = System.currentTimeMillis() + 11001L;
        String token = sessions.issue(nodeId);
        assertTrue(sessions.isValid(nodeId, token));
        assertTrue(sessions.renew(nodeId, token));
        Long indexTtl = redis.getExpire("tinc:client:node-tokens:" + nodeId, TimeUnit.SECONDS);
        assertNotNull(indexTtl);
        assertTrue(indexTtl > TincClientSessionStore.ROUTE_LEASE_SECONDS && indexTtl <= 1800);
        sessions.revokeNode(nodeId, true);
        assertTrue(sessions.isRevoked(token));
        assertFalse(sessions.isValid(nodeId, token));
        assertFalse(sessions.renew(nodeId, token));
        assertThrows(IllegalStateException.class, () -> sessions.issue(nodeId));

        long expiringId = nodeId + 1L;
        String expiring = sessions.issue(expiringId);
        String hash = sha256(expiring);
        assertTrue(redis.expire("tinc:client:token:" + hash, 1, TimeUnit.SECONDS));
        Thread.sleep(1300);
        assertFalse(sessions.renew(expiringId, expiring));
    }

    @Test
    void realTemplateConcurrentRevokeFencesRenewAndRotation() throws Exception {
        long nodeId = System.currentTimeMillis() + 12001L;
        String old = sessions.issue(nodeId);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> renewals = new ArrayList<>();
        try {
            for (int i = 0; i < 12; i++) {
                renewals.add(pool.submit(() -> {
                    start.await();
                    sessions.renew(nodeId, old);
                    return null;
                }));
            }
            start.countDown();
            sessions.revokeNode(nodeId, false);
            for (Future<?> future : renewals) future.get(15, TimeUnit.SECONDS);
            assertTrue(sessions.isRevoked(old));
            assertFalse(sessions.renew(nodeId, old));
            assertThrows(IllegalStateException.class, () -> sessions.issue(nodeId));
            assertTrue(redis.delete("tinc:client:node-issue-blocked:" + nodeId));
            String fresh = sessions.issue(nodeId);
            assertTrue(sessions.renew(nodeId, fresh));
            assertFalse(sessions.renew(nodeId, old));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void prePhase1aRedisSessionRemainsValidUntilExpiryOrRevocation() throws Exception {
        long nodeId = System.currentTimeMillis() + 12501L;
        String token = "isolated-legacy-token-" + nodeId;
        String hash = sha256(token);
        redis.opsForValue().set("tinc:client:token:" + hash, String.valueOf(nodeId), 1800, TimeUnit.SECONDS);
        redis.opsForSet().add("tinc:client:node-tokens:" + nodeId, hash);
        assertTrue(redis.expire("tinc:client:node-tokens:" + nodeId, 1800, TimeUnit.SECONDS));
        assertTrue(sessions.isValid(nodeId, token));
        assertTrue(sessions.renew(nodeId, token));
        sessions.revokeNode(nodeId, true);
        assertTrue(sessions.isRevoked(token));
        assertFalse(sessions.renew(nodeId, token));
    }

    /** Wire the real admission beans, including the Redis limiter, without starting a production application. */
    private MockMvc admissionHttp(ITincNodeMangeService nodes, ITincNetworkMangeService networks,
                                  IMangeServerService servers, TincRuntimeRouter runtime) {
        admission = new AnnotationConfigApplicationContext();
        admission.getBeanFactory().registerSingleton("nodes", nodes);
        admission.getBeanFactory().registerSingleton("networks", networks);
        admission.getBeanFactory().registerSingleton("servers", servers);
        admission.getBeanFactory().registerSingleton("runtime", runtime);
        admission.getBeanFactory().registerSingleton("sessions", sessions);
        admission.getBeanFactory().registerSingleton("redisTemplate", redis);
        admission.register(TincClientLoginLimiter.class, TincClientRouteSnapshot.class,
                TincClientNetworkResolver.class, TincClientLoginService.class, TincClientApiController.class);
        admission.refresh();
        return MockMvcBuilders.standaloneSetup(admission.getBean(TincClientApiController.class)).build();
    }

    @Test
    void loginAliasesShareRedisBudgetAndSuccessResetsOnlyCredentialCounter() throws Exception {
        ITincNodeMangeService nodes = mock(ITincNodeMangeService.class);
        ITincNetworkMangeService networks = mock(ITincNetworkMangeService.class);
        MockMvc http = admissionHttp(nodes, networks, mock(IMangeServerService.class), mock(TincRuntimeRouter.class));
        String code = "TL-TEST-" + System.currentTimeMillis();
        TincNodeMange node = new TincNodeMange();
        node.setId(System.currentTimeMillis() + 21001L);
        node.setNetworkId(8L);
        node.setAccessCode(code);
        node.setNodeName("limited_client");
        node.setNetworkIp("10.0.11.211");
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L);
        network.setNetworkName("isolated_network");
        network.setSegment("10.0.11");
        when(nodes.selectByAccessCode(code)).thenReturn(node);
        when(nodes.verifyClientPassword(node, "valid")).thenReturn(true);
        when(networks.selectTincNetworkMangeById(8L)).thenReturn(network);
        String targetKey = "tinc:client:login-limit:credential:" + sha256("access:" + code);
        String sourceKey = "tinc:client:login-limit:source:" + sha256("127.0.0.1");
        Object before = redis.opsForValue().get(sourceKey);
        long sourceCount = before == null ? 0L : ((Number) before).longValue();
        JSONObject request = new JSONObject();
        request.put("accessCode", code);
        request.put("password", "wrong");
        assertEquals("CLIENT_CREDENTIAL_INVALID", httpJson(http, "/login", request, 200).getString("code"));
        assertTrue(redis.getExpire(targetKey, TimeUnit.SECONDS) > 0);
        request.put("password", "valid");
        assertEquals(1, httpJson(http, "/login", request, 200).getIntValue("status"));
        assertFalse(redis.hasKey(targetKey));
        assertEquals(sourceCount + 2, ((Number) redis.opsForValue().get(sourceKey)).longValue());

        request.put("password", "wrong");
        for (int attempt = 0; attempt < 8; attempt++) {
            assertEquals("CLIENT_CREDENTIAL_INVALID", httpJson(http, "/login", request, 200).getString("code"));
        }
        request.remove("accessCode");
        request.put("access_code", " " + code.toLowerCase(java.util.Locale.ROOT) + " ");
        request.put("password", "valid");
        JSONObject denied = httpJson(http, "/login", request, 429);
        assertEquals("CLIENT_LOGIN_RATE_LIMITED", denied.getString("code"));
        assertTrue(denied.getLongValue("retry_after") > 0);
        assertFalse(denied.containsKey("token"));
        verify(nodes, times(10)).selectByAccessCode(code);
    }

    @Test
    void httpAdmissionKeyExchangeRenewalAndRevocationUseRealSessions() throws Exception {
        ITincNodeMangeService nodes = mock(ITincNodeMangeService.class);
        ITincNetworkMangeService networks = mock(ITincNetworkMangeService.class);
        IMangeServerService servers = mock(IMangeServerService.class);
        TincRuntimeRouter runtime = mock(TincRuntimeRouter.class);
        long id = System.currentTimeMillis() + 14001L;
        TincNodeMange node = new TincNodeMange();
        node.setId(id); node.setNetworkId(8L); node.setNodeName("client_a"); node.setNetworkIp("10.0.11.211");
        node.setAccessCode("TL-7K9M-2Q4F");
        TincNodeMange peer = new TincNodeMange();
        peer.setId(id + 1); peer.setNetworkId(8L); peer.setNodeName("client_b"); peer.setNetworkIp("10.0.11.212");
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L); network.setServerId(3L); network.setNetworkName("isolated_network"); network.setSegment("10.0.11");
        MangeServer server = new MangeServer();
        server.setId(3L); server.setServerIp("203.0.113.10");
        when(nodes.selectByAccessCode(node.getAccessCode())).thenReturn(node);
        when(nodes.verifyClientPassword(eq(node), anyString())).thenReturn(true);
        when(nodes.selectByNodeNameExact("client_a")).thenReturn(Collections.singletonList(node));
        when(nodes.selectTincNodeMangeById(id)).thenReturn(node);
        when(nodes.selectTincNodeMangeList(any())).thenReturn(Arrays.asList(node, peer));
        when(nodes.markClientConfigured(id)).thenReturn(1);
        when(nodes.updateClientStatus(id, null, "在线")).thenReturn(1);
        when(networks.selectTincNetworkMangeById(8L)).thenReturn(network);
        when(servers.selectMangeServerById(3L)).thenReturn(server);
        String publicKey = RsaUtils.generateKeys().get("publicKey");
        String host = "Address = 203.0.113.10\nPort = 600\nSubnet = 10.0.11.1/32\n\n" + publicKey;
        when(runtime.readServerMaster(server, "isolated_network")).thenReturn(host);
        TincNetworkStatus ready = new TincNetworkStatus();
        ready.setReadiness("READY");
        when(runtime.inspectNetwork(server, "isolated_network")).thenReturn(ready);
        when(runtime.upsertPeer(eq(server), eq("isolated_network"), any()))
                .thenReturn(AccessOperationResult.of(true, ready));
        MockMvc http = admissionHttp(nodes, networks, servers, runtime);
        JSONObject login = new JSONObject();
        login.put("accessCode", node.getAccessCode()); login.put("password", "isolated-test-password");
        JSONObject admitted = httpJson(http, "/login", login, 200);
        assertEquals(1, admitted.getIntValue("status"));
        String token = admitted.getString("token");
        assertNotNull(token);
        assertTrue(sessions.isValid(id, token));
        JSONObject auth = new JSONObject();
        auth.put("sid", "client_a"); auth.put("token", token);
        http.perform(post("/api/tinc/client/config/download")
                .contentType(MediaType.APPLICATION_JSON).content(auth.toJSONString()))
                .andExpect(status().isOk());
        auth.put("action", "exchangeFile"); auth.put("content", "Subnet = 10.0.11.211/32\n\n" + publicKey);
        MvcResult exchange = http.perform(post("/api/tinc/client/key/upload")
                .contentType(MediaType.APPLICATION_JSON).content(auth.toJSONString()))
                .andExpect(status().isOk()).andReturn();
        assertEquals(host, exchange.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertTrue(redis.expire("tinc:client:token:" + sha256(token), 30, TimeUnit.SECONDS));
        JSONObject renewed = httpJson(http, "/keepalive", auth, 200);
        assertEquals(admitted.getString("route_revision"), renewed.getString("route_revision"));
        assertEquals(120, renewed.getIntValue("route_lease_seconds"));
        assertEquals(Arrays.asList("10.0.11.1/32", "10.0.11.212/32"), renewed.getJSONArray("allowed_routes"));
        assertTrue(redis.getExpire("tinc:client:token:" + sha256(token), TimeUnit.SECONDS) > 120);
        peer.setStatus("已撤销");
        JSONObject changed = httpJson(http, "/keepalive", auth, 200);
        assertEquals(Collections.singletonList("10.0.11.1/32"), changed.getJSONArray("allowed_routes"));
        assertNotEquals(renewed.getString("route_revision"), changed.getString("route_revision"));
        sessions.revokeNode(id, true); node.setStatus("已撤销");
        assertEquals("CLIENT_NODE_REVOKED", httpJson(http, "/keepalive", auth, 410).getString("code"));
        assertEquals("CLIENT_NODE_REVOKED", httpJson(http, "/key/upload", auth, 410).getString("code"));
        JSONObject rejectedLogin = httpJson(http, "/login", login, 410);
        assertFalse(rejectedLogin.containsKey("token"));
        assertFalse(sessions.renew(id, token));
        verify(runtime, times(1)).upsertPeer(any(), anyString(), any());
    }

    private static JSONObject httpJson(MockMvc http, String path,
            JSONObject request, int status) throws Exception {
        MvcResult result = http.perform(post("/api/tinc/client" + path)
                .contentType(MediaType.APPLICATION_JSON).content(request.toJSONString()))
                .andExpect(status().is(status)).andReturn();
        JSONObject body = JSONObject.parseObject(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        if (status != 200) {
            assertFalse(body.containsKey("allowed_routes"));
            assertFalse(body.containsKey("route_revision"));
            assertFalse(body.containsKey("route_lease_seconds"));
        }
        return body;
    }

    @Test
    void runtimeFenceSurvivesTemporaryExpiryAndStaleCompletion() {
        long id = System.currentTimeMillis() + 15001L;
        String old = sessions.issue(id);
        long first = sessions.beginRuntimeRevocation(id, false);
        String pending = "tinc:client:runtime-revoke-pending:" + id;
        String temporary = "tinc:client:node-issue-blocked:" + id;
        assertEquals(Long.valueOf(-1), redis.getExpire(pending, TimeUnit.SECONDS));
        assertTrue(redis.delete(temporary)); // Simulate expiry of only the original 60-second fence.
        assertThrows(IllegalStateException.class, () -> sessions.issue(id));
        assertFalse(sessions.renew(id, old));
        sessions.revokeNode(id, false); // A credential rotation must not remove the runtime fence.
        assertTrue(redis.delete(temporary));
        assertThrows(IllegalStateException.class, () -> sessions.issue(id));
        long second = sessions.beginRuntimeRevocation(id, false);
        assertTrue(second > first);
        sessions.completeRuntimeRevocation(id, first);
        assertTrue(Boolean.TRUE.equals(redis.hasKey(pending)));
        sessions.completeRuntimeRevocation(id, second);
        sessions.completeRuntimeRevocation(id, second); // Completion is idempotent.
        assertFalse(Boolean.TRUE.equals(redis.hasKey(pending)));
        assertTrue(redis.delete(temporary));
        String fresh = sessions.issue(id);
        assertTrue(sessions.isValid(id, fresh));
        assertFalse(sessions.isValid(id, old));
    }

    @Test
    void connectionFailureDoesNotReturnAuthorizedSession() {
        long nodeId = System.currentTimeMillis() + 13001L;
        String token = sessions.issue(nodeId);
        connection.destroy();
        connectionDestroyed = true;
        assertThrows(Exception.class, () -> sessions.renew(nodeId, token));
    }

    private static String sha256(String token) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b & 255));
        return hex.toString();
    }
}
