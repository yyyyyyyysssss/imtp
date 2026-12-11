# AGENTS.md — IMTP Server

面向 `server`（IM 接入与路由网关）及协议模块 `common` 的 AI 开发指南。

## 1. 模块范围与构建
- **核心模块**：`common`（协议帧/编解码/枚举/DTO）、`server`（Java 21 + Spring Boot 3.5.4 + Netty TCP `2921` / WS `8080/im`）、`api`（`/api/internal/*`）。
- **联动客户端**：`desktop`（TCP 二进制）与 `web-ui`（WebSocket JSON）已同步至目标两层协议；**`APP`（React Native）待后续适配**（需按第 2 节更新 WS 收发字段）。
- **构建与测试**（修改 `common` 后必先 install）：
  ```bash
  mvn clean install -pl common -DskipTests
  mvn test -pl server -DskipTests=false
  mvn compile -pl api,desktop
  ```
- 若增删/重命名 `server` 的 Spring Bean/Handler 且维护 Native 构建（`-Pnative`），同步更新 `server/.../config/ChatServerRuntimeHintsConfig.java`。

## 2. IMTP 两层解耦协议规范（Big-Endian）
- **帧格式**：`Header(24B) + Body(NB) + CRC16(2B)`
  - `Header`：`magic(1B=0xDF) | ver(1B=0x01) | sender(8B) | receiver(8B) | reserved(1B) | cmd(1B signed) | length(4B)`
  - `reserved`：`bit0=groupFlag(0单聊/1群聊)`、`bit1..2=codecType(00二进制/01JSON/10Protobuf)`、`bit3=compressed`、`bit4..7=保留`。
  - `CRC16`：`CRC-16-CCITT(poly=0x1021, init=0xFFFF)`，单遍零拷贝校验 Body（空 Body 为 `0`）。
  - `IMTPDecoder` 默认最大帧长 `10MB`，魔数/版本/指令/帧长/CRC 异常均抛 `CorruptedFrameException` 并断链。
- **第一层 `Header.cmd`（`Command.java`）**：
  - `AUTHORIZATION_REQ(120)`、`AUTHORIZATION_RES(-120)`、`CHAT_MESSAGE(0x20/32)`、`SIGNALING(0x21/33)`、`SYSTEM_NOTIFY(0x22/34)`、`MSG_RES(-1)`、`HEARTBEAT_PING(127)`、`HEARTBEAT_PONG(-127)`。
- **第二层 `Body` 业务载荷**：
  - `ChatMessagePacket`（`CHAT_MESSAGE`）：`[1B MessageType(1..8)][8B ackId][8B msgId][8B seq][8B timestamp][4B metaLen][metaJson][4B contentLen][content]`；`MessageType` 含 `TEXT(1)/VOICE(2)/MEME(3)/IMAGE(4)/VIDEO(5)/FILE(6)/VOICE_CALL(7)/VIDEO_CALL(8)`，网关透传不按类型拆 Handler。
  - `SignalingPacket`（`SIGNALING`）：`[1B SignalingType(1..6)][4B contentLen][content]`；`SignalingType` 含 `PRE_OFFER/OFFER/ANSWER/CANDIDATE/BUSY/CLOSE`（仅实时转发，不落库、不回 ACK）。
  - 系统帧：`AuthenticationRequest=[token]`、`AuthenticationResponse=[userInfoJson][1B ok]`、`MessageStateResponse=[1B state][8B ackId][8B msgId][8B seq]`、`Heartbeat=0B`。
  - 逻辑会话 ID（`ConversationIdUtil`）：单聊 `S:<minUid>_<maxUid>`、群聊 `G:<groupId>`。
- **WebSocket（`/im`）**：首帧纯文本 `token` 鉴权；上行 JSON（`WebSocketMessage`: `cmd, msgType/signalType, ackId, sender, receiver, deliveryMethod, content, contentMetadata`）经 `WebSocketAdapterHandler` 直接转为强类型 `Packet`；下行直接 JSON 序列化 `Packet`。

## 3. Server 架构与核心链路
- **静态固定 Pipeline**（无运行时 `pipeline.addLast`）：
  - `IMServer`（TCP `2921`）：`IMTPDecoder → IMTPEncoder → IdleStateHandler(120,60,0) → AuthenticationHandler → PacketDispatchHandler`
  - `WebSocketServer`（WS `8080/im`）：`HttpServerCodec → HttpObjectAggregator → WSCompression → WSProtocol(/im) → IdleStateHandler(120,60,0) → AuthenticationHandler → WebSocketAdapterHandler → PacketDispatchHandler`
  - 认证成功后 `AuthenticationHandler` 仅移除自身；未认证读空闲、非鉴权首帧或鉴权失败立即关闭连接。
- **线程隔离**：`ServerExecutorConfig` 提供 JDK 21 虚拟线程执行器 `imBusinessExecutor`，所有 `ChatApi`/Redis/落库操作均异步提交，不阻塞 Netty EventLoop；`ChatApi` 调用已接入 Resilience4j `commonBreaker`。
- **策略分发**：`PacketDispatchHandler` 按 `Command` 分发到 `ChatMessageHandler` / `SignalingHandler` / `HeartbeatHandler`。
- **序号、主键与幂等去重**：`MessageSequenceService` 在入口先查 Redis `im:dedup:<sender>:<ackId>`（TTL 5min）防重发；确认新消息后用 `SnowflakeIdWorker` 生成 `msgId`、用 Lua 原子 `INCR im:seq:<conversationId>` 分配会话连续 `seq`（冷启动加分布式短锁回源 `api` 主库 `im_conversation_seq`）。`ChatMessageHandler` 强制以登录态覆写 `sender`，并把 `(ackId, msgId, seq)` 带回回执、转发包与落库。
- **空洞补拉接口**：`GET /api/social/userMessage/{userId}/sync?conversationId=...&afterSeq=...&limit=100`；会话列表接口附带 `conversationId` 与 `maxSeq`。
- **会话与集群**：
  - `ChannelSessionManager` 统一管理本地 `ChannelContextHolder` 与 Redis Set `user:online:<userId>`；停机 `allUserOffline()` 仅 `SREM` 本节点持有的 `channelId`。
  - `MessageRouterService` 负责单聊多端同步（回推发送者其他设备）、群聊成员查询、本机直推与 Redis Pub/Sub 集群转发（`ForwardMessage` 采用纯 JSON `channelIds + cmd + payloadJson`，无 `@class` 耦合）。

## 4. 开发与演进约束（Must-Follow）
1. **保持两层解耦**：`Command` 只扩展传输/控制大类；新业务消息类型仅在 `MessageType` 扩展，不新增聊天 `PacketHandler`。
2. **禁止阻塞 Netty IO 线程**：任何外部 HTTP/Redis/DB 调用必须提交到 `imBusinessExecutor`，写回客户端调用 `channel.writeAndFlush`。
3. **禁止向 Redis 写入 `@class`**：跨节点消息继续使用显式 `ForwardMessage` DTO + `StringRedisSerializer`。
4. **后续待办**：
   - `APP`（React Native）按第 2 节同步改造 WebSocket 收发（`cmd + msgType/signalType`）。
   - `RestClientConfig` 生产环境收敛 `TrustAllCerts` 与明文配置外置环境变量；按需实现 `SYSTEM_NOTIFY`、群成员本地短期缓存及离线/可靠队列（Redis Stream / MQ）。
