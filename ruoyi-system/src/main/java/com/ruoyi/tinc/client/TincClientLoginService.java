package com.ruoyi.tinc.client;

import com.ruoyi.common.utils.StringUtils;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.validation.TincModelValidator;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.service.ITincNodeMangeService;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 接入认证、网络授权和会话签发。HTTP 状态和旧客户端响应包装由 Web 层处理。 */
@Service
public class TincClientLoginService {
    private static final Logger log = LoggerFactory.getLogger(TincClientLoginService.class);
    private final ITincNodeMangeService nodes;
    private final TincClientNetworkResolver networks;
    private final TincClientRouteSnapshot routes;
    private final TincClientLoginBudget budget;
    private final TincClientSessionStore sessions;

    public TincClientLoginService(ITincNodeMangeService nodes, TincClientNetworkResolver networks,
                                  TincClientRouteSnapshot routes, TincClientLoginBudget budget,
                                  TincClientSessionStore sessions) {
        this.nodes = nodes;
        this.networks = networks;
        this.routes = routes;
        this.budget = budget;
        this.sessions = sessions;
    }

    public Grant login(String accessCode, String sid, String password) {
        String code = StringUtils.isEmpty(accessCode) ? null : accessCode.trim().toUpperCase(Locale.ROOT);
        String target = code != null ? "access:" + code : "sid:" + (StringUtils.isEmpty(sid) ? "missing" : sid);
        long retryAfter = budget.consume(target);
        if (retryAfter > 0) {
            throw new Rejected(Reason.CLIENT_LOGIN_RATE_LIMITED, "登录尝试过于频繁，请稍后重试", retryAfter);
        }
        if (StringUtils.isEmpty(password)) {
            throw new Rejected(Reason.CLIENT_CREDENTIAL_INVALID, "密码不能为空");
        }

        // 接入码优先，认证失败不得降级为同名 SID 登录。
        TincNodeMange node = code != null ? nodes.selectByAccessCode(code) : legacyNode(sid);
        if (node == null || !nodes.verifyClientPassword(node, password)) {
            throw new Rejected(Reason.CLIENT_CREDENTIAL_INVALID, code != null ? "接入码或密码无效" : "sid 或密码无效");
        }
        if (!TincClientRouteSnapshot.eligible(node)) {
            throw new Rejected(Reason.CLIENT_NODE_REVOKED, "节点已被撤销或禁用");
        }
        if (!TincModelValidator.isValidIpv4(node.getNetworkIp())) {
            throw new Rejected(Reason.CLIENT_NETWORK_IP_INVALID, "节点网络配置不可用");
        }
        TincNetworkMange network = networks.resolve(node);
        if (network == null || !TincModelValidator.isValidTincIdentifier(network.getNetworkName())) {
            throw new Rejected(Reason.CLIENT_NETWORK_NOT_FOUND, "节点网络配置不可用");
        }

        TincClientRouteSnapshot.Snapshot snapshot;
        try {
            snapshot = routes.build(node, network);
        } catch (RuntimeException e) {
            log.warn("客户端登录路由快照不可用: nodeId={}, errorType={}", node.getId(), e.getClass().getSimpleName());
            throw new Rejected(Reason.CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE, "授权路由暂时不可用");
        }
        budget.clearCredential(target);
        return new Grant(node, network, sessions.issue(node.getId()), snapshot);
    }

    private TincNodeMange legacyNode(String sid) {
        log.warn("客户端登录请求 [已弃用的 Legacy SID 模式]");
        if (StringUtils.isEmpty(sid)) {
            throw new Rejected(Reason.CLIENT_CREDENTIAL_INVALID, "缺少接入码或节点标识");
        }
        if (!TincModelValidator.isValidTincIdentifier(sid)) {
            throw new Rejected(Reason.CLIENT_SID_INVALID, "sid 格式无效");
        }
        List<TincNodeMange> candidates = nodes.selectByNodeNameExact(sid);
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() > 1) {
            throw new Rejected(Reason.CLIENT_LEGACY_LOGIN_AMBIGUOUS, "检测到多个同名节点，旧版登录无法唯一定位，请升级客户端并使用接入码登录");
        }
        return candidates.get(0);
    }

    public enum Reason {
        CLIENT_LOGIN_RATE_LIMITED, CLIENT_CREDENTIAL_INVALID, CLIENT_SID_INVALID,
        CLIENT_LEGACY_LOGIN_AMBIGUOUS, CLIENT_NODE_REVOKED, CLIENT_NETWORK_IP_INVALID,
        CLIENT_NETWORK_NOT_FOUND, CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE
    }

    /** 预期的业务拒绝，只携带固定提示，避免在高频认证失败时构造堆栈。 */
    public static final class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final Reason reason;
        public final long retryAfter;

        private Rejected(Reason reason, String message) {
            this(reason, message, 0);
        }

        private Rejected(Reason reason, String message, long retryAfter) {
            super(message, null, false, false);
            this.reason = reason;
            this.retryAfter = retryAfter;
        }
    }

    /** 只投影登录响应需要的值，不向外传递含密码的持久化对象。 */
    public static final class Grant {
        public final Long nodeId;
        public final String sid;
        public final String accessCode;
        public final String nodeIp;
        public final Long networkId;
        public final String networkName;
        public final String token;
        public final TincClientRouteSnapshot.Snapshot snapshot;

        private Grant(TincNodeMange node, TincNetworkMange network, String token,
                      TincClientRouteSnapshot.Snapshot snapshot) {
            this.nodeId = node.getId();
            this.sid = node.getNodeName();
            this.accessCode = node.getAccessCode();
            this.nodeIp = node.getNetworkIp();
            this.networkId = network.getId();
            this.networkName = network.getNetworkName();
            this.token = token;
            this.snapshot = snapshot;
        }
    }
}
