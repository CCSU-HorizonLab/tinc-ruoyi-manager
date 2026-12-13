package com.ruoyi.tinc.client;

import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_network.service.ITincNetworkMangeService;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TincClientNetworkResolverTest {
    private final ITincNetworkMangeService networks = mock(ITincNetworkMangeService.class);
    private final TincClientNetworkResolver resolver = new TincClientNetworkResolver(networks);
    private final TincNodeMange node = new TincNodeMange();

    @Test
    void boundNetworkIdWinsAndMissingIdTargetNeverFallsBackToName() {
        node.setNetworkId(8L);
        node.setNetworkName("old_name");
        TincNetworkMange bound = new TincNetworkMange();
        bound.setId(8L);
        when(networks.selectTincNetworkMangeById(8L)).thenReturn(bound).thenReturn(null);
        assertSame(bound, resolver.resolve(node));
        assertThrows(IllegalStateException.class, () -> resolver.resolve(node));
        verify(networks, never()).selectByNetworkNameExact(anyString());
    }

    @Test
    void onlyLegacyNodesWithValidNamesUseExactLookup() {
        for (String invalid : new String[] {null, "", "CON", "a/b", "bad name"}) {
            node.setNetworkName(invalid);
            assertNull(resolver.resolve(node));
        }
        verifyNoInteractions(networks);
        node.setNetworkName("legacy_1");
        TincNetworkMange legacy = new TincNetworkMange();
        when(networks.selectByNetworkNameExact("legacy_1")).thenReturn(legacy);
        assertSame(legacy, resolver.resolve(node));
        verify(networks).selectByNetworkNameExact("legacy_1");
        verifyNoMoreInteractions(networks);
    }
}
