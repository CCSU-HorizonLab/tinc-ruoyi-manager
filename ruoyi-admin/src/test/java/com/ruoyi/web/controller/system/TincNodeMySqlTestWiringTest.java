package com.ruoyi.web.controller.system;

import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import com.ruoyi.tinc_node.mapper.TincNodeMangeMapper;
import com.ruoyi.tinc_node.service.impl.TincNodeMangeServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockingDetails;

/** Verifies the integration fixture wiring without opening a database connection. */
class TincNodeMySqlTestWiringTest {
    @Test
    void jointFixtureUsesRealSessionStoreAndTransactionProxy() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(
                TincNodeRevocationIntegrationTest.Config.class)) {
            assertTrue(AopUtils.isAopProxy(context.getBean(TincNodeMangeServiceImpl.class)));
            assertFalse(mockingDetails(context.getBean(TincClientSessionStore.class)).isMock());
            assertTrue(mockingDetails(context.getBean(TincRuntimeRouter.class)).isMock());
        }
    }

    @Test
    void realMapperAndTransactionProxyCanStartWithIsolatedExternalDependencies() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(
                TincNodeMySqlIntegrationTest.Config.class)) {
            assertTrue(AopUtils.isAopProxy(context.getBean(TincNodeMangeServiceImpl.class)));
            assertFalse(mockingDetails(context.getBean(TincNodeMangeMapper.class)).isMock());
            assertTrue(mockingDetails(context.getBean(TincClientSessionStore.class)).isMock());
            assertTrue(mockingDetails(context.getBean(TincRuntimeRouter.class)).isMock());
        }
    }
}
