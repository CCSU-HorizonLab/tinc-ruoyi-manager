package com.ruoyi.web.controller.system;

import com.ruoyi.common.security.TincNodePasswordCodec;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import com.ruoyi.tinc_network.mapper.TincNetworkMangeMapper;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.mapper.TincNodeMangeMapper;
import com.ruoyi.tinc_node.service.impl.TincNodeMangeServiceImpl;
import com.ruoyi.tinc_server.service.IMangeServerService;
import java.util.Arrays;
import javax.sql.DataSource;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/** Real MySQL SQL/transaction tests. No production config, Redis or gateway is loaded. */
class TincNodeMySqlIntegrationTest {
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private TincNodeMangeMapper mapper;
    private TincNodeMangeServiceImpl service;
    private boolean created;

    @BeforeEach
    void setup() {
        assumeTrue(Boolean.getBoolean("tinclink.test.mysql"), "isolated MySQL not requested");
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        createNodeFixture(jdbc);
        created = true;
        mapper = context.getBean(TincNodeMangeMapper.class);
        service = context.getBean(TincNodeMangeServiceImpl.class);
    }

    static void createNodeFixture(JdbcTemplate jdbc) {
        assertEquals("tinclink_test", jdbc.queryForObject("select database()", String.class));
        assertFalse(jdbc.queryForObject("select version()", String.class).contains("MariaDB"));
        assertEquals(0, jdbc.queryForObject("select count(*) from information_schema.tables where table_schema=database()", Integer.class));
        // Fail rather than drop/reuse any pre-existing table. This fixture is not a migration test.
        jdbc.execute("create table tinc_node (id bigint primary key auto_increment, network_id bigint,"
                + "access_code varchar(32) unique, user_name varchar(64), device_id varchar(64),"
                + "server_name varchar(64), network_name varchar(64), password varchar(255), node_name varchar(64),"
                + "network_ip varchar(64), remark varchar(255), create_time datetime, node_status varchar(32),"
                + "status varchar(32), create_by varchar(64), update_by varchar(64), update_time datetime,"
                + "unique key network_node(network_id,node_name), unique key network_ip(network_id,network_ip))"
                + " engine=InnoDB default charset=utf8mb4");
    }

    @AfterEach
    void close() {
        try { if (created) jdbc.execute("drop table tinc_node"); }
        finally { if (context != null) context.close(); }
    }

    @Test
    void stableIdsSeparateSameNamesAndAddressesAcrossNetworks() {
        TincNodeMange a = insert(8L, "TL-AAAA-2222");
        TincNodeMange b = insert(9L, "TL-BBBB-3333");
        assertNotEquals(a.getId(), b.getId());
        assertEquals(a.getId(), mapper.selectByAccessCode(a.getAccessCode()).getId());
        assertEquals(b.getId(), mapper.selectByNetworkId(9L).get(0).getId());
        assertEquals(2, mapper.selectByNodeNameExact("client").size());
        assertEquals(1, mapper.countNodeNameInNetwork(8L, "client", null));
        assertEquals(0, mapper.countNodeNameInNetwork(8L, "client", a.getId()));
        assertThrows(RuntimeException.class, () -> insert(10L, a.getAccessCode()));
    }

    @Test
    void deniedRowsCannotBeReactivatedByLateClientWrites() {
        TincNodeMange node = insert(8L, "TL-AAAA-2222");
        for (String column : Arrays.asList("status", "node_status")) {
            for (String denied : Arrays.asList("禁用", "已撤销", "disabled", "revoked")) {
                jdbc.update("update tinc_node set status=null,node_status=null where id=?", node.getId());
                // Column comes only from the fixed test whitelist above.
                jdbc.update("update tinc_node set " + column + "=? where id=?", denied, node.getId());
                assertEquals(0, service.markClientConfigured(node.getId()));
                assertEquals(0, service.updateClientStatus(node.getId(), "配置成功", "在线"));
                assertEquals(denied, jdbc.queryForObject("select " + column + " from tinc_node where id=?", String.class, node.getId()));
                assertEquals("fixture-password", mapper.selectTincNodeMangeById(node.getId()).getPassword());
            }
        }
        assertEquals(0, service.markClientConfigured(node.getId() + 100));
    }

    @Test
    void legacyCredentialUpgradeCannotOverwriteConcurrentPasswordChange() {
        TincNodeMange node = insert(8L, "TL-AAAA-2222");
        String oldFingerprint = TincNodePasswordCodec.legacyFingerprint("fixture-password");
        assertEquals(1, mapper.upgradeLegacyPassword(node.getId(), oldFingerprint, "fixture-encoded"));
        assertEquals(0, mapper.upgradeLegacyPassword(node.getId(), oldFingerprint, "stale-update"));
        assertEquals("fixture-encoded", mapper.selectTincNodeMangeById(node.getId()).getPassword());
    }

    @Test
    void redisFailureRollsBackAccessCodeRotationInMySql() {
        TincNodeMange node = insert(8L, "TL-AAAA-2222");
        TincClientSessionStore sessions = context.getBean(TincClientSessionStore.class);
        doThrow(new IllegalStateException("isolated session failure")).when(sessions).revokeNode(node.getId(), false);
        assertThrows(IllegalStateException.class, () -> service.rotateAccessCode(node.getId()));
        assertEquals(node.getAccessCode(), mapper.selectTincNodeMangeById(node.getId()).getAccessCode());
        verify(sessions).revokeNode(node.getId(), false);
    }

    @Test
    void unconfirmedGatewayRevokeRollsBackNodeStateAfterSessionFence() {
        TincNodeMange node = insert(8L, "TL-AAAA-2222");
        com.ruoyi.tinc_network.domain.TincNetworkMange network = new com.ruoyi.tinc_network.domain.TincNetworkMange();
        network.setId(8L); network.setServerId(3L); network.setNetworkName("fixture_network");
        com.ruoyi.tinc_server.domain.MangeServer server = new com.ruoyi.tinc_server.domain.MangeServer();
        server.setId(3L); server.setServerName("fixture_server");
        when(context.getBean(TincNetworkMangeMapper.class).selectTincNetworkMangeById(8L)).thenReturn(network);
        when(context.getBean(IMangeServerService.class).selectMangeServerById(3L)).thenReturn(server);
        TincNodeMange update = new TincNodeMange();
        update.setId(node.getId()); update.setStatus("已撤销");
        assertThrows(IllegalStateException.class, () -> service.updateTincNodeMange(update));
        assertNull(mapper.selectTincNodeMangeById(node.getId()).getStatus());
        TincClientSessionStore sessions = context.getBean(TincClientSessionStore.class);
        TincRuntimeRouter runtime = context.getBean(TincRuntimeRouter.class);
        org.mockito.InOrder order = inOrder(sessions, runtime);
        order.verify(sessions).beginRuntimeRevocation(node.getId(), false);
        order.verify(runtime).deletePeer(server, "fixture_network", "client");
        // The Redis and gateway are mocks here: this proves DB rollback and call order only.
    }

    @Test
    void successfulAccessCodeRotationCommitsAndKeepsStableIdentity() {
        TincNodeMange node = insert(8L, "TL-AAAA-2222");
        String fresh = service.rotateAccessCode(node.getId());
        assertNotEquals(node.getAccessCode(), fresh);
        assertNull(mapper.selectByAccessCode(node.getAccessCode()));
        assertEquals(node.getId(), mapper.selectByAccessCode(fresh).getId());
        verify(context.getBean(TincClientSessionStore.class)).revokeNode(node.getId(), false);
    }

    private TincNodeMange insert(Long networkId, String accessCode) {
        TincNodeMange node = new TincNodeMange();
        node.setNetworkId(networkId); node.setAccessCode(accessCode); node.setNodeName("client");
        node.setNetworkIp("10.250.50.10"); node.setPassword("fixture-password");
        assertEquals(1, mapper.insertTincNodeMange(node));
        return node;
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean DataSource dataSource() {
            return new UnpooledDataSource("com.mysql.cj.jdbc.Driver",
                    "jdbc:mysql://127.0.0.1:13306/tinclink_test?useUnicode=true&characterEncoding=utf8&useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=5000",
                    "tinclink_test", System.getenv("TINCLINK_TEST_MYSQL_PASSWORD"));
        }
        @Bean SqlSessionFactory factory(DataSource source) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setTypeAliases(TincNodeMange.class);
            factory.setMapperLocations(new ClassPathResource("mapper/tinc_node/TincNodeMangeMapper.xml"));
            return factory.getObject();
        }
        @Bean TincNodeMangeMapper mapper(SqlSessionFactory factory) { return new SqlSessionTemplate(factory).getMapper(TincNodeMangeMapper.class); }
        @Bean PlatformTransactionManager transactions(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean TincNodeMangeServiceImpl service() { return new TincNodeMangeServiceImpl(); }
        @Bean TincClientSessionStore sessions() { return mock(TincClientSessionStore.class); }
        // Spring also processes inherited @Autowired fields on Mockito class mocks.
        @Bean com.ruoyi.common.core.redis.RedisCache redisCache() { return new com.ruoyi.common.core.redis.RedisCache(); }
        @Bean org.springframework.data.redis.core.RedisTemplate<Object, Object> redisTemplate() {
            return mock(org.springframework.data.redis.core.RedisTemplate.class);
        }
        @Bean TincNetworkMangeMapper networks() { return mock(TincNetworkMangeMapper.class); }
        @Bean IMangeServerService servers() { return mock(IMangeServerService.class); }
        @Bean TincRuntimeRouter runtime() { return mock(TincRuntimeRouter.class); }
    }
}
