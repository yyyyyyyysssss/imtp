# IMTP 全平台客户端 Core（KMP）架构设计方案

> 2026-12-16 · 架构基线文档 · 基于当前最新代码现状编写（已合入：先事务落库再写 Redis 去重与回 ACK、DB `uk_sender_client_msg` 永久幂等、客户端三游标独立维护与实时/分页补拉分离、指数退避重连、分级 ACK 自动重试与重连补发、单路渐进式媒体缓存、Web 端 HttpOnly Cookie 认证改造及离线消息/2FA/多租户/RBAC 清理）。

---

## 1. 设计原则与复用边界

**核心目标：一切非 UI 逻辑下沉到 KMP `core/`，宿主平台只保留 UI 渲染与极薄的系统桥接。**

### 1.1 模块划分与覆盖范围
在仓库根目录下新建独立 Gradle KMP 工程 `core/`，只维护 **2 个构建模块**：
- **`core/protocol`（`org.imtp:protocol`）**：纯 Kotlin，零网络/数据库/框架重依赖；全栈协议定义（Header、Packet、二进制编解码、CRC-16-CCITT、枚举、DTO、WS 帧映射）。
- **`core/engine`（`org.imtp:engine`）**：依赖 `protocol`；收编所有非 UI 客户端能力——认证与 Token 刷新、服务发现/负载均衡、TCP/WS 传输、心跳与指数退避重连、消息 Outbox/分级 ACK 重试、三游标增量同步与实时/分页分离、SQLite 本地存储与全文检索、图片/视频渐进式本地缓存与 LRU 治理、附件分片上传与断点恢复、通讯录资料缓存与拼音索引、通话状态机与信令协调、用户偏好设置持久化。

| 平台 | 接入形式 | 宿主仅需负责（UI + 极薄桥接） |
|---|---|---|
| **Desktop** | JavaFX 21 → Java Facade → `engine` JVM `.jar` | JavaFX 窗口/CSS/托盘、`Platform::runLater`、`sqlite-jdbc` 驱动、文件系统 `Path`、本地媒体播放壳（如给 JavaFX `MediaPlayer` 挂极薄 `127.0.0.1` HTTP 壳消费 `engine` 渐进缓存流）、`webrtc-java` 音视频采集渲染与铃声 |
| **Android** | Kotlin/Compose 或 RN → `engine` `.aar` | 页面 UI、`MainLooper`、`AndroidSqliteDriver`（系统原生 SQLite）、`content://` 文件打开与网络/前后台事件通知、ExoPlayer 播放、Android `libwebrtc`、推送通知、Keystore 凭据安全存放 |
| **iOS** | Swift/SwiftUI 或 RN → `engine` `.xcframework` | 页面 UI、`DispatchQueue.main`、`NativeSqliteDriver`（系统原生 SQLite）、沙箱文件与生命周期事件、AVPlayer 播放、`WebRTC.framework`、APNs、Keychain 凭据安全存放 |
| **Web** | React → `web-ui` 现有轻量 JS（第一阶段不强塞 KMP） | 沿用浏览器 WebSocket + **HttpOnly Cookie**（无 `Authorization` 头、WS 握手自动带 Cookie）+ IndexedDB/Blob；共用同一份协议测试向量、状态机与同步语义。若后续需要四端代码级统一，可将 `engine` 纯状态层编为 Kotlin/JS |

> **与现有 Java 服务端的过渡关系**：首版保持现有 Maven 工程（`common`、`server`、`api`）稳定运行；通过同一组 **Golden Hex 二进制 + JSON 测试向量** 保证 `core/protocol` 与 Java `common` 字节级 100% 一致。稳定后可由 `server`/`api` 消费 `core/protocol` 产出的 JVM `.jar`，`common` 瘦身为服务端工具包（仅留 `Result`、ZK、雪花算法与 Netty 薄分帧壳）。

### 1.2 现有非 UI 代码向 `core/` 归口映射

| 现有代码位置 | 归口到 `core/` 后的目标位置 | 备注 |
|---|---|---|
| `common`: `Header`、`IMTPDecoder`、`IMTPEncoder`、`PacketCodec`、`CRC16Util`、`ConversationIdUtil`、`packet/*`、`enums/*` | `core/protocol` | 纯 Kotlin 字节编解码与强类型 `sealed` Packet 体系；`MessageState` 改为显式固定 `byte code` |
| `desktop`: `ServerAddress*`、`LoadBalancer*`、`ServiceInfo` | `core/engine/connection` | `EndpointProvider` + 随机/轮询节点选择 + 失败节点切源 |
| `desktop`: `AtlasAuthProvider`、`AuthorizationInterceptor`、`OKHttpClientHelper`、`ApiService` | `core/engine/auth` & `core/engine/http` | Ktor Client 统一鉴权头注入、401 与 TCP 鉴权共享单飞刷新、HTTP 有限退避 |
| `desktop`: `Client`、`AuthenticationHandler`、`ClientCmdHandlerHandler`、`context/*` | `core/engine/connection` | `ImtpTransport`（TCP 主力 + WSS 兜底）、心跳、指数退避重连、单飞与连接代际隔离 |
| `desktop`: `ChatStore`（全部非 UI 逻辑：发送/ACK/重连补发/三游标同步/实时与分页分离/已读防抖/通讯录） | `core/engine/message`、`sync`、`contacts` | `desktop` 的 `ChatStore` 瘦身为极薄 `FxChatStoreAdapter`，仅把不可变快照映射到 JavaFX `ObservableList` |
| `desktop`: `LocalDatabase`、`AppPaths`、`AppSettings`、`AppSettingsStore` | `core/engine/storage` & `settings` | SQLDelight 统一 Schema/迁移/FTS5/单写串行；目录迁移（checkpoint → 搬迁 → 重连）；偏好设置入库或统一存储 |
| `desktop`: `MediaCache`、`LocalMediaProxy`（核心渐进下载与缓存状态机）、`ChunkedUploader` | `core/engine/media` & `transfer` | 图片多级缓存（内存分桶 + 负缓存 + 魔数落盘 + 并发去重）、单路渐进式视频缓存引擎（`.part` 共享 + >64KB Range 穿透 + 无锁落盘）、磁盘缓存 LRU 自动淘汰、5 MiB 分片上传 |
| `desktop`: `CallCoordinator`（非 UI 信令路由与通话状态机） | `core/engine/call` | 单会话活动通话隔离、忙线自动回复 `BUSY`、呼叫超时、挂断自动写通话记录；WebRTC 采集渲染留宿主 |
| `desktop`: `PinyinIndexUtil`、`DateTimeFormatterUtil`、`IdGen` | `core/engine/util` | 联系人拼音索引、跨端统一 63 位随机/雪花 `ackId` 生成 |

---

## 2. 工程结构、调用边界与公共门面

### 2.1 `core/` 目录结构

```text
core/
├── settings.gradle.kts
├── protocol/                               # 制品 org.imtp:protocol
│   └── src/
│       ├── commonMain/kotlin/org/imtp/protocol/
│       │   ├── frame/                      # ImtpHeader(24B)、ImtpFrameCodec、StreamDecoder、CRC16
│       │   ├── packet/                     # sealed ImtpPacket（8类Command）及 Body 编解码
│       │   ├── enums/                      # Command、MessageType、MessageState、DeliveryMethod、SignalingType、SystemNotifyType、CallStatus
│       │   ├── dto/                        # MessageMetadata、MessageQuote、UserInfo、UserSessionInfo、MessageInfo、BatchSync*、WebSocketMessage
│       │   └── util/                       # ConversationIdUtil
│       └── commonTest/                     # Golden 字节互测、半包/粘包、CRC 校验、大整数精度用例
└── engine/                                 # 制品 org.imtp:engine（依赖 protocol）
    └── src/
        ├── commonMain/kotlin/org/imtp/engine/
        │   ├── ImtpClient.kt               # 统一对外门面 + ImtpConfig + 领域子服务
        │   ├── auth/                       # AuthSessionManager、TokenProvider、单飞刷新协调器
        │   ├── connection/                 # ImtpTransport(TCP/WSS)、EndpointProvider、LoadBalancer、心跳、指数退避重连状态机
        │   ├── message/                    # Outbox、分级 ACK 重试、重连补发、手动幂等重发、入站去重合并
        │   ├── sync/                       # 三游标同步引擎、串行分页补拉器、冷热历史分页、/around、已读防抖、系统通知处理
        │   ├── storage/                    # SQLDelight Schema(.sq/.sqm)、ChatRepository、FTS5/LIKE 检索、安全目录迁移
        │   ├── contacts/                   # 好友/群/群成员缓存、user_profiles、拼音检索索引
        │   ├── media/                      # ImageCacheManager、ProgressiveMediaCache(单路边下边播落盘)、DiskCacheLruPruner
        │   ├── transfer/                   # FileSource、ChunkedUploadManager、下载去重与 Range 断点下载
        │   ├── call/                       # CallStateMachine、单会话信令隔离与自动 BUSY、通话记录生成
        │   ├── settings/                   # SettingsRepository（跨端偏好与缓存上限配置）
        │   └── http/                       # Ktor HttpClient（Bearer 注入、401 刷新重试、受控退避）
        ├── jvmMain/                        # JavaFX 桌面桥接：sqlite-jdbc Driver、JavaImtpClient(CompletableFuture + Listener)、本地 HTTP 媒体桥
        ├── androidMain/                    # Android 桥接：AndroidSqliteDriver、MainLooper、网络/生命周期钩子
        └── iosMain/                        # iOS 桥接：NativeSqliteDriver、DispatchQueue.main、Swift 友好封装
```

### 2.2 核心并发与生命周期约束
- **一账号一实例**：一个登录账号对应一个 `ImtpClient` 实例；以 `accountEpoch` 彻底隔离切换账号后的迟到回调，以 `connectionEpoch` 丢弃旧连接的失效事件。
- **单写与无阻塞**：SQLite 严格单写协程串行化；所有网络请求、哈希计算、文件分片读取、媒体下载均在事务外执行。
- **持久化为唯一真相**：会话、消息、草稿、未读、上传任务、资料缓存均以 SQLite 为准；瞬时事件流仅传递连接态变化、通话信令、登录失效通知与错误提示。
- **多端桥接约定**：
  - **JavaFX（JVM）**：提供 `JavaImtpClient` 包装，暴露 `CompletableFuture` 与可取消 `Subscription`，所有回调自动通过注入的 `MainThreadDispatcher`（`Platform::runLater`）切回 UI 线程。
  - **RN / Swift / Kotlin**：原生 Kotlin/Swift 直接消费 `StateFlow`/`SharedFlow`；RN 侧使用 Promise + 带版本号事件快照，**所有 64 位 ID / `seq` / `ackId` 跨越 JS 桥时统一序列化为十进制字符串**，防止 IEEE-754 精度丢失；文件只传路径或句柄引用，禁止跨桥传 Base64。

### 2.3 对外统一门面（`ImtpClient`）

```kotlin
interface ImtpClient {
    val connectionState: StateFlow<ConnectionState>
    val currentUser: StateFlow<UserInfo?>
    val events: SharedFlow<TransientEvent>          // AuthExpired / ErrorNotice / SessionDeleted 等

    // 1. 生命周期与网络钩子
    suspend fun login(username: String, password: String): UserInfo
    suspend fun start(accountId: Long, tokens: TokenPair)
    suspend fun stop()                              // 断开连接，保留待发与上传任务
    suspend fun logout()                            // 停止所有任务、释放代理/缓存会话并关闭用户库
    fun reconnectNow()                              // 主动唤醒立即重连（跳出当前长退避）
    fun onNetworkAvailable()                        // 宿主网络恢复或切回前台时调用

    // 2. 会话领域
    val sessions: SessionService
    //    observeSessions(): Flow<List<SessionSnapshot>>
    //    totalUnreadCount(): Flow<Int>
    //    createSession / deleteSession / markRead / saveDraft / loadDraft

    // 3. 消息领域
    val messages: MessageService
    //    observeTimeline(cid, limit): Flow<List<MessageSnapshot>>
    //    loadOlder(cid, beforeSeq, limit): MessagePage
    //    loadAround(cid, targetSeq, before, after): AroundPage
    //    searchLocal(cid?, keyword, limit): List<MessageSnapshot>
    //    sendText / sendMedia / sendFile / sendCallRecord -> localId
    //    resend(localId) / cancel(localId) / deleteMessage(localId)

    // 4. 通讯录与资料领域
    val contacts: ContactService
    //    observeFriends() / observeGroups() / syncContacts() / searchContacts(keywordOrPinyin)

    // 5. 媒体缓存与文件传输领域
    val media: MediaCacheService
    //    resolveImage(url, bucketSize) / openProgressiveMedia(url) / getCachedFile(url)
    //    calculateDiskCacheBytes() / clearDiskCache() / pruneDiskCache()
    val transfers: TransferService
    //    observeTransfer(taskId) / pauseUpload(taskId) / resumeUpload(taskId)

    // 6. 通话状态机与信令协调（媒体采集渲染留宿主）
    val call: CallService
    //    callState: StateFlow<CallState>
    //    signalingEvents: SharedFlow<ActiveCallSignal>
    //    startOutgoing(cid, isVideo) / accept() / reject() / hangUp(sendClose)
    //    sendOffer / sendAnswer / sendCandidate

    // 7. 设置与存储目录治理
    val settings: SettingsService
    //    observeSettings() / updateSettings(...) / migrateDataDir(newDir) / migrateCacheDir(newDir)
}
```

---

## 3. 协议层规范（`core/protocol`）

### 3.1 二进制 TCP v1 线格式（与服务端 `IMTPDecoder` 字节级对齐）

大端序（Big-Endian），单帧结构：`[Header 24B][Body length B][CRC-16-CCITT 2B]`，Body 上限 `10 MiB`（`10 * 1024 * 1024`）。

| 偏移 | 长度 | 字段 | 定义 |
|---|---:|---|---|
| `0` | 1B | `magic` | 固定 `0xDF` |
| `1` | 1B | `ver` | 协议版本（`0x01`） |
| `2` | 8B | `sender` | 发送者用户 ID（`Int64`） |
| `10` | 8B | `receiver` | 接收者 ID（单聊为对方 `userId`，群聊为 `groupId`） |
| `18` | 1B | `reserved` | `bit0`: groupFlag（0单聊/1群聊）；`bit1..2`: codecType（00=BINARY, 01=JSON, 10=PROTOBUF）；`bit3`: compressed；`bit4..7`: 保留 |
| `19` | 1B | `cmd` | 传输层大类指令（`Int8`） |
| `20` | 4B | `length` | Body 字节数（不含 Header 与 2B CRC） |

- **CRC-16-CCITT**：仅覆盖 `Body`，`poly = 0x1021`，`init = 0xFFFF`，空 Body 时为 `0`。

| `cmd` | Packet | Body 布局 | 引擎行为 |
|---:|---|---|---|
| `120` / `-120` | `AuthenticationRequest` / `AuthenticationResponse` | `UTF-8 token` / `UTF-8 userInfoJson + 1B authenticated(0/1)` | 鉴权通过前禁止发送任何业务帧 |
| `32` (`0x20`) | `ChatMessagePacket` | `1B msgType` + `8B ackId` + `8B msgId` + `8B seq` + `8B timestamp` + `4B metaLen` + `metaJson` + `4B contentLen` + `content UTF-8` | 统一承载文本/表情/图片/语音/视频/文件/通话记录；发送正文上限 `64 KiB` UTF-8 |
| `-1` | `MessageStateResponse` | `[可选 UTF-8 text]` + 固定尾 25B（`1B stateCode` + `8B ackId` + `8B msgId` + `8B seq`） | **显式固定码**：`0=DELIVERED`（服务端已持久化）、`1=READ`、`2=FAILED`；禁止依赖枚举 `ordinal` 隐式变化 |
| `33` (`0x21`) | `SignalingPacket` | `1B signalingType` + `4B contentLen` + `content UTF-8` | `PRE_OFFER`/`OFFER`/`ANSWER`/`CANDIDATE`/`BUSY`/`CLOSE` 即时交付，断线不补发 |
| `34` (`0x22`) | `SystemNotifyPacket` | `1B notifyType` + `4B contentLen` + `contentJson UTF-8` | `SESSION_READ` 同步多端已读水位；`SESSION_DELETE` 清理本地会话并拦截旧请求回写 |
| `127` / `-127` | `HeartbeatPingMessage` / `HeartbeatPongMessage` | 空 Body（`length=0`） | 收到 `PING` 立即回 `PONG`；收到任意合法下行帧即刷新链路活跃时间 |

- **安全拆帧校验**：不足 24B 先缓冲等待；校验 `magic`、`ver`、`cmd` 与 `0 <= length <= 10 MiB` 后再等待完整 `length + 2` 字节；先验 CRC 再解析 Body，并逐字段校验剩余字节数。任何非法长度、坏 CRC、未知主命令立即关闭当前连接；连续协议异常停止快速重连并上报诊断日志。未知 `MessageMetadata` JSON 字段保持兼容忽略。
- **逻辑会话键**：单聊 `S:<minUid>_<maxUid>`，群聊 `G:<groupId>`；`sessionId` 仅用于用户侧会话接口。
- **WebSocket 映射**：上行按 `WebSocketMessage` JSON 映射，下行按 `Packet` JSON 映射（不假设上下行字段完全对称）。

---

## 4. 认证、连接、心跳与指数退避重连（`engine/auth` & `connection`）

### 4.1 认证与服务发现
- **认证体系**：系统已精简去除多租户、RBAC、Remember Me、OTT 与 2FA，仅保留标准 JWT `accessToken` + `refreshToken`。
  - 非 Web 客户端（Desktop / Android / iOS）全部走 `Authorization: Bearer <accessToken>`（HTTP）+ `AuthenticationRequest(accessToken)`（TCP）。
  - **单飞刷新（Single-Flight Refresh）**：HTTP 遇到 `401` 与 TCP 收到 `AUTHORIZATION_RES(false)` 共享同一个挂起刷新协程，避免多请求并发刷新触发 Token 轮换冲突；确认刷新失败才切入 `LoginRequired` 状态通知 UI 重登，纯网络失败按退避重连处理。
- **服务发现与负载均衡**：支持直连单节点（`HOST` 模式）与多节点列表/发现源（`CLUSTER` 模式，内置随机/轮询 `NodeSelector`，单节点建连失败自动切换下一候选节点）。

### 4.2 传输层抽象（TCP 主力 + WSS 穿墙兜底）
- 抽象 `ImtpTransport`（`connect` / `send` / `incoming: Flow<ImtpPacket>` / `close`）：
  - **`TcpTransport`（默认）**：基于 Ktor Raw TCP（`noDelay = true`，支持 TLS）+ 每连接独立 `StreamDecoder` + 串行写 `Channel`。
  - **`WebSocketTransport`（可选兜底）**：支持 `wss://` 443 端口对接 `WebSocketServer`，在企业防火墙/DPI 拦截自定义 TCP 端口时可通过配置（`TCP_WITH_WS_FALLBACK`）自动降级，上层心跳、ACK、同步与存储零感知。

### 4.3 连接状态机与指数退避策略

```mermaid
stateDiagram-v2
    [*] --> Stopped
    Stopped --> Connecting : start / reconnectNow
    Connecting --> Authenticating : TCP/WS 建连成功
    Authenticating --> Online : AUTHORIZATION_RES(true)
    Connecting --> Backoff : 建连失败或超时
    Authenticating --> Backoff : 鉴权超时或网络断开
    Authenticating --> LoginRequired : 凭据失效且刷新失败
    Online --> Backoff : 活跃连接断开或读空闲超时
    Backoff --> Connecting : 网络可用且退避到期
    Backoff --> Connecting : reconnectNow (取消退避立即建连)
    LoginRequired --> Connecting : 重新登录
    Online --> Stopped : stop / logout
    Backoff --> Stopped : stop / logout
```

| 机制 | 已对齐线上与桌面端的标准参数与规则 |
|---|---|
| **指数退避 + 抖动** | 基准阶梯 **`1s → 2s → 4s → 8s → 16s → 30s`**（封顶 `30s`），叠加 **±25% 随机抖动**（`[0.75x, 1.25x]`，下限 `500ms`），打散服务端重启惊群 |
| **单飞与过期连接隔离** | 以 `connecting` 标志 + 单一 `reconnectTask` 保证任一时刻最多 1 个建连/待重连任务；`channelInactive` 仅响应当前 `connectionEpoch` 对应的活跃连接，旧连接延迟关闭绝不误杀新连接 |
| **退避归零时机** | **仅在鉴权通过（`Online`）后归零退避计数**（防止 TCP 通但鉴权持续失败导致 1s 高频死循环）；稳定在线前再次断开继续递增退避 |
| **主动快速唤醒** | 提供 `reconnectNow()`（发消息发现断链、用户点击重试、系统网络恢复/回到前台时调用）：重置退避、取消长等待定时器并立即建连 |
| **心跳保活** | 对齐服务端（120s 读空闲 / 60s 写空闲）：客户端写空闲 `45s` 发 `PING`，`90s` 无任意有效下行帧判定死链并主动重连；收到对端 `PING` 立即回 `PONG` |

---

## 5. 强一致消息发送、全链路幂等与分级 ACK 重试（`engine/message`）

### 5.1 服务端已落地的强一致契约（引擎赖以安全重试的基础）
1. **完整事务先落库**：`api` 侧 `UserSocialServiceImpl.saveMessage` 在单一 `@Transactional(rollbackFor = Exception.class)` 事务内原子写入 `im_msg`（带 `client_msg_id`）、`im_conversation_seq`、`im_session`（`INSERT IGNORE` 避开事务内异常冲突）与 `im_user_msg_box`。
2. **数据库级永久幂等**：`im_msg` 具备联合唯一索引 `uk_sender_client_msg(sender_user_id, client_msg_id)` 与 `uk_conv_seq(conversation_id, seq)`。重复提交命中冲突时反查原记录 `(id, seq)` 并标记 `duplicate=true` 返回。
3. **提交成功后才写 Redis 去重 + 回 ACK + 转发**：`server` 侧 Lua 仅读取已提交去重键并分配 `seq`（**绝不提前写去重键**）；待 `saveMessage` 事务提交成功后才写入 **24 小时** Redis 去重缓存（`cacheDedup`），再回 `DELIVERED` ACK 并转发；落库失败直接回 `FAILED`，不写去重键、不转发，彻底消除“ACK 后丢消息”、“未提交前并发重发返回假 ACK”与“幽灵推送”。

### 5.2 客户端三标识与状态流转
- **`localId`**：本地主键，UI 绑定稳定不变。
- **`ackId`（即服务端 `client_msg_id`）**：客户端生成的正 63 位唯一 ID，每条消息仅生成一次，自动重试与手动重发**严格复用原 `ackId`**（修改内容重发才新生成）。
- **`msgId`**：服务端落库确认后的全局唯一 ID。

```text
[含附件] UPLOADING ──(附件全部落盘远端 URL)──▶ QUEUED ─┐
                                                       ├─▶ IN_FLIGHT ──(DELIVERED)──▶ DELIVERED ──▶ READ
[纯文本] ───────────────────────────────────▶ QUEUED ─┘        │
                                                               ├──(超时 4s / 6s)──▶ 自动同 ackId 重发
                                                               ├──(断链暂存)──────▶ 重连鉴权后按序补发
                                                               └──(第 3 次 8s 超时 或 服务端显式 FAILED)──▶ FAILED (手动同 ackId 重发)
```

### 5.3 分级超时自动重试与重连补发规则
- **分级超时阶梯**：**首传等 `4s` → 重试 #1 等 `6s` → 重试 #2 等 `8s`**（共 3 次尝试，总窗口 `18s`），每次调度递增单条目 `generation` 编号防止过期定时器误触发。
- **断链暂存 + 重连即时补发**：发送瞬间若通道未就绪，不立刻标 `FAILED`，保留在待确认队列并调用 `reconnectNow()`；重连鉴权通过后，按 `createdAt` 顺序遍历所有 `IN_FLIGHT` 消息立即补发一次并刷新当前超时定时器。
- **显式拒绝不盲目重试**：收到服务端明确返回的 `MessageState.FAILED` 立即取消定时器并标记 `FAILED`，保留原始载荷供用户点击“发送失败，点击重发”手动触发（仍复用原 `ackId`）。
- **迟到成功 ACK 与 HTTP 先到合并纠偏**：
  - `api` 历史（`/messages`）、增量（`/sync`、`/sync/batch`）与上下文（`/around`）接口返回的 `MessageInfo` 已对**本人发送消息**透出 `clientMsgId`（他人消息置空防泄露）；
  - 即便 ACK 永久丢失、消息先经 HTTP 同步回来，客户端可直接按 `(senderId/self, clientMsgId)` 原地合并到本地待确认/失败记录，补全真实 `msgId`/`seq`、置为 `DELIVERED` 并取消在途重试定时器（终态不可逆，旧失败回调不得覆盖成功）。

---

## 6. 三游标同步引擎与实时/分页补拉分离（`engine/sync`）

> 彻底废除单游标模型（单游标在 `synced=100` 先收到 `102` ACK 时会误推至 `102`，导致晚到的 `101` 被 `incomingSeq <= localSeq` 误杀并永久丢失）。

### 6.1 三游标独立维护

| 游标 | 持久化列 | 语义 | 严格推进规则 |
|---|---|---|---|
| **`syncedSeq`** | `sessions.synced_seq`（兼容旧列 `local_seq`） | 连续已同步水位，确保 `1 .. syncedSeq` 已扫描覆盖 | **仅在两种情况推进**：① 实时帧/ACK **严格连续**（仅允许 `seq == syncedSeq + 1`——新会话首条 `seq=1` 天然满足 `1 == 0 + 1`；老会话新设备 `syncedSeq=0` 收到实时 `seq=501` 必须保持 `syncedSeq=0`，严禁跳过首屏历史同步）；② 单一串行分页同步器拉回服务端权威顺序页后，按**该页实际最大 `seq`**推进（自然跳过服务端永久不存在的空号，避免死循环） |
| **`maxKnownSeq`** | `sessions.max_known_seq` | 任何渠道（会话列表摘要、实时推送、自己 ACK、本地消息表）观察到的最大 `seq` | 始终取 `max`；只要 `maxKnownSeq > syncedSeq` 即存在未同步区间或空洞，必须触发补拉 |
| **`readSeq`** | `sessions.read_seq` | 用户已读水位（多端同步 `SESSION_READ` 取最大值） | 仅在用户查看且**不超过已连续同步可见水位 `syncedSeq`** 时推进并防抖上报（`300ms` 合并）；存在未补齐空洞时绝不越级把漏消息标为已读 |

### 6.2 实时消息路径与分页补拉路径彻底分离
1. **实时路径（轻量、零 HTTP 阻塞）**：
   - 收到 `ChatMessagePacket` 或 `DELIVERED` ACK：
     - **严禁再用 `incomingSeq <= syncedSeq` 一刀切丢弃**，必须按 **`msgId` 与 `(conversationId, seq)` 精确去重**；
     - 立即落库并按 `(seq, timestamp, id)` 权威序插入时间线展示；
     - 更新 `maxKnownSeq = max(maxKnownSeq, seq)`；
     - 若严格连续则推进 `syncedSeq` 并沿已有记录执行 `reconcileContiguousSyncedSeq()`（例如先到 `102`、后到 `101` 时自动连贯推进到 `102`）；
     - 若出现跳号（如 `syncedSeq=100` 收到 `102` 或 `260`）：**保持 `syncedSeq` 不动**，仅调用 `requestGapSync(cid)` 投递一次信号。
2. **单一串行分页补拉器（互斥 + 信号合并）**：
   - 每个会话严格同一时刻最多运行 **1 个**增量同步协程（`syncingDelta` 互斥）；同步期间到达的任意多次跳号推送只置位 `gapSyncPending = true`，本轮结束后若仍有缺口再合并续跑一次，彻底杜绝并发重复 HTTP 拉取。
   - **按页顺序推进（防大空洞跳页）**：通过 `/sync`（或启动/重连批量 `/sync/batch`）按 `cursor = syncedSeq, limit = 100` 循环分页拉取；每拉完一页立即在单事务内入库并**只按该页服务端返回的最大 `seq` 推进 `syncedSeq`**（绝不把内存中乱序先到的 `260` 混进 `101..200` 这一页的最大值里，防止跳过 `201..259`）。
   - **大缺口截断与冷热历史衔接**：缺口 `> 200` 或新设备首装时，直接拉取最新一屏（`/messages`）秒开展示，历史向上翻页优先读本地 SQLite，本地不足且 `history_exhausted == 0` 再按 `beforeSeq` 向服务端拉取回填；跳转定位统一走 `/around`。
   - **晚提交回扫与未读数口径**：
     - 因 Redis 分号早于 DB 事务提交，极端并发下可能出现 `101` 比 `102` 晚几毫秒提交；打开会话、重连或回前台时可对最近一页做一次轻量回扫（独立页游标，只增不减持久 `syncedSeq`，按 `msgId` 合并）。
     - 后续建议服务端将未读计数从 `maxSeq - readSeq` 升级为按可见非本人未读记录聚合，避免空号导致未读数虚高。

---

## 7. 本地数据库存储与目录治理（`engine/storage` & `settings`）

延续**按环境 + `userId` 独立分库**（`u_<userId>.db`），开启 `WAL`、`synchronous=NORMAL`、`foreign_keys=ON`、`busy_timeout=5000`，原生端使用 **SQLDelight**（`.sq` 建表与查询 + `.sqm` 按 `PRAGMA user_version` 增量迁移）。

### 7.1 完整表结构

| 表 | 核心字段与索引 | 职责 |
|---|---|---|
| `sessions` | `id`、`user_id`、`receiver_user_id`、`conversation_id`(UNIQUE)、`delivery_method`、`name`、`avatar`、`last_msg_type/content/user_name/time`、`unread_count`、**`synced_seq`、`max_known_seq`、`read_seq`**、`history_exhausted`、`is_pinned`、`is_muted`、`deleted_boundary_seq`、`updated_at` | 会话列表与三游标持久化；重启重载时若 `stored_synced_seq > 0` 取 `min(stored_synced_seq, msg_max_seq)`，若 `stored_synced_seq == 0` 保持 `0` 触发首屏同步，并用 `max` 校准 `max_known_seq`，保障崩溃后空洞与首屏必恢复 |
| `messages` | `local_id`(PK)、`msg_id`(可空 UNIQUE)、`ack_id`(可空)、`session_id`、`conversation_id`、`seq`、`sender_id`、`receiver_id`、`sender_name`、`sender_avatar`、`is_self`、`type`、`delivery_method`、`content`、`metadata_json`、`timestamp`、`status`、`attempt`、`next_retry_at`、`created_at` | 承载聊天时间线与待发/失败 Outbox（避免双表同步）；索引：`(conversation_id, seq, msg_id)`、`(sender_id, ack_id)` 部分唯一索引（`ack_id > 0`）、`(status, next_retry_at)` |
| `session_drafts` | `session_id`(PK)、`draft_text`、`updated_at` | 输入框草稿持久化 |
| `user_profiles` | `user_id`(PK)、`username`、`nickname`、`nickname_pinyin`、`remark`、`avatar`、`relation_type`、`updated_at` | 好友与群成员资料离线缓存 + 拼音检索支持 |
| `groups` | `group_id`(PK)、`name`、`note`、`avatar`、`member_count`、`updated_at` | 群聊资料缓存 |
| `upload_tasks` | `task_id`(PK)、`local_id`、`role`(MAIN/THUMB)、`source_ref`、`fingerprint`、`size`、`mime`、`upload_id`、`chunk_size`、`total_chunk`、`uploaded_chunks_json`、`status`、`attempt`、`next_retry_at`、`remote_url`、`updated_at`；UNIQUE `(local_id, role)` | 附件分片上传断点恢复与状态追踪 |
| `media_cache_index` | `cache_key`(PK)、`remote_url`、`media_kind`(IMAGE/VIDEO/VOICE/FILE)、`local_rel_path`、`size_bytes`、`mime`、`last_accessed_at`、`created_at` | 统一记录本地媒体磁盘缓存，支撑精确空间统计与 LRU 淘汰 |
| `kv_settings` | `key`(PK)、`value_json`、`updated_at` | 跨端应用非敏感偏好设置（如缓存上限 `maxCacheSizeMb`、提醒开关等） |
| `messages_fts` | `FTS5(msg_id UNINDEXED, session_id UNINDEXED, content)` | 本地全文检索；平台 SQLite 未编译 FTS5 时自动透明降级 `LIKE` |

### 7.2 桌面旧库迁移与目录安全切换
- **旧库平滑升级**：启动检测到 `user_version == 0` 的现有桌面库时，先执行 `PRAGMA wal_checkpoint(TRUNCATE)` 并备份原库，在事务内迁移建新表/补列（旧 `local_seq` 迁为 `synced_seq`，`messages.id` 结合 `status`/`seq` 区分临时 `ackId` 与正式 `msgId`，旧失败项保留但禁止自动重发）、重建 FTS 并校验行数后切换。
- **数据目录迁移**：严格执行 `停写 → WAL checkpoint(TRUNCATE) → 关库 → 搬迁 db 文件 → 重开连接`，避免 Windows 文件句柄占用或 WAL 丢失。

---

## 8. 本地媒体缓存、流式渐进缓存与附件传输（`engine/media` & `transfer`）

将现有 `MediaCache`、`LocalMediaProxy` 的核心非 UI 下载缓存逻辑及 `ChunkedUploader` 统一收编为跨端媒体与传输子系统：

### 8.1 图片与头像多级缓存（`ImageCacheManager`）
- **三层防线**：① 内存字节/解码桶 LRU 缓存（头像统一 `128px` 桶、聊天缩略图统一 `320px` 桶，避免多尺寸重复拉取）；② 失败 URL 负缓存（404/损坏不再滚动反复请求）；③ 磁盘原文件缓存（通过文件头魔数识别 `.jpg/.png/.webp/.gif/.bmp` 原子落盘，大图预览直接复用缩略图磁盘原文件零重复下载）+ `in-flight` 并发请求去重。
- 宿主 UI 只需按返回路径/字节解码为平台图像对象（JavaFX `Image` / Android `Bitmap` / iOS `UIImage`）。

### 8.2 音视频单路渐进式缓存引擎（`ProgressiveMediaCache`）
吸收并泛化桌面端已验证的 `LocalMediaProxy` 渐进式单路缓存机制，使 **Desktop / Android / iOS 全部复用同一套边下边播落盘引擎**：
- **本地命中秒开**：已落盘（`<= 150 MiB`）直接返回本地文件路径，零网络零缓冲。
- **单路渐进下载（消除双倍带宽竞争）**：未命中时对同一远端 URL 仅发起 **1 次**全量 GET 顺序写 `.part` 临时文件，实时回调缓存进度（`0.0 ~ 1.0`），供播放进度条缓冲轨道展示。
- **多读者共享 + 远端 seek 穿透**：多个本地读取请求（如播放器探测头 + 主播放流）共享同一份 `.part` 数据；若播放器请求偏移超过当前已下载前沿 **`64 KiB`**（如 MP4 `moov` 在文件末尾或用户拖拽进度条），自动走单次按需上游 `Range` 透传且不阻塞主下载。
- **无锁安全落盘（兼容 Windows 文件句柄锁）**：下载完成且活跃读者归零时原子 `move` 为正式缓存文件；若仍有活跃读者（如用户暂停中），短暂等待后拷贝临时文件原子重命名落盘，待最后一个读者关闭时清理 `.part`，确保下次打开本地秒播。
- **极薄平台播放桥**：
  - Desktop（JavaFX `MediaPlayer` 无法自定义 HTTPS 证书/鉴权头）：`jvmMain` 保留极薄的 `127.0.0.1` 随机端口白名单代理壳，直接从 `ProgressiveMediaCache` 读取字节流；
  - Android / iOS：ExoPlayer `DataSource` / AVPlayer `AVAssetResourceLoaderDelegate` 直接对接 `ProgressiveMediaCache`，无需起本地 HTTP 端口。

### 8.3 磁盘缓存空间治理（`DiskCacheLruPruner`）
- 统一管理图片、音视频、暂存上传文件三类目录；提供 `calculateDiskCacheBytes()`、`clearDiskCache()` 与后台异步 LRU 淘汰（按 `last_accessed_at` 超出 `maxCacheSizeMb` 时自动清理至 `85%` 水位），支持自定义缓存目录与文件迁移。

### 8.4 附件分片上传与恢复（`ChunkedUploadManager`）
- 宿主只交付 `FileSource(size, name, mime, openRange)`；不可随机读取或临时授权文件（如 Android `content://`）先流式拷贝到应用暂存区并记录大小与指纹。
- 复用现有 `/api/file` 协议族：可选 `GET /check/{md5}` 秒传 → 小文件 `POST /upload/simple` 或大文件 `5 MiB` 分片（`POST /uploadId` → `POST /upload/chunk` → `GET /upload/progress` → `GET /accessUrl`）。
- **两阶段演进**：
  1. **兼容当前服务端**：单任务串行上传分片，响应丢失/崩溃先查 `accessUrl`；仅在本地确认与服务端计数一致且无在途请求时继续，否则重建 `uploadId`，避免把计数误判为通用断点。
  2. **服务端补齐分片幂等后**：按 `(uploadId, chunkIndex)` 记录唯一有效片、支持缺片列表查询与原子合并锁；客户端升级为 2 片并发 + 全局在途字节限流 + 单片最多 3 次退避重试。
- **上传与发消息解耦**：视频原片与宿主生成的缩略图分列 `MAIN` / `THUMB` 两个 `role` 任务；全部必需附件完成后在单事务内回填 `remote_url` 并将消息推进至 `QUEUED`；后续断线或 ACK 重试绝不重复上传文件。

---

## 9. 通讯录、通话状态机与偏好设置（`engine/contacts` & `call` & `settings`）

- **通讯录与拼音检索（`engine/contacts`）**：统一拉取并缓存好友、群组、群成员资料至 SQLite（`user_profiles` / `groups`）；内置纯 Kotlin 拼音首字母与全拼索引（迁移自 `PinyinIndexUtil`），各端搜索框直接调用 `contacts.search(keyword)` 即可完成离线秒搜与 A-Z 分组。
- **音视频通话状态机（`engine/call`）**：
  - 将原 `CallCoordinator` 中的非 UI 状态机收编：`IDLE → OUTGOING_RINGING → INCOMING_RINGING → CONNECTING → IN_CALL → ENDED`；
  - 统一处理单会话活动锁（通话中收到第三方 `PRE_OFFER` 自动回复 `BUSY`）、跨会话信令隔离（防止非当前通话的 `CLOSE` 误挂断）、呼叫超时取消、挂断后自动发送通话记录消息（`VOICE_CALL` / `VIDEO_CALL`）；
  - 宿主仅订阅 `callState` 与 `signalingEvents` 驱动原生 WebRTC（`webrtc-java` / `libwebrtc` / `WebRTC.framework`）与通话界面。
- **偏好设置（`engine/settings`）**：统一持久化非敏感客户端配置（缓存上限、提示音、发送快捷键、自定义目录等），各端设置页仅绑定状态流。

---

## 10. 宿主平台边界清单（明确“什么绝不放进 Core”）

| 留在宿主平台（薄桥接 / UI） | 收编进 KMP `core/` |
|---|---|
| 窗口、列表、气泡、主题 CSS、弹窗、托盘、快捷键 | 协议编解码、CRC16、帧拆分、WS 映射 |
| 平台主线程调度器（`Platform::runLater` / `MainLooper` / `DispatchQueue.main`） | 认证 Token 单飞刷新、服务发现、负载均衡 |
| 平台原生 SQLite Driver 实例化、文件系统路径/SAF 句柄 | TCP/WSS 连接状态机、心跳、指数退避重连 |
| 图片解码到 UI 对象、视频播放器 UI（及 JavaFX 本地 127.0.0.1 播放薄壳） | 分级 ACK 自动重试、重连补发、Outbox、手动幂等重发 |
| WebRTC 音视频采集/编码/渲染/设备切换、系统铃声 | 三游标同步、实时/分页分离、历史冷热衔接、已读防抖 |
| 凭据加密存储（Keystore/Keychain）、系统通知栏与厂商推送 | SQLite Schema/迁移/FTS5 检索、草稿、目录迁移、偏好设置 |
| 媒体录制与视频首帧缩略图提取 | 图片/音视频单路渐进缓存、磁盘 LRU 淘汰、分片上传恢复 |
| | 通讯录资料缓存、拼音检索、通话状态机与信令隔离 |

---

## 11. 分阶段落地与验收标准

| 阶段 | 交付内容 | 核心验收标准 |
|---|---|---|
| **Phase 1：工程骨架与 `core/protocol`** | 初始化 `core/` Gradle KMP 工程；实现 24B Header、8 类 Command、CRC16、显式 `MessageState`、WS 映射与 Golden 互测 | Java `common` 与 KMP `protocol` 互编互解 100% 字节一致；覆盖中文/emoji、空体 CRC、半包/粘包、坏长度、64 位大整数与负命令码 |
| **Phase 2：`core/engine` 通信与存储核** | 实现 `TcpTransport`（预留 `WebSocketTransport`）、指数退避重连、心跳、单飞 Token 刷新、分级 ACK 重试、三游标同步引擎、SQLDelight Schema 与旧库迁移 | 针对真实本地 `server`/`api` 跑通集成测试：断网单飞重连、旧连接关闭不干扰新连接、落库失败回 `FAILED` 不留脏键、超 24h 重发 DB 幂等、`100→102` 及 `102→260` 大空洞不漏消息、重启空洞自恢复 |
| **Phase 3：媒体缓存、上传、通讯录与通话核** | 迁入 `ImageCacheManager`、`ProgressiveMediaCache`、`DiskCacheLruPruner`、`ChunkedUploadManager`、`ContactService`（含拼音）与 `CallStateMachine` | 单路渐进缓存仅发 1 次上游拉流、>64KB seek 穿透、Windows 无锁落盘、LRU 淘汰达标、通话忙线自动 `BUSY` 与跨会话信令隔离通过 |
| **Phase 4：Desktop 瘦身接入** | `core/engine` 发布本地 Maven；`desktop` 移除自建 Netty `Client`、`LocalDatabase`、同步与缓存逻辑，改为 `JavaImtpClient` + 薄 `FxChatStoreAdapter` | 桌面端所有聊天、媒体边下边播、音视频通话、多账号切换、目录迁移、离线秒开零回归 |
| **Phase 5：Android / iOS 接入与可选服务端协议统一** | 产出 `.aar` / `.xcframework` 接入移动端；按需让 `server`/`api` 消费 `core/protocol` JVM `.jar` 并补齐精准未读计数与分片幂等 | 三端互发文本/媒体/群聊、跨端已读删除一致；按需开启 WSS 443 穿墙降级可用 |

> **可观测性与安全基线**：`core/engine` 暴露结构化日志与诊断回调（记录连接耗时、退避次数、ACK 延迟、重试次数、无进展分页、缓存命中率与分片重试率），**严禁在日志中打印 Token、消息正文或带签名 URL**。
