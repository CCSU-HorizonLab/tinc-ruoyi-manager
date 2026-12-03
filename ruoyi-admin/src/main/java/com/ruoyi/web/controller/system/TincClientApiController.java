package com.ruoyi.web.controller.system;

import com.alibaba.fastjson2.JSONObject;
import com.ruoyi.tinc_network.domain.TincNetworkMange;
import com.ruoyi.tinc_network.service.ITincNetworkMangeService;
import com.ruoyi.common.annotation.Anonymous;
import com.ruoyi.common.utils.StringUtils;
import com.ruoyi.common.tinc.access.AccessPeerSpec;
import com.ruoyi.common.tinc.runtime.TincRuntimeException;
import com.ruoyi.tinc.runtime.TincRuntimeRouter;
import com.ruoyi.tinc.runtime.AccessAgentException;
import com.ruoyi.tinc_server.domain.MangeServer;
import com.ruoyi.tinc_server.service.IMangeServerService;
import com.ruoyi.tinc_node.domain.TincNodeMange;
import com.ruoyi.tinc_node.service.ITincNodeMangeService;
import com.ruoyi.tinc.session.TincClientSessionStore;
import com.ruoyi.tinc.session.TincClientLifecycleLocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.regex.Pattern;
import org.bouncycastle.asn1.ASN1Primitive;
import org.bouncycastle.asn1.pkcs.RSAPublicKey;

/**
 * Tinc C++ Qt 客户端专用 RESTful API 接口
 * 
 * @author Antigravity
 * @date 2026-07-03
 */
@Anonymous
@RestController
@RequestMapping("/api/tinc/client")
public class TincClientApiController {

    private static final Logger log = LoggerFactory.getLogger(TincClientApiController.class);

    private static final String RSA_PUBLIC_KEY_BEGIN = "-----BEGIN RSA PUBLIC KEY-----";
    private static final String RSA_PUBLIC_KEY_END = "-----END RSA PUBLIC KEY-----";
    private static final Pattern PEM_BASE64_LINE = Pattern.compile("[A-Za-z0-9+/=]+");
    private static final Pattern HOST_ADDRESS = Pattern.compile("[A-Za-z0-9.-]{1,253}");
    private static final Pattern TINC_IDENTIFIER = Pattern.compile("[A-Za-z0-9_]{1,64}");
    private static final Pattern WINDOWS_RESERVED_NAME = Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])");
    private static final int MAX_KEY_UPLOAD_BODY_BYTES = 64 * 1024;

    @Autowired
    private IMangeServerService mangeServerService;

    @Autowired
    private ITincNetworkMangeService networkMangeService;

    @Autowired
    private ITincNodeMangeService nodeMangeService;

    @Autowired
    private TincClientSessionStore sessionStore;

    @Autowired
    private TincClientRouteSnapshot routeSnapshot;

    @Autowired
    private TincClientLoginLimiter loginLimiter;

    @Autowired
    private TincRuntimeRouter tincRuntimeRouter;

    /**
     * 客户端登录验证，获取内网分配的虚拟 IP 和网络名称
     *
     * 支持两种模式：
     * 1. 推荐新模式：accessCode + password（全局唯一定位 Node）
     * 2. 过渡兼容模式：sid + password（已废弃；仅当 nodeName 全局唯一候选时允许登录；同名 > 1 返回 CLIENT_LEGACY_LOGIN_AMBIGUOUS）
     */
    @PostMapping("/login")
    public JSONObject login(@RequestBody(required = false) Map<String, String> params,
                            javax.servlet.http.HttpServletResponse response) {
        log.info("========== 客户端登录接口被调用 ==========");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        JSONObject result = new JSONObject();
        if (params == null) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            result.put("status", 0);
            result.put("code", "CLIENT_REQUEST_INVALID");
            result.put("msg", "请求体必须为 JSON 对象");
            return result;
        }

        String accessCode = params.get("accessCode");
        if (StringUtils.isEmpty(accessCode)) {
            accessCode = params.get("access_code");
        }
        String sid = params.get("sid");
        String password = params.get("password");

        boolean hasAccessCode = StringUtils.isNotEmpty(accessCode);
        boolean hasSid = StringUtils.isNotEmpty(sid);

        String normalizedCode = hasAccessCode ? accessCode.trim().toUpperCase(Locale.ROOT) : null;
        String loginTarget = hasAccessCode ? "access:" + normalizedCode : "sid:" + (hasSid ? sid : "missing");

        if (hasAccessCode) {
            log.info("客户端登录请求 [AccessCode 模式]");
        } else {
            log.warn("客户端登录请求 [已弃用的 Legacy SID 模式]");
        }

        try {
            long retryAfter = loginLimiter.consume(loginTarget);
            if (retryAfter > 0) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
                result.put("status", 0);
                result.put("code", "CLIENT_LOGIN_RATE_LIMITED");
                result.put("msg", "登录尝试过于频繁，请稍后重试");
                result.put("retry_after", retryAfter);
                return result;
            }
            if (StringUtils.isEmpty(password)) {
                log.warn("客户端登录失败: 密码为空");
                result.put("status", 0);
                result.put("code", "CLIENT_CREDENTIAL_INVALID");
                result.put("msg", "密码不能为空");
                return result;
            }

            TincNodeMange node = null;

            if (hasAccessCode) {
                // 1. 新模式：通过 accessCode 全局精确定位 0/1 个 Node
                node = nodeMangeService.selectByAccessCode(normalizedCode);
                if (node == null) {
                    log.warn("客户端接入码登录失败: 接入码不存在");
                    result.put("status", 0);
                    result.put("code", "CLIENT_CREDENTIAL_INVALID");
                    result.put("msg", "接入码或密码无效");
                    return result;
                }

                // 2. 校验密码（密码仅负责认证，绝不参与资源定位）
                if (!nodeMangeService.verifyClientPassword(node, password)) {
                    log.warn("客户端接入码登录认证失败: 密码错误, nodeId={}", node.getId());
                    result.put("status", 0);
                    result.put("code", "CLIENT_CREDENTIAL_INVALID");
                    result.put("msg", "接入码或密码无效");
                    return result;
                }
            } else if (hasSid) {
                // 2. 旧模式兼容（严格限制）
                if (!isValidTincIdentifier(sid)) {
                    log.warn("旧版 sid 登录失败: sid 格式不合法");
                    result.put("status", 0);
                    result.put("code", "CLIENT_SID_INVALID");
                    result.put("msg", "sid 格式无效");
                    return result;
                }

                List<TincNodeMange> candidates = findExactNodes(sid);
                if (candidates.isEmpty()) {
                    log.warn("旧版 sid 登录失败: 节点不存在");
                    result.put("status", 0);
                    result.put("code", "CLIENT_CREDENTIAL_INVALID");
                    result.put("msg", "sid 或密码无效");
                    return result;
                }

                if (candidates.size() > 1) {
                    log.warn("旧版 sid 登录失败 [歧义]: 检测到 {} 个同名节点", candidates.size());
                    result.put("status", 0);
                    result.put("code", "CLIENT_LEGACY_LOGIN_AMBIGUOUS");
                    result.put("msg", "检测到多个同名节点，旧版登录无法唯一定位，请升级客户端并使用接入码登录");
                    return result;
                }

                // 全局仅有 1 个候选节点时允许兼容登录
                node = candidates.get(0);
                if (!nodeMangeService.verifyClientPassword(node, password)) {
                    log.warn("旧版 sid 登录认证失败: 密码错误, nodeId={}", node.getId());
                    result.put("status", 0);
                    result.put("code", "CLIENT_CREDENTIAL_INVALID");
                    result.put("msg", "sid 或密码无效");
                    return result;
                }
            } else {
                log.warn("客户端登录失败: 未提供 accessCode 或 sid");
                result.put("status", 0);
                result.put("code", "CLIENT_CREDENTIAL_INVALID");
                result.put("msg", "缺少接入码或节点标识");
                return result;
            }

            // 验证节点网络配置
            if (!TincClientRouteSnapshot.eligible(node)) {
                response.setStatus(HttpStatus.GONE.value());
                result.put("status", 0);
                result.put("code", "CLIENT_NODE_REVOKED");
                result.put("msg", "节点已被撤销或禁用");
                return result;
            }
            if (!isValidIpv4(node.getNetworkIp())) {
                log.warn("节点未配置有效的 IPv4 地址: nodeId={}, nodeName={}", node.getId(), node.getNodeName());
                result.put("status", 0);
                result.put("code", "CLIENT_NETWORK_IP_INVALID");
                result.put("msg", "节点网络配置不可用");
                return result;
            }

            TincNetworkMange network = resolveNetworkForNode(node);
            if (network == null || !isValidTincIdentifier(network.getNetworkName())) {
                log.warn("网络不存在或名称无效: nodeId={}, networkId={}", node.getId(), node.getNetworkId());
                result.put("status", 0);
                result.put("code", "CLIENT_NETWORK_NOT_FOUND");
                result.put("msg", "节点网络配置不可用");
                return result;
            }

            TincClientRouteSnapshot.Snapshot snapshot;
            try {
                snapshot = routeSnapshot.build(node, network);
            } catch (RuntimeException e) {
                log.warn("客户端登录路由快照不可用: nodeId={}, errorType={}", node.getId(), e.getClass().getSimpleName());
                response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
                result.put("status", 0);
                result.put("code", "CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE");
                result.put("msg", "授权路由暂时不可用");
                return result;
            }
            loginLimiter.clearCredential(loginTarget);
            String clientToken = sessionStore.issue(node.getId());
            result.put("status", 1);
            result.put("sid", node.getNodeName());
            result.put("access_code", node.getAccessCode());
            result.put("token", clientToken);
            result.put("net_name", network.getNetworkName());
            result.put("network_id", network.getId());
            result.put("node_id", node.getId());
            result.put("msg", "登录成功");
            result.put("node_ip", node.getNetworkIp());
            putRouteSnapshot(result, snapshot);

            log.info("客户端登录成功: nodeId={}, networkId={}", node.getId(), network.getId());
        } catch (TincClientLoginLimiter.LimiterUnavailableException e) {
            log.error("客户端登录限流器不可用，错误类型={}", e.getCause().getClass().getSimpleName());
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            result.put("status", 0);
            result.put("code", "CLIENT_LOGIN_LIMITER_UNAVAILABLE");
            result.put("msg", "登录服务暂时不可用，请稍后重试");
        } catch (IllegalStateException e) {
            log.warn("客户端登录未取得有效授权或会话: errorType={}", e.getClass().getSimpleName());
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            result.put("status", 0);
            result.put("code", "CLIENT_SESSION_UNAVAILABLE");
            result.put("msg", "客户端授权或会话服务暂时不可用");
        } catch (Exception e) {
            log.error("登录接口异常，错误类型={}", e.getClass().getSimpleName());
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            result.put("status", 0);
            result.put("code", "CLIENT_SESSION_UNAVAILABLE");
            result.put("msg", "客户端会话服务暂时不可用");
        }

        return result;
    }

    /**
     * 下载该节点的初始化 Tinc 配置文件压缩包 (ZIP)
     */
    @PostMapping("/config/download")
    public void downloadConfig(@RequestBody(required = false) Map<String, String> params,
                               javax.servlet.http.HttpServletResponse response) throws IOException {
        log.info("========== 客户端下载配置接口被调用 ==========");

        if (params == null) {
            writeClientApiError(response, HttpStatus.BAD_REQUEST,
                    "CLIENT_REQUEST_INVALID", "请求体必须为 JSON 对象");
            return;
        }

        String nodeName = params.get("sid");
        String token = params.get("token");

        log.info("客户端配置下载请求: sid={}", nodeName);

        try {
            if (!isValidTincIdentifier(nodeName)) {
                writeClientApiError(response, HttpStatus.BAD_REQUEST, "CLIENT_SID_INVALID", "节点名称无效");
                return;
            }
            if (isRevokedClientToken(token)) {
                writeClientApiError(response, HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点已被撤销");
                return;
            }
            List<TincNodeMange> exactNodes = findExactNodes(nodeName);
            if (exactNodes.isEmpty()) {
                log.error("节点不存在: {}", nodeName);
                writeClientApiError(response, HttpStatus.NOT_FOUND, "CLIENT_NODE_NOT_FOUND", "节点不存在");
                return;
            }

            TincNodeMange node;
            try {
                node = findTokenBoundNode(exactNodes, token);
                if (node == null) {
                    writeClientApiError(response, HttpStatus.UNAUTHORIZED, "CLIENT_TOKEN_INVALID", "客户端会话无效或已过期");
                    return;
                }
            } catch (Exception e) {
                log.error("客户端配置下载会话校验失败，错误类型={}", e.getClass().getSimpleName());
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE, "CLIENT_SESSION_UNAVAILABLE", "客户端会话服务不可用");
                return;
            }
            if (!TincClientRouteSnapshot.eligible(node)) {
                writeClientApiError(response, HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点已被撤销或禁用");
                return;
            }

            TincNetworkMange network = resolveNetworkForNode(node);
            if (network == null || !isValidTincIdentifier(network.getNetworkName())) {
                log.error("网络不存在: {}", node.getNetworkName());
                writeClientApiError(response, HttpStatus.NOT_FOUND, "CLIENT_NETWORK_NOT_FOUND", "网络不存在或名称无效");
                return;
            }

            MangeServer server = resolveServerForNetwork(network);
            if (server == null) {
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "GATEWAY_UNAVAILABLE", "网关服务器不可用");
                return;
            }
            // Success is tied to the network's selected Access Server, never implicitly to Management S.
            if (!tincRuntimeRouter.inspectNetwork(server, network.getNetworkName()).isReady()) {
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "NETWORK_NOT_READY", "Access Server 网络未就绪");
                return;
            }
            String serverHostContent = tincRuntimeRouter.readServerMaster(server, network.getNetworkName());
            if (StringUtils.isEmpty(serverHostContent)) {
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_HOST_UNAVAILABLE",
                        "网关主机配置缺失");
                return;
            }
            String validatedServerHostContent;
            try {
                validatedServerHostContent = validateServerMasterHost(serverHostContent);
            } catch (Exception e) {
                log.error("配置下载的网关主机配置校验失败，错误类型={}", e.getClass().getSimpleName());
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_HOST_UNAVAILABLE",
                        "网关主机配置不可用");
                return;
            }
            byte[] zipBody;
            try (ByteArrayOutputStream output = new ByteArrayOutputStream();
                 ZipOutputStream zos = new ZipOutputStream(output)) {

                String tincConf = "Name = " + nodeName + "\n" +
                        "Mode = router\n" +
                        "AddressFamily = ipv4\n" +
                        "ConnectTo = server_master\n";
                addToZip(zos, network.getNetworkName() + "/tinc.conf", tincConf);
                log.info("已添加 {}/tinc.conf", network.getNetworkName());

                addToZip(zos, network.getNetworkName() + "/hosts/server_master",
                        validatedServerHostContent);
                log.info("已添加 {}/hosts/server_master", network.getNetworkName());

                zos.flush();
                zos.finish();
                zipBody = output.toByteArray();
                log.info("配置包生成完成");
            }

            // CharacterEncodingFilter 已预设 UTF-8；二进制响应发送前必须 reset，避免得到
            // application/zip;charset=UTF-8，保持客户端已验证的精确契约。
            response.reset();
            response.setHeader(HttpHeaders.CONTENT_TYPE, "application/zip");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"config.zip\"");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setContentLength(zipBody.length);
            response.getOutputStream().write(zipBody);
            response.flushBuffer();
        } catch (TincRuntimeException e) {
            log.warn("配置下载前网络未就绪: netCode={}", e.getCode());
            if (!response.isCommitted()) {
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE, e.getCode().name(), e.getMessage());
            }
        } catch (AccessAgentException e) {
            log.warn("配置下载访问 Access Agent 失败: code={}", e.getCode());
            if (!response.isCommitted()) {
                writeClientApiError(response, HttpStatus.SERVICE_UNAVAILABLE, e.getCode(), e.getMessage());
            }
        } catch (Exception e) {
            log.error("生成配置包异常，错误类型={}", e.getClass().getSimpleName());
            if (!response.isCommitted()) {
                writeClientApiError(response, HttpStatus.INTERNAL_SERVER_ERROR, "CLIENT_CONFIG_GENERATION_FAILED",
                        "客户端配置包生成失败");
            }
        }
    }

    /**
     * 客户端生成公钥后上传至服务端，建立双向互信
     */
    @PostMapping("/key/upload")
    public ResponseEntity<?> uploadKey(
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestBody(required = false) String requestBody) {
        log.info("========== 客户端公钥上传接口被调用 ==========");

        MediaType requestMediaType;
        try {
            requestMediaType = MediaType.parseMediaType(contentType == null ? "" : contentType);
        } catch (Exception e) {
            return clientApiError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "CLIENT_CONTENT_TYPE_INVALID",
                    "Content-Type 必须为 application/json");
        }
        if (!requestMediaType.isConcrete() || !MediaType.APPLICATION_JSON.isCompatibleWith(requestMediaType)) {
            return clientApiError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "CLIENT_CONTENT_TYPE_INVALID",
                    "Content-Type 必须为 application/json");
        }
        if (requestBody == null) {
            return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_REQUEST_INVALID", "请求体必须为 JSON 对象");
        }
        if (requestBody.getBytes(StandardCharsets.UTF_8).length > MAX_KEY_UPLOAD_BODY_BYTES) {
            return clientApiError(HttpStatus.PAYLOAD_TOO_LARGE, "CLIENT_REQUEST_TOO_LARGE",
                    "公钥上传请求体超过限制");
        }

        JSONObject request;
        try {
            request = JSONObject.parseObject(requestBody);
            if (request == null) {
                throw new IllegalArgumentException("请求体为空");
            }
        } catch (Exception e) {
            return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_REQUEST_INVALID", "请求体必须为 JSON 对象");
        }

        String nodeName = requestString(request, "sid");
        String token = requestString(request, "token");
        String publicKeyContent = requestString(request, "content");
        String action = requestString(request, "action");

        log.info("客户端公钥上传请求: sid={}, action={}, 公钥内容长度={}", nodeName, action,
                publicKeyContent != null ? publicKeyContent.length() : 0);

        try {
            if (!"exchangeFile".equals(action)) {
                return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_ACTION_INVALID", "不支持的公钥上传操作");
            }
            if (!isValidTincIdentifier(nodeName)) {
                return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_SID_INVALID", "节点名称无效");
            }
            if (isRevokedClientToken(token)) {
                return clientApiError(HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点已被撤销");
            }
            List<TincNodeMange> exactNodes = findExactNodes(nodeName);
            if (exactNodes.isEmpty()) {
                log.error("节点不存在: {}", nodeName);
                return clientApiError(HttpStatus.NOT_FOUND, "CLIENT_NODE_NOT_FOUND", "节点不存在");
            }

            TincNodeMange node;
            try {
                node = findTokenBoundNode(exactNodes, token);
                if (node == null) {
                    return clientApiError(HttpStatus.UNAUTHORIZED, "CLIENT_TOKEN_INVALID", "客户端会话无效或已过期");
                }
            } catch (Exception e) {
                log.error("客户端公钥上传会话校验失败，错误类型={}", e.getClass().getSimpleName());
                return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, "CLIENT_SESSION_UNAVAILABLE", "客户端会话服务不可用");
            }

            if (!TincClientRouteSnapshot.eligible(node)) {
                return clientApiError(HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点已被撤销或禁用");
            }

            if (!isValidIpv4(node.getNetworkIp())) {
                return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_PUBLIC_KEY_INVALID", "节点 IPv4 配置无效");
            }

            TincNetworkMange network = resolveNetworkForNode(node);
            if (network == null || !isValidTincIdentifier(network.getNetworkName())) {
                log.error("网络不存在: {}", node.getNetworkName());
                return clientApiError(HttpStatus.NOT_FOUND, "CLIENT_NETWORK_NOT_FOUND", "网络不存在或名称无效");
            }

            // Reject invalid client material before resolving or contacting the gateway.
            String cleanPubKey;
            try {
                cleanPubKey = validateClientPublicKey(publicKeyContent, node.getNetworkIp());
            } catch (Exception e) {
                return clientApiError(HttpStatus.BAD_REQUEST, "CLIENT_PUBLIC_KEY_INVALID", "公钥格式或节点子网无效");
            }

            MangeServer server = resolveServerForNetwork(network);
            if (server == null || StringUtils.isEmpty(server.getServerIp())) {
                log.error("网络未关联可用网关服务器");
                return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_UNAVAILABLE", "网关服务器不可用");
            }
            String mainHostContent = tincRuntimeRouter.readServerMaster(server, network.getNetworkName());
            if (StringUtils.isEmpty(mainHostContent)) {
                return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_HOST_UNAVAILABLE", "网关主机配置缺失");
            }
            String validatedMainHost;
            try {
                validatedMainHost = validateServerMasterHost(mainHostContent);
            } catch (Exception e) {
                log.error("网关主机配置校验失败，错误类型={}", e.getClass().getSimpleName());
                return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_HOST_UNAVAILABLE", "网关主机配置不可用");
            }

            // 工具层按节点串行执行“回执校验 → 远程原子写入 → HUP → 本地提交”，
            // 防止并发重试重复推送，也不把没有远程成功回执的历史本地文件当作幂等成功。
            AccessPeerSpec peer = new AccessPeerSpec();
            peer.setNodeName(nodeName);
            peer.setSubnet(node.getNetworkIp() + "/32");
            peer.setPublicKey(cleanPubKey);
            java.util.concurrent.locks.ReentrantLock nodeLock = TincClientLifecycleLocks.forNode(node.getId());
            nodeLock.lock();
            try {
                TincNodeMange current = nodeMangeService.selectTincNodeMangeById(node.getId());
                TincNetworkMange currentNetwork = current == null ? null : resolveNetworkForNode(current);
                if (current == null || !TincClientRouteSnapshot.eligible(current)
                        || currentNetwork == null || !Objects.equals(currentNetwork.getId(), network.getId())
                        || !Objects.equals(current.getNetworkIp(), node.getNetworkIp())) {
                    return clientApiError(HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点授权已变化，请重新登录");
                }
                try {
                    if (!sessionStore.isValid(node.getId(), token)) {
                        return clientApiError(HttpStatus.GONE, "CLIENT_NODE_REVOKED", "节点授权已变化，请重新登录");
                    }
                } catch (Exception e) {
                    return clientApiError(HttpStatus.SERVICE_UNAVAILABLE,
                            "CLIENT_SESSION_UNAVAILABLE", "客户端会话服务不可用");
                }
                boolean changed = tincRuntimeRouter.upsertPeer(server, network.getNetworkName(), peer).isChanged();

                // 只写配置状态；同公钥重试也补写上次 Runtime 成功后的数据库状态。
                try {
                    int updated = nodeMangeService.markClientConfigured(node.getId());
                    if (updated != 1 && (updated != 0 || !isClientAlreadyConfigured(node.getId()))) {
                        log.warn("节点配置状态未确认: nodeId={}, updatedRows={}", node.getId(), updated);
                        return clientApiError(HttpStatus.SERVICE_UNAVAILABLE,
                                "CLIENT_CONFIG_STATE_PERSIST_FAILED", "公钥已应用，但节点配置状态保存失败，请稍后重试公钥上传");
                    }
                } catch (Exception e) {
                    log.error("节点配置状态保存失败: nodeId={}, errorType={}",
                            node.getId(), e.getClass().getSimpleName());
                    return clientApiError(HttpStatus.SERVICE_UNAVAILABLE,
                            "CLIENT_CONFIG_STATE_PERSIST_FAILED", "公钥已应用，但节点配置状态保存失败，请稍后重试公钥上传");
                }
                if (changed) {
                    log.info("节点 [{}] 公钥已推送至对应网关的 hosts 目录", nodeName);
                } else {
                    log.info("节点 [{}] 上传的公钥未变化，不重复推送或重载网关", nodeName);
                }

                log.info("服务器主机配置已返回，公钥变更={}", changed);
                return ResponseEntity.ok()
                        .contentType(MediaType.TEXT_PLAIN)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .body(validatedMainHost);
            } finally {
                nodeLock.unlock();
            }
        } catch (TincRuntimeException e) {
            log.warn("公钥上传后网络未就绪: netCode={}", e.getCode());
            return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, e.getCode().name(), e.getMessage());
        } catch (AccessAgentException e) {
            log.warn("公钥上传访问 Access Agent 失败: code={}", e.getCode());
            return clientApiError(HttpStatus.SERVICE_UNAVAILABLE, e.getCode(), e.getMessage());
        } catch (Exception e) {
            log.error("公钥上传接口异常，错误类型={}", e.getClass().getSimpleName());
            return clientApiError(HttpStatus.BAD_GATEWAY, "GATEWAY_KEY_APPLY_FAILED", "网关公钥应用失败");
        }
    }

    /**
     * 客户端上报自身配置启动结果或在线状态
     */
    @PostMapping("/status/update")
    public JSONObject editAddInfo(@RequestBody(required = false) Map<String, String> params,
                                  javax.servlet.http.HttpServletResponse response) {
        log.info("========== 客户端状态上报接口被调用 ==========");

        if (params == null) {
            return clientStateError(response, HttpStatus.BAD_REQUEST,
                    "CLIENT_REQUEST_INVALID", "请求体必须为 JSON 对象");
        }

        String nodeName = params.get("sid");
        String token = params.get("token");
        String type = params.get("type");
        String result = params.get("result");
        String details = params.get("details");

        log.info("状态上报: sid={}, type={}, result={}, details长度={}", nodeName, type, result,
                details == null ? 0 : details.length());

        try {
            if (!isValidTincIdentifier(nodeName)
                    || !("add".equals(type) || "edit".equals(type))
                    || !("success".equals(result) || "fail".equals(result))
                    || (details != null && details.length() > 2048)) {
                return clientStateError(response, HttpStatus.BAD_REQUEST,
                        "CLIENT_STATUS_INVALID", "状态上报参数无效");
            }
            if (isRevokedClientToken(token)) {
                return clientStateError(response, HttpStatus.GONE,
                        "CLIENT_NODE_REVOKED", "节点已被撤销");
            }

            TincNodeMange node = findTokenBoundNode(findExactNodes(nodeName), token);
            if (node == null) {
                return clientStateError(response, HttpStatus.UNAUTHORIZED,
                        "CLIENT_TOKEN_INVALID", "客户端会话无效或已过期");
            }
            if (!TincClientRouteSnapshot.eligible(node)) {
                return clientStateError(response, HttpStatus.GONE,
                        "CLIENT_NODE_REVOKED", "节点已被撤销或禁用");
            }

            // 只更新状态列，禁止把查询得到的 password 等敏感字段重新提交给 Mapper。
            TincNodeMange statusUpdate = new TincNodeMange();
            statusUpdate.setId(node.getId());
            if ("success".equals(result)) {
                statusUpdate.setStatus("配置成功");
                statusUpdate.setNodeStatus("在线");
            } else {
                statusUpdate.setStatus("配置失败");
                statusUpdate.setNodeStatus("离线");
            }

            int updated = nodeMangeService.updateClientStatus(node.getId(),
                    statusUpdate.getStatus(), statusUpdate.getNodeStatus());
            if (updated != 1 && (updated != 0 || !isClientStatusPersisted(node.getId(), statusUpdate))) {
                log.warn("节点状态上报未持久化: nodeId={}, updatedRows={}", node.getId(), updated);
                return clientStateError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "CLIENT_STATUS_UPDATE_FAILED", "状态上报服务暂时不可用");
            }
            log.info("节点状态已更新: {}, 状态: {}", node.getNodeName(), statusUpdate.getStatus());

            JSONObject resp = new JSONObject();
            resp.put("status", "success");
            return resp;
        } catch (Exception e) {
            log.error("客户端状态上报接口异常，错误类型={}", e.getClass().getSimpleName());
            return clientStateError(response, HttpStatus.SERVICE_UNAVAILABLE,
                    "CLIENT_STATUS_UPDATE_FAILED", "状态上报服务暂时不可用");
        }
    }

    /**
     * 客户端心跳接口，维持节点在线状态
     */
    @PostMapping("/keepalive")
    public JSONObject keepAlive(@RequestBody(required = false) Map<String, String> params,
                                javax.servlet.http.HttpServletResponse response) {
        long startedNanos = System.nanoTime();
        String requestId = java.util.UUID.randomUUID().toString();
        response.setHeader("X-Tinc-Request-Id", requestId);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        JSONObject result = new JSONObject();
        Long nodeId = null;
        String stage = "REQUEST_VALIDATE";

        try {
            if (params == null) {
                return keepaliveError(response, HttpStatus.BAD_REQUEST,
                        "CLIENT_REQUEST_INVALID", "请求体必须为 JSON 对象", nodeId, stage, startedNanos, requestId);
            }
            String nodeName = params.get("sid");
            String token = params.get("token");
            stage = "SID_VALIDATE";
            if (!isValidTincIdentifier(nodeName)) {
                return keepaliveError(response, HttpStatus.BAD_REQUEST,
                        "CLIENT_SID_INVALID", "节点名称无效", nodeId, stage, startedNanos, requestId);
            }
            stage = "TOKEN_REVOKE_CHECK";
            if (isRevokedClientToken(token)) {
                return keepaliveError(response, HttpStatus.GONE,
                        "CLIENT_NODE_REVOKED", "节点已被撤销", nodeId, stage, startedNanos, requestId);
            }

            stage = "TOKEN_AUTH";
            TincNodeMange node = findTokenBoundNode(findExactNodes(nodeName), token);
            if (node == null) {
                return keepaliveError(response, HttpStatus.UNAUTHORIZED,
                        "CLIENT_TOKEN_INVALID", "客户端会话无效或已过期", nodeId, stage, startedNanos, requestId);
            }
            nodeId = node.getId();
            stage = "NODE_AUTHORIZATION";
            if (!TincClientRouteSnapshot.eligible(node)) {
                return keepaliveError(response, HttpStatus.GONE,
                        "CLIENT_NODE_REVOKED", "节点已被撤销或禁用", nodeId, stage, startedNanos, requestId);
            }
            stage = "NETWORK_RESOLVE";
            TincNetworkMange network = resolveNetworkForNode(node);
            if (network == null) {
                return keepaliveError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE", "授权路由暂时不可用", nodeId, stage, startedNanos, requestId);
            }
            stage = "ROUTE_SNAPSHOT";
            TincClientRouteSnapshot.Snapshot snapshot;
            try {
                snapshot = routeSnapshot.build(node, network);
            } catch (RuntimeException e) {
                log.warn("心跳路由快照不可用: requestId={}, nodeId={}, errorType={}",
                        requestId, node.getId(), e.getClass().getSimpleName());
                return keepaliveError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE", "授权路由暂时不可用", nodeId, stage, startedNanos, requestId);
            }

            stage = "STATUS_PERSIST";
            TincNodeMange heartbeatUpdate = new TincNodeMange();
            heartbeatUpdate.setId(node.getId());
            heartbeatUpdate.setNodeStatus("在线");
            int updated = nodeMangeService.updateClientStatus(node.getId(), null, "在线");
            if (updated != 1 && (updated != 0 || !isClientStatusPersisted(node.getId(), heartbeatUpdate))) {
                log.warn("客户端心跳未持久化: requestId={}, nodeId={}, updatedRows={}",
                        requestId, node.getId(), updated);
                return keepaliveError(response, HttpStatus.SERVICE_UNAVAILABLE,
                        "CLIENT_KEEPALIVE_FAILED", "心跳服务暂时不可用", nodeId, stage, startedNanos, requestId);
            }

            // Renew last: a revoked/expired token cannot be restored by a racing heartbeat.
            stage = "TOKEN_RENEW";
            if (!sessionStore.renew(node.getId(), token)) {
                if (isRevokedClientToken(token)) {
                    return keepaliveError(response, HttpStatus.GONE,
                            "CLIENT_NODE_REVOKED", "节点已被撤销", nodeId, stage, startedNanos, requestId);
                }
                return keepaliveError(response, HttpStatus.UNAUTHORIZED,
                        "CLIENT_TOKEN_INVALID", "客户端会话无效或已过期", nodeId, stage, startedNanos, requestId);
            }
            result.put("status", "success");
            result.put("msg", "心跳成功");
            putRouteSnapshot(result, snapshot);
            log.info("客户端心跳结果: requestId={}, outcome=LEASE_ISSUED, httpStatus=200, nodeId={}, networkId={}, "
                            + "routeRevision={}, routeCount={}, leaseSeconds={}, elapsedMs={}",
                    requestId, nodeId, network.getId(), snapshot.getRevision(), snapshot.getRoutes().size(),
                    TincClientSessionStore.ROUTE_LEASE_SECONDS, elapsedMillis(startedNanos));
        } catch (Exception e) {
            log.warn("客户端心跳异常: requestId={}, nodeId={}, stage={}, errorType={}",
                    requestId, nodeId, stage, e.getClass().getSimpleName());
            return keepaliveError(response, HttpStatus.SERVICE_UNAVAILABLE,
                    "CLIENT_KEEPALIVE_FAILED", "心跳服务暂时不可用", nodeId, stage, startedNanos, requestId);
        }

        return result;
    }

    private void addToZip(ZipOutputStream zos, String fileName, String content) throws IOException {
        ZipEntry entry = new ZipEntry(fileName);
        zos.putNextEntry(entry);
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    /**
     * 客户端仅接收网关连接所需的 host 指令和 PKCS#1 RSA 公钥，不能把网关目录中的
     * 任意 Tinc 扩展指令或脚本透传给客户端。
     */
    private String validateServerMasterHost(String content) throws IOException {
        boolean inPublicKey = false;
        boolean hasPublicKey = false;
        boolean hasPublicKeyEnd = false;
        boolean hasAddress = false;
        boolean hasPort = false;
        boolean hasSubnet = false;
        StringBuilder publicKeyBase64 = new StringBuilder();

        for (String line : content.replace("\r\n", "\n").split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            if (hasPublicKeyEnd) {
                throw new IOException("网关 hosts/server_master 的 RSA 公钥后包含额外内容");
            }
            if (RSA_PUBLIC_KEY_BEGIN.equals(line)) {
                if (inPublicKey || hasPublicKey) {
                    throw new IOException("网关 hosts/server_master 包含重复或嵌套的 RSA 公钥块");
                }
                inPublicKey = true;
                hasPublicKey = true;
                continue;
            }
            if (RSA_PUBLIC_KEY_END.equals(line)) {
                if (!inPublicKey) {
                    throw new IOException("网关 hosts/server_master 的 RSA 公钥结束标记无效");
                }
                inPublicKey = false;
                hasPublicKeyEnd = true;
                continue;
            }
            if (inPublicKey) {
                if (!PEM_BASE64_LINE.matcher(line).matches()) {
                    throw new IOException("网关 hosts/server_master 包含无效的 RSA 公钥内容");
                }
                publicKeyBase64.append(line);
                continue;
            }
            if (line.startsWith("Address = ")) {
                String address = line.substring("Address = ".length());
                if (hasAddress || !isValidHostAddress(address)) {
                    throw new IOException("网关 hosts/server_master 的 Address 无效或重复");
                }
                hasAddress = true;
            } else if (line.startsWith("Port = ")) {
                if (hasPort || !isValidPort(line.substring("Port = ".length()))) {
                    throw new IOException("网关 hosts/server_master 的 Port 无效或重复");
                }
                hasPort = true;
            } else if (line.startsWith("Subnet = ")) {
                String subnet = line.substring("Subnet = ".length());
                if (hasSubnet || !subnet.endsWith("/32")
                        || !isValidIpv4(subnet.substring(0, subnet.length() - 3))) {
                    throw new IOException("网关 hosts/server_master 的 Subnet 无效或重复");
                }
                hasSubnet = true;
            } else {
                throw new IOException("网关 hosts/server_master 包含不允许的指令");
            }
        }
        if (!hasAddress || !hasSubnet || !hasPublicKey || publicKeyBase64.length() == 0
                || !hasPublicKeyEnd || inPublicKey) {
            throw new IOException("网关 hosts/server_master 缺少必要的 Address、Subnet 或 PKCS#1 RSA 公钥");
        }
        try {
            RSAPublicKey publicKey = RSAPublicKey.getInstance(
                    ASN1Primitive.fromByteArray(Base64.getDecoder().decode(publicKeyBase64.toString())));
            if (!isValidRsaPublicKey(publicKey)) {
                throw new IOException("网关 hosts/server_master 的 RSA 公钥位数无效");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("网关 hosts/server_master 不是有效的 PKCS#1 RSA 公钥", e);
        }
        return content.replace("\r\n", "\n");
    }

    private boolean isValidHostAddress(String address) {
        if (!HOST_ADDRESS.matcher(address).matches() || address.startsWith(".") || address.endsWith(".")
                || address.contains("..")) {
            return false;
        }
        for (String label : address.split("\\.")) {
            if (label.length() > 63 || !Character.isLetterOrDigit(label.charAt(0))
                    || !Character.isLetterOrDigit(label.charAt(label.length() - 1))) {
                return false;
            }
        }
        return true;
    }

    private boolean isValidPort(String port) {
        if (port == null || !port.matches("[0-9]{1,5}")) {
            return false;
        }
        try {
            int value = Integer.parseInt(port);
            return value >= 1 && value <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean isValidIpv4(String address) {
        if (address == null) {
            return false;
        }
        String[] parts = address.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            try {
                if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private boolean isValidTincIdentifier(String value) {
        return value != null && TINC_IDENTIFIER.matcher(value).matches()
                && !WINDOWS_RESERVED_NAME.matcher(value).matches();
    }

    private List<TincNodeMange> findExactNodes(String nodeName) {
        List<TincNodeMange> matches = nodeMangeService.selectByNodeNameExact(nodeName);
        return matches == null ? java.util.Collections.emptyList() : matches;
    }

    private boolean isClientAlreadyConfigured(Long nodeId) {
        TincNodeMange current = nodeMangeService.selectTincNodeMangeById(nodeId);
        return TincClientRouteSnapshot.eligible(current) && "已配置".equals(current.getStatus());
    }

    private boolean isClientStatusPersisted(Long nodeId, TincNodeMange expected) {
        TincNodeMange current = nodeMangeService.selectTincNodeMangeById(nodeId);
        return TincClientRouteSnapshot.eligible(current)
                && (expected.getStatus() == null || Objects.equals(expected.getStatus(), current.getStatus()))
                && (expected.getNodeStatus() == null
                        || Objects.equals(expected.getNodeStatus(), current.getNodeStatus()));
    }

    private TincNodeMange findTokenBoundNode(List<TincNodeMange> candidates, String token) throws Exception {
        if (StringUtils.isEmpty(token)) {
            return null;
        }
        for (TincNodeMange candidate : candidates) {
            if (candidate.getId() != null && sessionStore.isValid(candidate.getId(), token)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean isRevokedClientToken(String token) throws Exception {
        return sessionStore.isRevoked(token);
    }

    private void putRouteSnapshot(JSONObject response, TincClientRouteSnapshot.Snapshot snapshot) {
        response.put("allowed_routes", snapshot.getRoutes());
        response.put("route_revision", snapshot.getRevision());
        response.put("route_lease_seconds", TincClientSessionStore.ROUTE_LEASE_SECONDS);
    }

    private TincNetworkMange findExactNetwork(String networkName) {
        if (!isValidTincIdentifier(networkName)) {
            return null;
        }
        return networkMangeService.selectByNetworkNameExact(networkName);
    }

    private MangeServer findExactServer(String serverName) {
        if (StringUtils.isEmpty(serverName)) {
            return null;
        }
        return mangeServerService.selectByServerNameExact(serverName);
    }

    private TincNetworkMange resolveNetworkForNode(TincNodeMange node) {
        if (node.getNetworkId() != null) {
            TincNetworkMange network = networkMangeService.selectTincNetworkMangeById(node.getNetworkId());
            if (network == null) {
                throw new IllegalStateException("节点关联的网络不存在");
            }
            return network;
        }
        log.warn("客户端节点缺少 network_id，使用已弃用的精确名称回退: nodeId={}", node.getId());
        return findExactNetwork(node.getNetworkName());
    }

    private MangeServer resolveServerForNetwork(TincNetworkMange network) {
        if (network.getServerId() != null) {
            MangeServer server = mangeServerService.selectMangeServerById(network.getServerId());
            if (server == null) {
                throw new IllegalStateException("网络关联的服务器不存在");
            }
            return server;
        }
        log.warn("客户端网络缺少 server_id，使用已弃用的精确名称回退: networkId={}", network.getId());
        return findExactServer(network.getServerName());
    }

    private String validateClientPublicKey(String content, String networkIp) throws Exception {
        if (StringUtils.isEmpty(content) || StringUtils.isEmpty(networkIp)) {
            throw new IOException("公钥或节点地址不能为空");
        }
        String normalized = content.replace("\r\n", "\n").trim();
        String expectedSubnet = "Subnet = " + networkIp + "/32";
        int begin = normalized.indexOf(RSA_PUBLIC_KEY_BEGIN);
        int end = normalized.indexOf(RSA_PUBLIC_KEY_END);
        if (begin <= 0 || end <= begin || !expectedSubnet.equals(normalized.substring(0, begin).trim())
                || !normalized.substring(end + RSA_PUBLIC_KEY_END.length()).trim().isEmpty()) {
            throw new IOException("公钥上传内容必须为当前节点的 Subnet 与 PKCS#1 RSA 公钥");
        }
        String pem = normalized.substring(begin, end + RSA_PUBLIC_KEY_END.length());
        String base64 = pem.substring(RSA_PUBLIC_KEY_BEGIN.length(), pem.length() - RSA_PUBLIC_KEY_END.length())
                .replaceAll("\\s", "");
        if (!PEM_BASE64_LINE.matcher(base64).matches()) {
            throw new IOException("RSA 公钥 Base64 内容无效");
        }
        RSAPublicKey publicKey = RSAPublicKey.getInstance(ASN1Primitive.fromByteArray(Base64.getDecoder().decode(base64)));
        if (!isValidRsaPublicKey(publicKey)) {
            throw new IOException("RSA 公钥位数必须在 2048 到 8192 之间");
        }
        return RSA_PUBLIC_KEY_BEGIN + "\n" + wrapBase64(base64) + "\n" + RSA_PUBLIC_KEY_END + "\n";
    }

    private boolean isValidRsaPublicKey(RSAPublicKey publicKey) {
        int bits = publicKey.getModulus().bitLength();
        return bits >= 2048 && bits <= 8192
                && publicKey.getModulus().signum() > 0
                && publicKey.getModulus().testBit(0)
                && publicKey.getPublicExponent().compareTo(java.math.BigInteger.valueOf(3)) >= 0
                && publicKey.getPublicExponent().testBit(0);
    }

    private String wrapBase64(String base64) {
        StringBuilder result = new StringBuilder(base64.length() + base64.length() / 64 + 1);
        for (int start = 0; start < base64.length(); start += 64) {
            result.append(base64, start, Math.min(start + 64, base64.length())).append('\n');
        }
        return result.toString().trim();
    }

    private String requestString(JSONObject request, String field) {
        Object value = request.get(field);
        return value instanceof String ? (String) value : null;
    }

    private ResponseEntity<byte[]> clientApiError(HttpStatus status, String code, String message) {
        JSONObject result = new JSONObject();
        result.put("code", code);
        result.put("msg", message);
        byte[] body = result.toJSONString().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentLength(body.length)
                .body(body);
    }

    private JSONObject clientStateError(javax.servlet.http.HttpServletResponse response, HttpStatus status,
                                        String code, String message) {
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        JSONObject result = new JSONObject();
        result.put("status", "error");
        result.put("code", code);
        result.put("msg", message);
        return result;
    }

    private JSONObject keepaliveError(javax.servlet.http.HttpServletResponse response, HttpStatus status,
                                      String code, String message, Long nodeId, String stage, long startedNanos,
                                      String requestId) {
        log.warn("客户端心跳结果: requestId={}, outcome=REJECTED, httpStatus={}, code={}, nodeId={}, "
                        + "stage={}, elapsedMs={}",
                requestId, status.value(), code, nodeId, stage, elapsedMillis(startedNanos));
        return clientStateError(response, status, code, message);
    }

    private static long elapsedMillis(long startedNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private void writeClientApiError(javax.servlet.http.HttpServletResponse response, HttpStatus status,
                                     String code, String message) throws IOException {
        response.reset();
        response.setStatus(status.value());
        response.setHeader(HttpHeaders.CONTENT_TYPE, "application/json");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        JSONObject result = new JSONObject();
        result.put("code", code);
        result.put("msg", message);
        byte[] body = result.toJSONString().getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.flushBuffer();
    }

}
