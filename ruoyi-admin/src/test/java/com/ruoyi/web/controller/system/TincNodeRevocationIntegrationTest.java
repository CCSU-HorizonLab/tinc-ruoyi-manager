package com.ruoyi.web.controller.system;

import com.ruoyi.common.tinc.access.AccessOperationResult;
import com.ruoyi.common.tinc.runtime.TincNetworkStatus;
import com.ruoyi.framework.config.RedisConfig;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_network.mapper.TincNetworkMangeMapper;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.mapper.TincNodeMangeMapper;
import com.ruoyi.tinc_node.service.impl.TincNodeMangeServiceImpl;
import com.ruoyi.tinc_server.domain.MangeServer;
import com.ruoyi.tinc_server.service.IMangeServerService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Real MySQL transactions + real Redis Lua; gateway calls alone are fault-injection mocks. */
class TincNodeRevocationIntegrationTest {
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() * 1000);
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private boolean created;
    private TincNodeMangeMapper mapper;
    private TincNodeMangeServiceImpl service;
    private TincClientSessionStore sessions;
    private RedisTemplate<Object, Object> redis;
    private TincRuntimeRouter runtime;
    private TincNodeMange node;
    private MangeServer server;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        assumeTrue(Boolean.getBoolean("tinclink.test.mysql") && Boolean.getBoolean("tinclink.test.redis.lettuce"),
                "both disposable MySQL and Redis must be requested");
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        TincNodeMySqlIntegrationTest.createNodeFixture(jdbc);
        created = true;
        // Avoid reusing Redis node IDs after each owned SQL fixture is recreated.
        jdbc.execute("alter table tinc_node auto_increment=" + IDS.incrementAndGet());
        mapper = context.getBean(TincNodeMangeMapper.class);
        service = context.getBean(TincNodeMangeServiceImpl.class);
        sessions = context.getBean(TincClientSessionStore.class);
        redis = context.getBean(RedisTemplate.class);
        org.springframework.data.redis.connection.RedisConnection probe = context.getBean(LettuceConnectionFactory.class).getConnection();
        try { assertEquals("PONG", probe.ping()); } finally { probe.close(); }
        runtime = context.getBean(TincRuntimeRouter.class);
        node = new TincNodeMange();
        node.setNetworkId(8L); node.setNodeName("client"); node.setNetworkName("fixture_network");
        node.setNetworkIp("10.250.50.10"); node.setAccessCode("TL-AAAA-2222");
        assertEquals(1, mapper.insertTincNodeMange(node));
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L); network.setServerId(3L); network.setNetworkName("fixture_network");
        server = new MangeServer(); server.setId(3L); server.setServerName("fixture_server");
        when(context.getBean(TincNetworkMangeMapper.class).selectTincNetworkMangeById(8L)).thenReturn(network);
        when(context.getBean(IMangeServerService.class).selectMangeServerById(3L)).thenReturn(server);
    }

    @AfterEach
    void close() {
        try { if (created) jdbc.execute("drop table tinc_node"); }
        finally { if (context != null) context.close(); }
    }

    @Test
    void failedGatewayRevokeRollsBackSqlButCannotResurrectOldToken() {
        String token = sessions.issue(node.getId());
        TincNodeMange update = new TincNodeMange();
        update.setId(node.getId()); update.setStatus("已撤销");
        when(runtime.deletePeer(server, "fixture_network", "client"))
                .thenThrow(new IllegalStateException("isolated gateway failure"));
        assertThrows(IllegalStateException.class, () -> service.updateTincNodeMange(update));
        assertNull(mapper.selectTincNodeMangeById(node.getId()).getStatus());
        assertRevoked(token);
        Long fenceTtl = redis.getExpire("tinc:client:node-issue-blocked:" + node.getId(), TimeUnit.SECONDS);
        assertNotNull(fenceTtl);
        assertTrue(fenceTtl > 0 && fenceTtl <= 60);
        String pending = "tinc:client:runtime-revoke-pending:" + node.getId();
        assertEquals(Long.valueOf(-1), redis.getExpire(pending, TimeUnit.SECONDS));
        assertTrue(redis.delete("tinc:client:node-issue-blocked:" + node.getId()));
        assertRevoked(token); // Removing the temporary fence must not reopen admission.
        // Retrying the admin operation can complete the still-pending DB/runtime change.
        gatewayReady();
        assertEquals(1, service.updateTincNodeMange(update));
        assertEquals("已撤销", mapper.selectTincNodeMangeById(node.getId()).getStatus());
        assertRevoked(token);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(pending))); // Cleared only after the actual SQL commit.
        TincNodeMange enable = new TincNodeMange();
        enable.setId(node.getId()); enable.setStatus("已配置"); enable.setNodeStatus("离线");
        assertEquals(1, service.updateTincNodeMange(enable));
        assertTrue(redis.delete("tinc:client:node-issue-blocked:" + node.getId()));
        assertTrue(sessions.isValid(node.getId(), sessions.issue(node.getId())));
        assertFalse(sessions.isValid(node.getId(), token));
    }

    @Test
    void rollbackAfterGatewaySuccessRetainsDurableFence() {
        String token = sessions.issue(node.getId());
        gatewayReady();
        TincNodeMange update = new TincNodeMange();
        update.setId(node.getId()); update.setStatus("已撤销");
        org.springframework.transaction.support.TransactionTemplate transaction = new org.springframework.transaction.support.TransactionTemplate(
                context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        assertThrows(IllegalStateException.class, () -> transaction.execute(status -> {
            service.updateTincNodeMange(update);
            throw new IllegalStateException("isolated rollback before commit");
        }));
        assertNull(mapper.selectTincNodeMangeById(node.getId()).getStatus());
        assertEquals(Long.valueOf(-1), redis.getExpire("tinc:client:runtime-revoke-pending:" + node.getId(), TimeUnit.SECONDS));
        assertRevoked(token);
    }

    @Test
    void successfulDeleteCommitsSqlAndPermanentlyBlocksSessionIssuance() {
        String token = sessions.issue(node.getId());
        gatewayReady();
        assertEquals(1, service.deleteTincNodeMangeById(node.getId()));
        assertNull(mapper.selectTincNodeMangeById(node.getId()));
        assertRevoked(token);
        assertEquals(Long.valueOf(-1), redis.getExpire("tinc:client:node-issue-blocked:" + node.getId(), TimeUnit.SECONDS));
    }

    @Test
    void successfulCredentialRotationCommitsNewCodeAndInvalidatesOldSession() {
        String token = sessions.issue(node.getId());
        String fresh = service.rotateAccessCode(node.getId());
        assertNotEquals(node.getAccessCode(), fresh);
        assertNull(mapper.selectByAccessCode(node.getAccessCode()));
        assertEquals(node.getId(), mapper.selectByAccessCode(fresh).getId());
        assertRevoked(token);
        verifyNoInteractions(runtime);
    }

    private void assertRevoked(String token) {
        assertTrue(sessions.isRevoked(token));
        assertFalse(sessions.isValid(node.getId(), token));
        assertFalse(sessions.renew(node.getId(), token));
        assertThrows(IllegalStateException.class, () -> sessions.issue(node.getId()));
    }

    private void gatewayReady() {
        TincNetworkStatus ready = new TincNetworkStatus(); ready.setReadiness("READY");
        doReturn(AccessOperationResult.of(true, ready)).when(runtime).deletePeer(server, "fixture_network", "client");
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config extends TincNodeMySqlIntegrationTest.Config {
        @Override @Bean TincClientSessionStore sessions() { return new TincClientSessionStore(); }
        @Bean LettuceConnectionFactory redisConnection() { return new LettuceConnectionFactory("127.0.0.1", 16379); }
        @Override @Bean RedisTemplate<Object, Object> redisTemplate() {
            return new RedisConfig().redisTemplate(redisConnection());
        }
    }
}
