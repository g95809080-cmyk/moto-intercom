# PROGRESS

> 当前实时状态快照，仅由 Coordinator 原地覆写；不得追加历史流水。
> 历史批次与过程性记录见 `docs/archive/progress-history-202612.md`。

## 1. 当前版本基线

- 版本权威：`version.properties`、`docs/releases/versioning.md`。
- 主线：`1.2.3`（`versionCode=7`，commit `f587472`）。
- Beta：`1.3.0-beta.3`（`versionCode=11`，commit `5e43840`）。
- 群组预览：`2.3.0-r5.preview.12`（`versionCode=18`，commit `e76adf7`）。
- 发布线：`main`（双人 1.x）与 `four-person`（四人 2.x）独立演进，禁止跨线混协议或把四人能力合回双人线。
- Android 双人/基础对讲：本地直连、Signaling v2、TCP 控制端口 `8890`、4 字节大端 framing。
- Android 群组：`LOCAL` 使用 BLE/Wi-Fi Direct 与本地控制面；`CLOUD` 使用 HTTPS 控制面、事件轮询与 veRTC；`HYBRID` 由服务端 epoch/CAS 协调 `LOCAL`/`CLOUD` 切换。
- 群组本地发现/控制：BLE UUID `C001/C002/C003` 与分片头；双模 Route A 默认本地控制端口 `8899`。
- 群组云端 RTC：客户端懒进房，仅 `ADMITTED` 且房内在线成员 `>= 2` 时加入；单人等待或离房立即退出。
- 控制面：Node.js `tools/group-cloud`，房间状态在内存，激活码权益与后台审计在 SQLite WAL；成员通过 `/events` 长轮询消费事件并用 `/ack` 推进游标。
- iOS：Swift Package `ios/Sources/MotoComIOS`，协议/传输/会话/UI 与 Android 保持跨端 wire contract；`AUDIO_READY` 必须等待真实可播放远端音频帧。
- 平台限制：iOS 编译与测试在 macOS/CI；Windows 仅源码维护，不得把未验证项标记为 PASS。

## 2. 模块目录速查

- `app/src/main/`、`app/src/beta/`、`app/src/test/`：Android 双人/基础对讲、共享核心与 RNNoise NDK。
- `app/src/groupPreview/`、`app/src/groupPreviewRelease/`：Android 群组预览变体与发布资源。
- `app/src/groupPreviewCommon/`：群组本地/云端/双模共享能力与 UI。
- `app/src/testGroupPreview/`、`app/src/testGroupPreviewRelease/`：群组预览 JVM/发布单测。
- `app/src/androidTest/`、`app/src/androidTestGroupPreview/`：双人与群组设备/模拟器集成测试。
- `tools/group-cloud/`：Node.js 群组控制面、SQLite 权益/计费、`/admin` 管理台及 Node 测试。
- `ios/Sources/MotoComIOS/`：Swift Package 协议、传输、会话、媒体与 UI。
- `scripts/`、`tools/`（除 `group-cloud`）、`docs/`、`.github/`：自动化、验证证据、文档与 CI。
- `buildSrc/`、`gradle/`、根 Gradle 文件：构建配置与版本变体。
- `app/schemas/`：Room 数据库 schema 导出。

## 3. 当前生效后端 API

- 本项目控制面实际没有 `/api` 全局前缀，公开路由为 `/v1/*`，后台接口为 `/admin/v1/*`。
- 会话鉴权：房间会话使用 `Authorization: Bearer <sessionToken>`；成员/房间变更按契约携带 `expectedRevision`。
- 权益鉴权：建房使用 `X-Moto-Entitlement`；查询权益同时校验 `X-Moto-Device-Id`；兑换码为 6 位数字。
- 管理鉴权：`/admin/v1/*` 与 `/admin` 使用 `Authorization: Bearer <adminToken>`；未配置 token 时 fail-closed。
- 双模约束：`HYBRID` 硬上限 4 人；`LOCAL` 阶段禁止签发 RTC Token（`409 TRANSPORT_NOT_CLOUD`）。
- 失败语义：状态变更遇火山 OpenAPI 吊销失败必须 fail-closed；CAS 冲突返回 `409`；错误体为 `{ code, message, ...extra }`。
- 已移除旧接口：`/signals`、`/confirm-link`、`/restart-link` 与 TURN 凭证接口不再存在。
- 状态码约定：创建类返回 `201`；待审批入房返回 `202`；鉴权失败 `401`，CAS/状态冲突 `409`，禁用能力 `404`。
- 幂等约定：后台批量发码与权益充值使用 `Idempotency-Key`；房间状态变更携带整数 `expectedRevision`。

### `/v1/*`

- `GET /healthz` — 健康检查、当前最大成员数与权益/后台启用状态。
- `POST /v1/entitlements/redeem` — 兑换激活码、叠码、设备换绑并返回权益 token。
- `GET /v1/entitlements/me` — 查询当前设备绑定的权益与剩余额度。
- `POST /v1/rooms` — 创建 `NETWORK` 或 `HYBRID` 房间并签发房主会话。
- `POST /v1/rooms/join-requests` — 提交入房申请；直接准入返回 `200`，待审批返回 `202`。
- `GET /v1/join-requests/:requestId` — 凭申请密钥轮询审批结果（支持 `waitMs`）。
- `DELETE /v1/join-requests/:requestId` — 取消尚未审批的入房申请。
- `POST /v1/rooms/:roomId/join-requests/:requestId/(approve|reject)` — 房主批准或拒绝入房申请。
- `POST /v1/rooms/:roomId/members/:targetId/remove` — 移除成员并同步吊销旧 RTC Token。
- `POST /v1/rooms/:roomId/unblock/:targetId` — 解除成员禁入并恢复准入资格。
- `POST /v1/rooms/:roomId/private-invites/:inviteId/(accept|decline|cancel)` — 接受、拒绝或撤销私聊邀请。
- `POST /v1/rooms/:roomId/private/close` — 关闭当前私聊频道。
- `POST /v1/rooms/:roomId/transport/(switch|local-status)` — 双模传输切换或上报本地探测状态。
- `GET /v1/rooms/:roomId/events` — 轮询事件窗口（`after`、`waitMs`）。
- `POST /v1/rooms/:roomId/ack` — 确认已消费事件游标。
- `POST /v1/rooms/:roomId/audio` — 上报本地音频可用性。
- `POST /v1/rooms/:roomId/invites` — 房主轮换 6 位邀请码。
- `POST /v1/rooms/:roomId/approval-policy` — 设置入房审批策略。
- `POST /v1/rooms/:roomId/roles` — 设置成员角色。
- `POST /v1/rooms/:roomId/rider-policy` — 设置骑行编队包含策略。
- `POST /v1/rooms/:roomId/channel` — 切换逻辑频道并执行相应吊销/解封。
- `POST /v1/rooms/:roomId/private-invites` — 发起私聊邀请。
- `POST /v1/rooms/:roomId/owner-transfer` — 转让群主或转让并离开。
- `POST /v1/rooms/:roomId/leave` — 主动离开房间；非单人房间群主离开返回 `409 OWNER_TRANSFER_REQUIRED`。
- `POST /v1/rooms/:roomId/end` — 群主解散房间。
- `POST /v1/rooms/:roomId/resume` — 持原 `sessionToken` 恢复 `RESERVED` 席位。
- `POST /v1/rooms/:roomId/rtc-token` — 为云上成员签发或续签 veRTC AccessToken v001。

### `/admin/v1/*`

- `GET /admin/v1/overview` — 全局配额水位、权益与活跃房间概览。
- `POST /admin/v1/codes/batch` — 幂等批量生成激活码。
- `GET /admin/v1/codes` — 按批次/状态/掩码分页查询激活码。
- `POST /admin/v1/codes/:codeId/revoke` — 停用激活码，必要时终止关联房间。
- `POST /admin/v1/codes/:codeId/reveal` — 解密查看指定激活码并写审计。
- `GET /admin/v1/entitlements` — 分页查询设备权益及名下活跃房间数。
- `POST /admin/v1/entitlements/:entitlementId/(topup|reset-rebind|revoke)` — 充值、重置换绑次数或停用权益。
- `GET /admin/v1/rooms/active` — 返回当前活跃房间摘要与服务器时间。
- `POST /admin/v1/rooms/:roomId/force-end` — 管理员强制解散房间。
- `PUT /admin/v1/config/global-quota` — 更新全局月额度、入房激活开关与预警比例。
- `GET /admin/v1/audit-logs` — 分页查询后台审计日志。

### 管理后台与关键运行常量

- `GET|HEAD /admin`、`/admin/`、`/admin/assets/admin.css`、`/admin/assets/admin.js` — 仅白名单静态资源，严格 CSP 与 `X-Frame-Options: DENY`。
- `MAX_MEMBERS=50`；`HYBRID_MAX_MEMBERS=4`。
- `MAX_PENDING_REQUESTS=64`；`MAX_EVENT_WINDOW=256`。
- `RESERVATION_MS=60_000`，断线成员保留席位 60 秒。
- `DEFAULT_SESSION_TTL_MS=1h`；`DEFAULT_RTC_TOKEN_TTL_MS=10m`。
- `DEFAULT_INVITE_TTL_MS=15m`；`DEFAULT_REQUEST_TTL_MS=120s`；`DEFAULT_PRIVATE_INVITE_TTL_MS=30s`。
- `DEFAULT_TRANSPORT_COOLDOWN_MS=15s`，最大退避 `60s`。
- 本地状态新鲜期 `25s`、稳定重置 `60s`、信号稳定期 `12s`、RSSI 阈值 `-75 dBm`、预连超时 `20s`。
- 吊销重试冷却 `3s`，最大退避 `30s`；昵称上限 `64` 字节。

## 4. 当前库表与存储现状

- 房间、成员、事件窗口、申请/邀请索引保存在进程内存；解散后保留 5 分钟终止通知，随后清理。
- SQLite 开启 WAL、外键、`busy_timeout=5000`；索引与兼容性 `ALTER TABLE` 在启动时幂等补齐。
- 权益索引：`idx_entitlements_device`、`idx_entitlements_status`；激活码索引：`idx_codes_batch`、`idx_codes_status`、`idx_codes_entitlement`。
- 额度与流水索引：`idx_grants_entitlement`、`idx_grants_source_code`、`idx_ledger_month`、`idx_ledger_entitlement`、`idx_ledger_recorded`、`idx_audit_created`。
- `entitlements`：`entitlement_id`、`owner_device_id`、`account_id`、`token_hash`、`status`、7 日换绑计数/窗口与时间戳。
- `activation_codes`：`code_id`、`code_hash`、`code_mask`、`code_ciphertext`、`batch_id`、类型/额度/有效期/人数/并发/单次上限、状态、兑换信息、备注与创建时间。
- `quota_grants`：`grant_id`、`entitlement_id`、来源码/类型、总额/已用秒数、人数/并发/单次上限、生效/过期时间、状态、备注与创建时间。
- `usage_ledger`：自增 `ledger_id`、`month_key`、`room_id`、`mode`、`entitlement_id`、`grant_id`、增量秒数、RTC 峰值人数、原因与记录时间。
- `global_monthly_usage`：`month_key`、已用秒数、硬上限秒数、预警比例、预警时间与更新时间。
- `runtime_config`：`key`、`value`、`updated_at_ms`，保存后台动态配置。
- `admin_audit_logs`：自增 `audit_id`、动作、目标类型/ID、操作 IP、摘要 JSON 与创建时间。
- `admin_idempotency`：`idem_key`、动作、请求哈希、响应 JSON 与创建时间，用于后台写操作幂等。

## 5. 环境变量与配置

- 加载优先级：环境变量 > 配置文件（`--config=...`）> 内置默认值。
- 配置文件同名键：`host`、`port`、`maxMembers`、`volcAppId`、`volcAppKey`、`volcOpenApiAccessKey`、`volcOpenApiSecretKey`、`volcOpenApiRegion`、`volcOpenApiEndpoint`、`volcOpenApiTimeoutMs`、`banRemovedForbiddenSeconds`、`banRoomForbiddenSeconds`、`entitlementEnforced`、`dbPath`、`codeHmacSecret`、`adminToken`、`globalMonthlyLimitMinutes`、`requireCodeForJoin`、`trustLoopbackProxy`、`tls`。
- `GROUP_CLOUD_HOST`：监听地址，默认 `127.0.0.1`。
- `GROUP_CLOUD_PORT`：监听端口，默认 `8443`。
- `GROUP_CLOUD_MAX_MEMBERS`：房间可见席位上限，默认且最大 `50`，可配 `2–50`。
- `GROUP_CLOUD_VOLC_APP_ID`：必填，火山 RTC AppID。
- `GROUP_CLOUD_VOLC_APP_KEY`：必填，火山 RTC AppKey，仅服务端持有。
- `GROUP_CLOUD_VOLC_OPENAPI_AK`：必填，火山 OpenAPI AccessKey。
- `GROUP_CLOUD_VOLC_OPENAPI_SK`：必填，火山 OpenAPI SecretKey。
- `GROUP_CLOUD_VOLC_OPENAPI_REGION`：OpenAPI 区域，默认 `cn-north-1`。
- `GROUP_CLOUD_VOLC_OPENAPI_ENDPOINT`：OpenAPI 端点覆盖值，默认空字符串。
- `GROUP_CLOUD_VOLC_OPENAPI_TIMEOUT_MS`：OpenAPI 单次超时，默认 `5000` ms。
- `GROUP_CLOUD_BAN_REMOVED_SECONDS`：移除成员禁入时长，默认 `300` 秒。
- `GROUP_CLOUD_BAN_ROOM_SECONDS`：解散房间禁入时长，默认 `3600` 秒。
- `GROUP_CLOUD_ENTITLEMENT_ENFORCED`：权益拦截开关，默认 `true`，仅显式 `false` 关闭。
- `GROUP_CLOUD_DB_PATH`：权益 SQLite 路径，默认 `tools/group-cloud/.local/entitlements.db`。
- `GROUP_CLOUD_CODE_HMAC_SECRET`：激活码 HMAC 密钥；启用权益时必填且至少 16 位。
- `GROUP_CLOUD_ADMIN_TOKEN`：高熵后台 token；配置后启用 `/admin` 与 `/admin/v1/*`。
- `GROUP_CLOUD_GLOBAL_MONTHLY_LIMIT_MINUTES`：月全局额度，默认 `8500` 人·分钟，按 `Asia/Shanghai` 自然月重置。
- `GROUP_CLOUD_REQUIRE_CODE_FOR_JOIN`：是否要求全员激活后入房，默认 `false`。
- `GROUP_CLOUD_TRUST_LOOPBACK_PROXY`：是否信任回环代理头，默认 `false`。
- `GROUP_CLOUD_ADMIN_URL`：`codes-cli.mjs` 访问地址，默认 `http://127.0.0.1:8443`。
- TLS：配置文件 `tls` 证书/私钥仅用于非回环监听，必须 TLS 1.2+；非回环明文启动 fail-closed。
- 敏感信息：`.local/`、`GROUP_CLOUD_CODE_HMAC_SECRET`、`GROUP_CLOUD_ADMIN_TOKEN`、RTC/OpenAPI 密钥与真实数据库不得提交。

## 6. 当前待办阻塞项

- 真机与模拟器门禁未完成：本机无设备，`connectedGroupPreviewAndroidTest` 未执行；Wi-Fi Direct、蓝牙、Doze、锁屏与真实弱网未验。
- 双机“旧链最后可播放帧 → 新链首个可播放帧”与切云回切时延未做真机实测，不得以虚拟时钟结果冒充真实断音时长。
- 控制面底层 `GroupSocketTransport` 回环外的真实调度、veRTC 首帧与耳机输出未纳入验收；读空闲从最近成功读取计时，最坏相位可能叠加约 `1s`。
- 若底层 WebRTC 不回调 `MediaFailed` 且无健康/新 epoch/新通道事件，编排器无法凭空恢复；需保留该边界并补真实故障注入。
- 既有 `connectedGroupPreviewAndroidTest` 仍有 2 个非本轮 UI/清单断言失败与 4 项跳过，待独立修复/确认。
- 合成回环未单独测量 WebRTC 内部 AGC 增益；极轻语音衰减风险、真实头盔/道路听感、云端 ANS 真机 A/B 仍待验证。
- 48 kHz 骑行实录、官方 RNNoise 训练对比与正式签名发布流程未执行；缺少正式签名配置时继续 fail-closed。
- iOS `swift test`/Xcode 门禁需在 macOS 或 CI 补验；Windows 不得标记 PASS。
