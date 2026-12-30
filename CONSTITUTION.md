# MotoIntercom 协作宪章（CONSTITUTION）

本文件是 MotoIntercom 仓库的最高协作准则。优先级：`CONSTITUTION.md > 派单约束 > PROGRESS.md > 全局规则`。发布与版本同时遵循 `docs/releases/versioning.md` 与 `version.properties`。

## 1. 不可逾越红线

### 敏感配置与数据安全
- 严禁提交或外传：`local.properties`、`*.keystore` / `*.jks`、`tools/group-cloud/.local/`、SQLite 数据库、运行日志、设备标识与会话 token，以及任何真实密钥（`MOTOCOM_RELEASE_*`、`volcAppId` / `volcAppKey`、`volcOpenApiAccessKey` / `volcOpenApiSecretKey`、`codeHmacSecret`、`adminToken`）。
- `volcAppKey`、OpenAPI AK/SK、后台 `adminToken` 仅留服务端；客户端、邀请码、通知、日志、错误响应与交卷报告不得泄露密钥、口令或会话 token。
- `groupPreviewRelease` 仅允许使用正式分发证书；严禁回退 `debug.keystore`、跳过签名校验或提交签名凭据。缺少完整正式签名配置时打包必须 fail-closed。

### 版本与发布
- `version.properties` 是 SemVer、Android `versionCode` 与获批功能 merge SHA 的唯一权威；已发布 `versionCode` 全局严格递增，严禁复用或静默替换已批 commit。
- `main`（双人 1.x）与 `four-person`（四人 2.x）独立演进与发布，严禁跨线混合协议/功能或把四人能力合回双人线；发布顺序以 `docs/releases/versioning.md` 为准。

### 核心业务与安全底线
- `tools/group-cloud` 非回环监听必须使用 TLS 1.2+；火山 OpenAPI `BanRoomUser` 等吊销调用失败时必须 fail-closed 中止状态变更，严禁静默跳过。
- 不得削弱房间容量、权限校验、`expectedRevision` CAS、封禁/恢复语义；`HYBRID` 在 `LOCAL` 阶段严禁签发 RTC Token。
- 跨端 wire contract 不得单边破坏：TCP 控制端口 `8890`、4 字节大端 framing、Signaling v2、BLE UUID `C001/C002/C003` 与分片头、`HELLO` 严格字段；iOS `AUDIO_READY` 必须等待真实可播放远端音频帧，严禁以连通性代替音频就绪。
- 不得将预览版、单端构建或历史实测冒充真机双机/蓝牙/道路验收；无法验证的场景必须如实标注。

### 测试隔离
- 单元测试与控制面测试必须离线、可重复，不依赖真实公网服务、生产数据库、真实密钥或宿主机用户数据。
- `tools/group-cloud` 测试必须使用隔离临时目录/数据库，不得读写真实 `.local` 配置、生产 DB 或开发机签名文件。
- 严禁通过删除/跳过断言、放宽超时、伪造日志或修改测试环境来让门禁变绿。

## 2. 模块边界与并行防冲突纪律

### 模块目录边界
- `app/src/main/`、`app/src/beta/`、`app/src/test/`：Android 双人/基础对讲、共享核心与 RNNoise NDK。
- `app/src/groupPreview*`、`app/src/groupPreviewCommon/`、`app/src/testGroupPreview*`：Android 群组电台（本地/云端/双模与 UI）；预览专属依赖与资源不得泄漏进主线 APK。
- `tools/group-cloud/`：Node.js 群组控制面、SQLite 权益/计费、`/admin` 管理台与测试。
- `ios/`：Swift Package 协议、传输、会话与 UI（Windows 本机仅源码维护，编译与测试在 macOS/CI）。
- `scripts/`、`tools/`（除 `group-cloud`）、`docs/`、`.github/`：自动化脚本、验证证据、文档与 CI。

### 共享热点文件（默认禁止并行同时修改）
- 构建与版本：`settings.gradle.kts`、`build.gradle.kts`、`app/build.gradle.kts`、`buildSrc/**`、`gradle.properties`、`version.properties`、`app/proguard-rules.pro`、`app/schemas/**`。
- Android 生命周期与协议核心：`IntercomService.kt`、`IntercomStateMachine.kt`、`SessionOrchestrator.kt`、`SignalingProtocol*.kt`、`SignalingSessionV2.kt`、`WifiDirectTunnel.kt`、`GroupIntercomService.kt`、`GroupSessionOrchestrator.kt`、`GroupCloudSessionOrchestrator.kt`、`GroupHybridSessionOrchestrator.kt`、`GroupRuntimeOwnership.kt`、`SecureGroupChannel.kt`、`GroupWire.kt`、`GroupCloudModels.kt`。
- 跨端契约：Android 的 `SignalingProtocolV2.kt`、`SignalingV2Types.kt`、`P2pServiceInstanceCodec.kt`、`DiscoveryTxtRecord.kt`、`GroupWire.kt`；iOS 的 `Sources/MotoComIOS/Protocol/*.swift`、`Sources/MotoComIOS/Network/*.swift`。
- 云控制面核心契约：`tools/group-cloud/server.mjs`、`room-store.mjs`、`entitlement-store.mjs`、`volc-openapi.mjs`、`volc-rtc.mjs`。
- 治理与 CI：`CONSTITUTION.md`、`AGENTS.md`、`PROGRESS.md`、`DISPATCH.md`、`version.properties`、`docs/releases/versioning.md`、`.github/workflows/**`。

### 并行与提交纪律
- 仅当多个 Worker 的 Allowlist 互不相交时允许并行写入；共享热点文件默认单写串行，或由 Coordinator 合并为同一任务并指定唯一 Owner。
- Worker 仅在各自独立 Worktree 分支内做原子 commit；严禁 `git merge`、`git rebase`、`git push --force`，严禁直接修改或推送 `main` / `four-person` 等长期分支，严禁重置或清理他人 Worktree。
- Worker 严禁直接修改 `PROGRESS.md` 与 `DISPATCH.md`；二者仅由 Coordinator 维护。
- 若任务需要触碰 Allowlist 之外、Denylist 或共享热点文件，Worker 必须停止改动并交付 `BLOCKED` 报告，由 Coordinator 重新派单。

## 3. 分层验证门禁

单端任务交卷前，Worker 必须在本机跑完该端全量验证并附实跑证据；跨端改动或多 Worker 批次由 Coordinator 在合并前统一跑受影响端全量验证。

### Android（`app/`）
Windows 使用 `.\gradlew.bat`；macOS/Linux 与 CI 使用 `./gradlew`。
- 主线/双人端全量：`.\gradlew.bat --no-daemon testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta`
- 群组预览端全量：
  - `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`
  - `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`
- 涉及服务、连接、UI 生命周期且具备模拟器/真机时，按派单补跑 `connected*AndroidTest` 并记录设备与 API 级别；CI 基线为 API 36 的 `connectedDebugAndroidTest`。
- `assembleGroupPreviewRelease` / 正式发包仅在完整正式签名配置存在时执行；无凭据时由 Coordinator 在合规环境补验，不得绕过 fail-closed。

### 群组云控制面（`tools/group-cloud/`，Node >= 22）
- 全量：`cd tools/group-cloud && npm test`（执行 `node --test server.test.mjs entitlement.test.mjs`）。
- 仓库未配置独立 lint/typecheck 工具，以 `npm test` 作为 Node 端门禁。

### iOS（`ios/`，仅 macOS/Xcode）
- Package 测试：`cd ios && swift test`
- CI 门禁：`xcodebuild -scheme <scheme> -destination "id=<simulator-udid>" CODE_SIGNING_ALLOWED=NO test`
- Windows 环境无法运行 Swift/Xcode：Worker 必须在交卷报告声明「未本机验证，待 macOS CI/真机验证」，不得标记 PASS。

### Python 对端工具（`tools/kum26_peer*.py`）
- `cd tools && python -m unittest kum26_peer_test.py`

### 门禁规则
- 门禁失败、命令被跳过或存在未执行项时不得交卷/合并；环境缺失时交付 `BLOCKED` 或标注遗留风险，由 Coordinator 决策。
- 不得用单测替代受影响端的 Lint/编译/打包；也不得用旧提交的通过记录冒充当前 HEAD 结果。

## 4. 派单与交卷标准模板

### 派单模板（Coordinator -> Worker）
```text
[TASK] <TASK-ID> | 分支: <worktree-branch> | 基线: <base-sha>
目标:
- <一句话说明要解决的问题>
验收标准:
- <可检查的结果/行为/边界>
Allowlist（仅允许修改）:
- <path 或 glob>
Denylist（严禁触碰）:
- <默认含 PROGRESS.md、DISPATCH.md、version.properties、其他 Worker 文件/分支（除非派单显式授权）>
锁定契约:
- <不可改变的协议/字段/接口/Schema/版本号>
必跑验证:
- <本端全量验证命令>
```

### 交卷模板（Worker -> Coordinator）
```text
[HANDOFF] <TASK-ID> | 分支: <worktree-branch> | Commit: <head-sha>
结论: PASS / BLOCKED（一句话说明）
改动清单:
- <file>: <变更摘要>
契约变更: 无 / <具体变更与影响端>
实跑命令证据:
- `<command>` -> PASS/FAIL（关键统计或输出摘要）
遗留风险与未验证项:
- 无 / <风险 + 需补跑的验证>
```

## 5. 总控（Coordinator）上下文与状态纪律

- 拆单前先维护 `DISPATCH.md`：记录批次目标、任务 ID/分支、依赖关系、Allowlist、锁定契约与必跑验证；未写入 `DISPATCH.md` 的任务不得派发。
- 总控严禁亲自编写业务代码，严禁全量读取实现文件；只读 `CONSTITUTION.md`、`PROGRESS.md`、`DISPATCH.md`、契约/目录索引，以及审核所需的交卷报告与 Diff，确需定位时仅读取局部片段。
- 总控仅依据 Worker 交卷报告审核 Diff，校验 Allowlist 遵守、契约变更、实跑证据与遗留风险，并决定接受、补交或重派。
- 合并、跨端全量验证、`PROGRESS.md` 与 `DISPATCH.md` 更新均由总控独占执行；冲突由总控在集成分支处理，不得回退给 Worker 自行 merge/rebase。
- 每轮批次收口（验收、合并、更新 `PROGRESS.md`、清空/归档 `DISPATCH.md`）后，重置并开启新的 Coordinator 会话，不携带上一轮上下文。

### PROGRESS.md 快照与防膨胀铁律

- 原地覆写：`PROGRESS.md` 仅保留当前生效的架构拓扑、最新 `/api/*` 接口契约（本仓库控制面实际公开路由为 `/v1/*`、后台为 `/admin/v1/*`）、表结构现状与当前未解决阻塞项；严禁追加历史流水账。
- 清理过期项：已合入并收口的批次（如 DM-BE/DM-FE、P2-A/P2-B、W3/W4 等）及其临时交接细节、已修复旧问题不得继续堆积在主文件；历史只在归档文件中追溯。
- 200 行体积红线：`PROGRESS.md` 必须严格控制在 200 行以内；超标时须将历史批次与过程记录无损移入 `docs/archive/`，主文件原地压缩为“当前实时状态快照”。
- 每次批次收口由总控先归档历史、再原地覆写快照并校验行数；不得通过重复追加、折叠丢信息或只删不归档规避红线。
