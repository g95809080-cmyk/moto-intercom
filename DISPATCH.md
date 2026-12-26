# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：整理 R5 群组预览（`2.3.0-r5.preview.11`）验证记录，补齐缺失的可复现验证命令与证据。
- 集成基线：`main` @ `ee3333f`（群组预览身份取自 `version.properties`：`2.3.0-r5.preview.11` / `versionCode = 17` / Source `03b5fcfea465c3e49c4a63c4735dd26509d89001`）
- 收口条件：三个任务全部 `PASS`；Coordinator 合并前统一重跑受影响端全量验证；证据全部位于仓库内且可复现；不修改业务代码/构建/版本文件；物理设备门禁继续明确标注 `NOT RUN`。
- 批次状态：01、02 已验收并合并；03 进行中

## 本机环境
- Node `v22.23.2`（满足 `>= 22`）
- JDK 17：`C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot`
- Android SDK：`C:\Users\Administrator\AppData\Local\Android\Sdk`（build-tools `37.0.0`）
- 历史外部 APK 产物不复用、不假定存在；新增证据只基于当前基线实跑。

## 任务总览
| 任务ID | 分支 / Worktree | 依赖 | 状态 |
| --- | --- | --- | --- |
| R5-VERIFY-01 | `codex/r5-verify-01-android`（已合并 `463eaa7`） | 无 | 已验收 / 已合并 |
| R5-VERIFY-02 | `codex/r5-verify-02-cloud`（已合并 `be2ed15`） | 无 | 已验收 / 已合并 |
| R5-VERIFY-03 | `codex/r5-verify-03-doc`（Worker `Aristotle`） | 01、02 | 进行中 |

## 依赖与串行约束
- `R5-VERIFY-01` 与 `R5-VERIFY-02` 可并行：Allowlist 互不相交，仅各自写入证据子目录，不修改源码、构建配置或治理文件。
- `R5-VERIFY-03` 必须在 01、02 交卷后执行，仅整理验证文档与证据索引，不修改原始证据日志。
- 共享热点文件默认单写串行且不在本批 Worker Allowlist 内：源码、Gradle 文件、Schema、`version.properties`、`docs/verification/2026-11-23-group-radio-r5.md`、`PROGRESS.md`、`DISPATCH.md`。
- 合并前由 Coordinator 统一执行 Android 群组预览全量与 Node 控制面验证。

## 派单详情

### R5-VERIFY-01 Android 群组预览验证证据
```text
[TASK] R5-VERIFY-01 | 分支: codex/r5-verify-01-android | 基线: main @ ee3333f
目标:
- 在 JDK 17 下对 R5 群组预览与 Android 主线回归执行全量自动化验证，保存可复现命令和原始文本证据。
验收标准:
- 完成群组预览全量、AndroidTest APK 编译、主线回归与 APK 基础核验；每条命令记录工作目录、实际命令、退出码、结果统计与环境版本。
- 证据写入 docs/verification/evidence/2026-11-23-group-radio-r5/android/summary.md 及同级日志文件；不复制 APK 二进制，不泄露密钥/token。
Allowlist:
- docs/verification/evidence/2026-11-23-group-radio-r5/android/**
Denylist:
- app/**、tools/**、ios/**、buildSrc/**、*.gradle.kts、gradle.properties、version.properties、.github/**、PROGRESS.md、DISPATCH.md、docs/verification/2026-11-23-group-radio-r5.md、其他证据目录
锁定契约:
- 不修改源码、Gradle 配置、Schema、版本号；预览身份保持 2.3.0-r5.preview.11 / versionCode 17 / Source 03b5fcf。
- 不执行正式签名打包，不读取/复制 keystore 或 local.properties；只验证本地 debug/groupPreview 构建与策略单测。
必跑验证:
- $env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; .\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview
- .\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest
- .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
- 使用 Android SDK build-tools 37.0.0 的 aapt2 dump badging、zipalign -c -P 16 4、apksigner verify，记录产物路径与结果；主线 APK 记录 Volc/bytenn/ContextCompat 条目数是否为 0。
```

### R5-VERIFY-02 Node 云控制面验证证据
```text
[TASK] R5-VERIFY-02 | 分支: codex/r5-verify-02-cloud | 基线: main @ ee3333f
目标:
- 执行 tools/group-cloud 全量测试，补齐 R5 控制面验证命令与可复现原始日志。
验收标准:
- 运行 npm test 并保存完整日志、退出码、测试统计、Node/npm 版本与基线 SHA。
- 证据写入 docs/verification/evidence/2026-11-23-group-radio-r5/group-cloud/summary.md 与 npm-test.log。
Allowlist:
- docs/verification/evidence/2026-11-23-group-radio-r5/group-cloud/**
Denylist:
- tools/**、app/**、ios/**、*.gradle.kts、gradle.properties、version.properties、.github/**、PROGRESS.md、DISPATCH.md、docs/verification/2026-11-23-group-radio-r5.md、其他证据目录
锁定契约:
- 不修改控制面源码/测试/配置；不读取或创建 .local/ 真实配置、生产 DB、密钥；不访问真实公网或真实火山 API。
- 基线身份与服务端契约不变。
必跑验证:
- cd tools/group-cloud; npm test
```

### R5-VERIFY-03 R5 验证记录整理
```text
[TASK] R5-VERIFY-03 | 分支: codex/r5-verify-03-doc | 基线: main @ ee3333f | 依赖: R5-VERIFY-01、R5-VERIFY-02
目标:
- 整理 docs/verification/2026-11-23-group-radio-r5.md：统一当前身份与版本时间线，补齐可复现命令矩阵和证据索引，明确历史记录与当前基线复验边界。
验收标准:
- 文档顶部明确当前最新身份 preview.11 / versionCode 17 / Source 03b5fcf，并提供 preview.1–preview.11 版本时间线（可追溯的 Source/versionCode 与对应记录）。
- 增加“可复现验证命令矩阵”，覆盖 Node、Android 群组预览、主线回归、Lint、构建、APK 核验；与 CONSTITUTION.md 命令一致。
- 增加“证据索引”，逐条链接 01/02 产出的实际证据文件与结果摘要；不得引用不存在的文件。
- 明确区分“历史记录（无仓库内原始日志复现）”与“当前基线复验（main @ ee3333f）”；保留并强化“仍待完成的物理设备门禁（NOT RUN）”，不声称真机/物理测试通过。
- 不编造证据、结果、哈希或时间线；无法确认的历史数据标注为未复验。
Allowlist:
- docs/verification/2026-11-23-group-radio-r5.md
- docs/verification/evidence/2026-11-23-group-radio-r5/README.md
Denylist:
- 源码、构建文件、version.properties、.github/**、PROGRESS.md、DISPATCH.md、docs/plans/**、docs/releases/**、docs/verification/evidence/2026-11-23-group-radio-r5/android/**、docs/verification/evidence/2026-11-23-group-radio-r5/group-cloud/**
锁定契约:
- 不改动版本权威与发布规则；不改写历史事实；不删除 NOT RUN 门禁；不修改 01/02 原始日志。
必跑验证:
- git diff --check
- 核对文档中引用的全部证据路径存在，且 git diff --name-only 仅包含 Allowlist 文件
```

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
