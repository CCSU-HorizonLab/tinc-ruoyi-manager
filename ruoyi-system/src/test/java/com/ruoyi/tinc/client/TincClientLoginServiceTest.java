package com.ruoyi.tinc.client;

import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.service.ITincNodeMangeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TincClientLoginServiceTest {
    private final ITincNodeMangeService nodes = mock(ITincNodeMangeService.class);
    private final TincClientNetworkResolver networks = mock(TincClientNetworkResolver.class);
    private final TincClientLoginBudget budget = mock(TincClientLoginBudget.class);
    private final TincClientSessionStore sessions = mock(TincClientSessionStore.class);
    private final TincClientLoginService service = new TincClientLoginService(
            nodes, networks, new TincClientRouteSnapshot(nodes), budget, sessions);
    private final TincNodeMange node = new TincNodeMange();

    @BeforeEach
    void setUp() {
        node.setId(5L);
        node.setNetworkId(8L);
        node.setNetworkIp("10.0.11.211");
        node.setNodeName("client_a");
        node.setAccessCode("TL-7K9M-2Q4F");
        TincNetworkMange network = new TincNetworkMange();
        network.setId(8L);
        network.setNetworkName("new_network");
        network.setSegment("10.0.11");
        when(nodes.selectByAccessCode(node.getAccessCode())).thenReturn(node);
        when(nodes.verifyClientPassword(node, "test")).thenReturn(true);
        when(networks.resolve(node)).thenReturn(network);
        when(sessions.issue(5L)).thenReturn("test-token");
    }

    @Test
    void sessionIssuedOnlyAfterAuthorizationAndSuccessfulBudgetReset() {
        TincClientLoginService.Grant grant = service.login(" tl-7k9m-2q4f ", null, "test");
        assertEquals("test-token", grant.token);
        assertEquals("10.0.11.1/32", grant.snapshot.getRoutes().get(0));
        InOrder order = inOrder(budget, nodes, networks, sessions);
        order.verify(budget).consume("access:TL-7K9M-2Q4F");
        order.verify(nodes).selectByAccessCode("TL-7K9M-2Q4F");
        order.verify(nodes).verifyClientPassword(node, "test");
        order.verify(networks).resolve(node);
        order.verify(nodes).selectTincNodeMangeList(any());
        order.verify(budget).clearCredential("access:TL-7K9M-2Q4F");
        order.verify(sessions).issue(5L);
    }

    @Test
    void unavailableMemberListDoesNotReleaseBudgetOrIssueToken() {
        when(nodes.selectTincNodeMangeList(any())).thenReturn(null);
        TincClientLoginService.Rejected error = assertThrows(TincClientLoginService.Rejected.class,
                () -> service.login(node.getAccessCode(), null, "test"));
        assertEquals(TincClientLoginService.Reason.CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE, error.reason);
        verify(budget, never()).clearCredential(anyString());
        verifyNoInteractions(sessions);
    }

    @Test
    void failedBudgetResetDoesNotIssueToken() {
        doThrow(new TincClientLoginBudget.LimiterUnavailableException(new IllegalStateException()))
                .when(budget).clearCredential(anyString());
        assertThrows(TincClientLoginBudget.LimiterUnavailableException.class,
                () -> service.login(node.getAccessCode(), null, "test"));
        verifyNoInteractions(sessions);
    }
}
