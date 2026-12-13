package com.ruoyi.tinc.client;

import com.ruoyi.tinc.validation.TincModelValidator;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_network.service.ITincNetworkMangeService;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 客户端所有接入流程使用同一归属规则。已绑定的 ID 失效时禁止按同名网络重新绑定。 */
@Component
public class TincClientNetworkResolver {
    private static final Logger log = LoggerFactory.getLogger(TincClientNetworkResolver.class);
    private final ITincNetworkMangeService networks;

    public TincClientNetworkResolver(ITincNetworkMangeService networks) {
        this.networks = networks;
    }

    public TincNetworkMange resolve(TincNodeMange node) {
        if (node.getNetworkId() != null) {
            TincNetworkMange network = networks.selectTincNetworkMangeById(node.getNetworkId());
            if (network == null) {
                throw new IllegalStateException("节点关联的网络不存在");
            }
            return network;
        }
        log.warn("客户端节点缺少 network_id，使用已弃用的精确名称回退: nodeId={}", node.getId());
        String name = node.getNetworkName();
        return TincModelValidator.isValidTincIdentifier(name) ? networks.selectByNetworkNameExact(name) : null;
    }
}
