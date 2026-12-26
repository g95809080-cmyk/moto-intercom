# R5 群组预览验证证据索引（2026-11-23-group-radio-r5）

本目录保存 R5 群组预览（`2.3.0-r5.preview.11`）在 2026-12-26 的自动化复验证据，由 R5-VERIFY-01（Android）与 R5-VERIFY-02（Node 群组云控制面）两个独立 Worktree 产出，原始日志未修改。

- 证据采集日期：**2026-12-26**（Asia/Shanghai）
- 证据采集基线：**`ce3c19e937a0fae26eac51d593cfd1880b838979`**（两个 Worktree 的 `git rev-parse HEAD` 一致）
- 当前 `main`：`be2ed15`，相对 `ce3c19e` 仅多出证据文档提交（`37dd725`、`63f268b` 采集，`463eaa7`、`be2ed15` 合并），代码与 `version.properties` 未变；实跑证据在 `ce3c19e` 采集，**不是在 `be2ed15` 上跑测**。
- 验证对象身份（取自 `version.properties`，未改动）：`2.3.0-r5.preview.11` / `versionCode = 17` / Source `03b5fcfea465c3e49c4a63c4735dd26509d89001`；主线 `1.2.3+f587472` / `versionCode = 7`。
- 整理后的验证记录：[../../2026-11-23-group-radio-r5.md](../../2026-11-23-group-radio-r5.md)（含版本时间线、可复现验证命令矩阵、历史记录与当前基线复验边界）。

## 结果速览

| 范围 | 结果 |
| --- | --- |
| Android 群组预览单测 | `305/305` 通过（`testGroupPreviewUnitTest` 304 + `testGroupPreviewReleaseUnitTest` 1） |
| Android 主线单测 | `881/881` 通过 |
| Android 单测合计 | `1186` 项通过，0 失败、0 错误、0 跳过 |
| Android Lint | 0 error / 284 warning（`lintGroupPreview` 98、`lintGroupPreviewRelease` 98、`lintDebug` 88） |
| 群组预览 debug APK | `com.kuma.motointercom.group.preview` / `2.3.0-r5.preview.11+03b5fcf` / `versionCode = 17`；本地调试签名（v1/v2 通过，非正式分发签名）；16 KB 对齐通过 |
| 主线 debug APK | `com.kuma.motointercom` / `1.2.3+f587472` / `versionCode = 7`；本地调试签名（v1/v2 通过，非正式分发签名）；16 KB 对齐通过 |
| 主线隔离核验 | 主线 APK ZIP/DEX 中 `volc=0`、`bytenn=0`、`ContextCompat=0`；群组预览阳性对照命中 |
| Node 群组云控制面 | `npm test` 退出码 `0`，`60/60` 通过（顶层 58，含嵌套子测试 60），0 失败/跳过 |

## 目录与文件

### `android/`（R5-VERIFY-01）

- [android/summary.md](android/summary.md) — 验证摘要、命令、统计、APK 核验与边界。
- [android/environment.log](android/environment.log) — Worktree、分支、HEAD、OS、JDK/Gradle/aapt2 版本。
- [android/apk-metadata.log](android/apk-metadata.log) — 三个 APK 的路径、字节数与 SHA-256。
- [android/group-preview-full.log](android/group-preview-full.log) — 群组预览全量（单测、release 策略单测、Lint、构建）完整日志。
- [android/group-preview-androidtest.log](android/group-preview-androidtest.log) — AndroidTest APK 编译完整日志。
- [android/mainline-regression.log](android/mainline-regression.log) — 主线回归（单测、Lint、构建）完整日志。
- [android/test-lint-statistics.log](android/test-lint-statistics.log) — JUnit XML 与 Lint XML 聚合统计。
- [android/group-preview-apk-badging.log](android/group-preview-apk-badging.log) — 群组预览 APK badging。
- [android/group-preview-apk-zipalign.log](android/group-preview-apk-zipalign.log) — 群组预览 APK 16 KB 对齐核验。
- [android/group-preview-apk-apksigner.log](android/group-preview-apk-apksigner.log) — 群组预览 APK 验签。
- [android/mainline-apk-badging.log](android/mainline-apk-badging.log) — 主线 debug APK badging。
- [android/mainline-apk-zipalign.log](android/mainline-apk-zipalign.log) — 主线 debug APK 16 KB 对齐核验。
- [android/mainline-apk-apksigner.log](android/mainline-apk-apksigner.log) — 主线 debug APK 验签。
- [android/mainline-isolation.log](android/mainline-isolation.log) — 主线隔离核验（ZIP/DEX）与群组预览阳性对照。

### `group-cloud/`（R5-VERIFY-02）

- [group-cloud/summary.md](group-cloud/summary.md) — Node 群组云验证摘要、统计与边界。
- [group-cloud/npm-test.log](group-cloud/npm-test.log) — `cd tools/group-cloud; npm test` 完整日志（退出码 0）。

## 复现

完整命令矩阵见主文档「可复现验证命令矩阵」：[../../2026-11-23-group-radio-r5.md](../../2026-11-23-group-radio-r5.md)。核心门禁为：

```powershell
# Node 群组云控制面（Node >= 22；仓库无独立 lint/typecheck 配置，门禁为 npm test）
cd tools/group-cloud; npm test

# Android（先设置 JDK 17）
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview
.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

## 边界与未验证项

- 未执行正式签名打包（未运行 `assembleGroupPreviewRelease` 等），未读取或复制 keystore、`local.properties`；本目录 APK 均为本地调试构建产物、本地调试签名（v1/v2 通过，非正式分发签名）。
- 未运行 `connected*AndroidTest`、模拟器或真机测试；`app-groupPreview-androidTest.apk` 仅编译产出。
- 物理设备门禁（真机双机/多机、蓝牙、道路、真实火山 OpenAPI 等）全部为 **NOT RUN**，见主文档「仍待完成的物理设备门禁（NOT RUN）」。
- 主文档中 2026-11-23 至 2026-11-29 的 preview.1–preview.11 记录属于历史记录，仓库内无对应原始日志可复现，本目录不承载其原始证据。
