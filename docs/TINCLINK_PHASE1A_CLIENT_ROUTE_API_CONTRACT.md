# TincLink Phase 1A 客户端路由与会话 API 契约

本文件描述当前 Java 服务端源码的接口事实。`allowed_routes` 保持已有 `string[]` 形态，以兼容当前 Rust 客户端；示例中的 `scope` 对象数组**没有**替换现有字段。配置 ZIP 的两项安全白名单未变。

Phase 1C-S 已以 Spring MVC HTTP/JSON 测试及隔离 Redis 集成测试核对路由与会话字段；实际脱敏响应与当时的验证边界见 [Phase 1C-S 集成报告](TINCLINK_PHASE1C_SERVER_INTEGRATION_REPORT.md)。本文以当前服务端源码为准，线上是否生效仍须核对实际部署版本。

## 1. 登录

`POST /api/tinc/client/login`，`Content-Type: application/json`。

请求体：`{"accessCode":"TL-XXXX-XXXX","password":"..."}`。`access_code` 是 `accessCode` 的兼容别名；仅旧客户端可用 `sid` 代替接入码，且节点名全局不唯一时拒绝。不能通过请求指定 `networkId`、对端 IP 或路由。

登录收到 JSON `null` 或空请求体时返回 HTTP 400、`status: 0`、`code: "CLIENT_REQUEST_INVALID"`，不调用登录限流、节点认证或 Token 签发，也不返回路由快照。登录错误继续使用旧客户端兼容的数字 `status`。

成功为 HTTP 200、JSON：

```json
{
  "status": 1,
  "sid": "client_a",
  "access_code": "TL-XXXX-XXXX",
  "token": "<opaque-token>",
  "net_name": "new_network",
  "network_id": 8,
  "node_id": 5,
  "node_ip": "10.0.11.211",
  "msg": "登录成功",
  "allowed_routes": ["10.0.11.1/32", "10.0.11.212/32"],
  "route_revision": "routes-<64位小写SHA-256十六进制>",
  "route_lease_seconds": 120
}
```

`status` 为旧协议的数字；`token` 是不透明凭据，服务端只在 Redis 保存其 SHA-256 索引，不应写入日志。旧成功字段均保留。

## 2. Keepalive

`POST /api/tinc/client/keepalive`，`Content-Type: application/json`。

请求体：`{"sid":"client_a","token":"<opaque-token>"}`。成功为 HTTP 200：

```json
{
  "status": "success",
  "msg": "心跳成功",
  "allowed_routes": ["10.0.11.1/32", "10.0.11.212/32"],
  "route_revision": "routes-<64位小写SHA-256十六进制>",
  "route_lease_seconds": 120
}
```

Keepalive 不轮换 `token`，只在旧 Token 尚有效、节点仍获授权、Redis 原子校验成功时延长其 1800 秒 TTL。已过期或已撤销 Token 不会复活。

新版服务端中，进入 Keepalive Controller 的请求在成功及业务错误响应上均带 `X-Tinc-Request-Id: <UUID>` 和 `Cache-Control: no-store`。请求编号每次重新生成，与服务端“客户端心跳结果”日志中的 `requestId` 对应；它不包含 Token、节点身份或授权信息，不改变 JSON 响应和租约语义。客户端可以在脱敏诊断日志中记录该响应头；旧版服务端没有此头时，客户端仍应按原有 HTTP 状态、业务码和租约字段处理。网络失败或请求体在进入 Controller 前被 Spring MVC 拒绝时可能没有该编号，不能据此断言客户端没有尝试发送。此新增响应头须部署新版 Management 后才在线上生效。

Keepalive 收到 JSON `null` 或空请求体时返回 HTTP 400、`status: "error"`、`code: "CLIENT_REQUEST_INVALID"`，并保留上述请求编号与禁止缓存响应头；响应不包含路由快照或新租约。无法解析的畸形 JSON 仍可能在进入 Controller 前由 Spring MVC 拒绝，因此不保证带请求编号。

## 3. 路由快照

`allowed_routes` 必填、类型 `string[]`；每项为规范 IPv4 `/32` CIDR。数组首项为当前 Network 网段的网关 `.1/32`（隐含 `gateway` 范围），其余为同一 `network_id` 下符合接入资格的其他节点（隐含 `peer` 范围），按字符串升序、去重；不含自身、跨网节点、已撤销/禁用节点或非法地址。离线但仍获授权的节点继续存在。最大 1024 项，含网关。该数组是客户端路由期望快照，**不是** Tinc 数据面的 ACL 或已建立直连的断开证明。

`route_revision` 必填、类型 `string`，计算为 `routes-SHA256(UTF-8规范内容)`；规范内容依次是 `gateway=<CIDR>\n`、每条排序后的 `peer=<CIDR>\n`。同一授权 CIDR 集合及网关/对端角色产生相同版本；路由增减或网关变化会改变版本；Keepalive、节点在线/离线、数组查询顺序不会改变版本。版本和路由来自同一成员查询的内存快照。`route_revision` 不代表数据面已握手。

`route_lease_seconds` 必填、正整数秒，当前为 `120`。成功响应到达客户端时获得新的租约；下一次成功 Keepalive 续租。服务端 Token TTL 为 1800 秒且成功 Keepalive 在返回前续期，因此租约短于 Token TTL。HTTP 错误、超时或缺少成功响应都**不签发**新租约。短时 503/网络异常可以在当前租约内重试；租约过期后不得把旧快照视为仍获授权。401/410 是会话失效/撤销，与可重试的 503 不同。客户端具体路由操作由客户端项目自行决定。

## 4. 错误响应

失败时不返回 `allowed_routes`、`route_revision` 或 `route_lease_seconds`。登录和 Keepalive 空请求体均为 400 `CLIENT_REQUEST_INVALID`。登录保留旧 `status:0` + `code` + `msg` 包装：错误凭据、非法 SID、旧 SID 歧义、无效节点地址或网络缺失当前可能是 HTTP 200；限流为 429 `CLIENT_LOGIN_RATE_LIMITED`；已禁用/撤销节点为 410 `CLIENT_NODE_REVOKED`；路由查询失败为 503 `CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE`；Redis/会话不可用为 503 `CLIENT_SESSION_UNAVAILABLE` 或 `CLIENT_LOGIN_LIMITER_UNAVAILABLE`。

Keepalive 错误体为 `{"status":"error","code":"...","msg":"..."}`：400 `CLIENT_REQUEST_INVALID` 或 `CLIENT_SID_INVALID`，401 `CLIENT_TOKEN_INVALID`，410 `CLIENT_NODE_REVOKED`，503 `CLIENT_ROUTE_SNAPSHOT_UNAVAILABLE` 或 `CLIENT_KEEPALIVE_FAILED`。物理删除后节点不存在时，旧 Token 也不能访问 API；具体错误可能是 404 `CLIENT_NODE_NOT_FOUND` 或 401，而不保证始终为 410。客户端须同时判断 HTTP 状态和 `status/code`。

## 5. 其他接口的兼容边界

`POST /api/tinc/client/config/download` 仍只下发 `<netName>/tinc.conf` 和 `<netName>/hosts/server_master`。`POST /api/tinc/client/key/upload` 的成功仍为 `text/plain` 网关 Host 内容。`POST /api/tinc/client/status/update` 请求格式未变。上述接口继续验证原有节点 Token，并在撤销/禁用时拒绝；未新增客户端必须提供的 OS 字段、脚本或路由请求参数。

配置下载和公钥交换都会先校验网关 Host 内容。存在 `Port` 指令时，其值必须为 1～5 位 ASCII 数字且数值在 1～65535 内；带正负号、Unicode 数字或额外空白的值被拒绝，返回 HTTP 503 `GATEWAY_HOST_UNAVAILABLE`，不下发 ZIP 或应用客户端公钥。该检查验证的是 Host 内容格式，不代表已验证端口可达或与实际监听一致。此格式收紧需要部署新版 Management 才生效。

配置下载和状态上报收到 JSON `null` 或完全空请求体时，均返回 HTTP 400、`Cache-Control: no-store`，并在访问节点、会话或 Runtime 前拒绝。两个接口保留各自已有的错误包装：

| 接口 | 错误 JSON |
| --- | --- |
| `/config/download` | `{"code":"CLIENT_REQUEST_INVALID","msg":"请求体必须为 JSON 对象"}` |
| `/status/update` | `{"status":"error","code":"CLIENT_REQUEST_INVALID","msg":"请求体必须为 JSON 对象"}` |

配置下载此时返回 JSON 错误体，不返回 ZIP；状态上报不更新节点状态。两个错误响应均不包含 Token、路由快照或新租约。纯空白请求体由 Spring MVC 在进入 Controller 前返回 HTTP 400，不访问业务服务；此类响应不保证使用上述业务码或带 `Cache-Control: no-store`。畸形 JSON、数组及其他不能转换为对象的请求也可能在进入 Controller 前被拒绝。上述 Controller 行为须部署相应新版 Management 后生效。

只读核对客户端 Phase 1B 源码后，Rust Agent 已在 `crates/vpn-core/src/api.rs` 解析 `allowed_routes`、`route_revision`、`route_lease_seconds`，并在 `crates/vpn-core/src/engine.rs` 使用路由版本与租约截止时间。服务端本阶段未修改或构建客户端；跨项目端到端互操作仍须在隔离环境验证。

### 公钥上传请求体边界

`POST /api/tinc/client/key/upload` 要求具体的 `Content-Type: application/json`（类型名大小写不敏感，允许指定 charset）；通配类型 `*/*`、`application/*`、`application/*+json` 以及其他类型（包括 `application/problem+json`）均不符合契约，返回 HTTP 415 `CLIENT_CONTENT_TYPE_INVALID`。此校验先于请求体内容、大小和业务服务访问。通配类型拒绝行为需要部署新版 Management 才生效。

媒体类型有效时，空请求体、JSON `null` 和纯空白请求体返回 HTTP 400 `CLIENT_REQUEST_INVALID`，不应被解释成上传过大。请求体的 UTF-8 编码超过 `64 * 1024` 字节时才返回 HTTP 413 `CLIENT_REQUEST_TOO_LARGE`，限制包含整个 JSON 请求体，不只计算公钥字段；恰好 64 KiB 继续进行 JSON 和字段校验，并不代表上传成功。该检查在 Controller 收到完整请求体后执行，不替代部署层的请求大小限制。

上述错误使用 `{"code":"...","msg":"..."}` 包装及 `Cache-Control: no-store`，在访问节点、会话与 Runtime 前拒绝；成功上传的 `text/plain` 网关 Host 响应保持不变。空请求体从原先错误的 413 改为 400，需要部署新版 Management 才生效。

公钥内容的格式校验在 Token、节点接入资格、节点 IPv4 和 Network 校验之后、接入服务器查询与 Runtime 调用之前执行。缺失或损坏的公钥、错误的节点 `/32`、非 PKCS#1 RSA 格式返回 HTTP 400 `CLIENT_PUBLIC_KEY_INVALID`，不会读取网关 Host、应用公钥或更新配置状态。无效 Token 仍先返回 401，已撤销会话仍先返回 410；合法公钥仍须通过网关 Host 校验和原有写入前授权复核。此顺序需要部署新版 Management 才生效。

## 6. 可重复执行的 Redis 接入回归

Windows 本地可运行（Redis/Maven/Java 须已安装）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/test-client-regression.ps1 -RedisServer <redis-server.exe完整路径> -RedisCli <redis-cli.exe完整路径>
```

脚本拒绝复用已有 16379/16380 监听，创建仅绑定 `127.0.0.1:16379`、不持久化的临时 Redis，通过唯一配置标记确认实例归属，结束时关闭自身进程。16380 保持未监听，供连接失败测试使用。日志保留在被 Git 忽略的 `target/client-regression-*`，Maven 报告在各模块 `target/surefire-reports`。真实 Redis 测试跳过时脚本判为失败。

新增场景使用真实 Controller、路由快照、RedisTemplate/Lettuce 及 Lua，串联登录、配置下载、公钥交换、Token TTL 续期、成员撤销后的快照变化，以及撤销后拒绝心跳、公钥上传和重新登录。节点/网络数据及 Runtime 是测试替身；此测试不覆盖真实数据库事务、管理员撤销 Service、Host 文件删除、Tinc 重载或 P2P 断连。已有真实 Redis 测试另外覆盖过期、并发撤销、凭据轮换和连接失败关闭。

GitHub 后端工作流已配置一次性 Redis service，并显式启用 Lettuce 集成测试；是否通过以对应提交的实际 Actions 结果为准。本机 Docker 未运行，现有数据库程序为 MariaDB 10.4，因此本批不宣称 MySQL 集成或生产端到端验证完成。下一批应补隔离 MySQL Mapper/事务测试，再连接真实隔离 Tinc Runtime。

## 7. 隔离 MySQL Mapper 与事务回归

`TincNodeMySqlIntegrationTest` 通过 `-Dtinclink.test.mysql=true` 显式启用，固定连接 `127.0.0.1:13306/tinclink_test`，用户为 `tinclink_test`，密码从 `TINCLINK_TEST_MYSQL_PASSWORD` 环境变量读取；不加载生产连接配置。测试拒绝 MariaDB 和非空数据库，只创建自身的 `tinc_node` InnoDB fixture，结束时删除该表。该 fixture 不是生产 migration 验证。

测试使用生产 Mapper XML 和 Spring 事务代理，覆盖跨 Network 重名/同 IP 的稳定 ID 查询、接入码唯一约束、晚到状态写入不得复活撤销/禁用节点、`SHA2` 凭据条件升级、接入码轮换成功及失败回滚、网关撤销未确认时节点状态回滚。Redis 和网关在这些测试中是 Mock：只验证数据库结果和调用顺序，不代表跨系统原子性，也不证明 Redis 撤销可随数据库回滚恢复。

GitHub 后端工作流提供一次性 MySQL 8.0 service 并启用该测试。CI 中的数据库口令只用于本次运行的临时数据库，不是线上凭据。普通本地测试未提供该隔离环境时会跳过此类测试；编译通过或跳过不等于 MySQL 实测通过，实际结果以指定提交的 Actions 记录为准。

## 8. MySQL 与 Redis 联合撤销回归

`TincNodeRevocationIntegrationTest` 仅在 `tinclink.test.mysql=true` 和 `tinclink.test.redis.lettuce=true` 同时设置时运行，复用前述空数据库保护和固定隔离端口。测试使用真实 MySQL、生产 Mapper XML、Service 事务代理、RedisTemplate 和会话 Lua；网络/服务器查询与网关 Runtime 保留为测试替身。

四个场景分别检查：网关异常时 SQL 状态回滚但旧 Token 保持撤销，随后管理员重试可以提交撤销并显式恢复接入；网关成功后外层事务回滚仍保留阻断；删除成功后节点记录消失且 Redis 保持永久签发阻断；接入码轮换成功后新码入库、旧会话失效且不调用网关。

数据库回滚不会撤销 Redis 已执行的操作。新版网关撤销通过 `beginRuntimeRevocation` 原子撤销旧会话，并建立无 TTL 的 `tinc:client:runtime-revoke-pending:<nodeId>` 标记；登录签发、会话校验和续租都检查此标记。原 60 秒临时阻断和凭据轮换语义保留，Token TTL / 路由租约仍为 1800 / 120 秒。

非删除操作只有网关确认且 SQL 事务实际提交后，才通过版本匹配的 Lua 清除自己的待完成标记；旧操作不能清除较新撤销的标记。失败、事务回滚或未启用事务同步时保留标记，删除操作永久保留。提交后的 Redis 清理若失败，SQL 可能已经提交，操作仍会报错，须重试管理员撤销流程。不要通过手工删除 Redis 标记恢复授权：先重试并完成撤销，再由管理员显式启用节点；旧会话不会因此复活。

测试在隔离 Redis 中删除临时阻断键来模拟其到期，确认持久标记仍阻止签发；不把此模拟称为真实等待了 60 秒。保障依赖 Redis 标记未丢失，不构成 MySQL/Redis 跨系统原子事务；旧 JAR 不识别新标记，版本回滚须重新核对授权状态。本测试也不证明真实 Host 文件、Tinc 重载或既有 P2P 连接被切断。无 MySQL 的本地运行只能验证编译、配置启动和跳过行为；联合结果须读取启用双服务的 CI 日志。
