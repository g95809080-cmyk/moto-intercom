# R5-VERIFY-01 Android 群组预览验证证据

## 结论

PASS：本次必跑范围内 3 组 Gradle 命令、6 项 APK 基础核验及主线隔离核验均以退出码 `0` 通过；共执行 `1186` 项单元测试，`0` 失败、`0` 错误、`0` 跳过；Lint 为 `0` error、`284` warning。正式签名打包与真机/模拟器测试未执行，不据此声称相关验收通过。

## 执行信息

- 执行日期时间：`2026-12-26 17:00:34` 至 `2026-12-26 17:13:59`（Asia/Shanghai，UTC+08:00）
- Worktree：`C:\Users\Administrator\orca\workspaces\moto-intercom\r5-verify-01-android`
- 分支：`codex/r5-verify-01-android`
- 基线/验证时 HEAD：`ce3c19e937a0fae26eac51d593cfd1880b838979`
- 锁定身份：`groupPreviewVersion=2.3.0-r5.preview.11`、`groupPreviewVersionCode=17`、`groupPreviewCommit=03b5fcfea465c3e49c4a63c4735dd26509d89001`（未修改）
- OS：`Microsoft Windows NT 10.0.19044.0`（Windows 10 amd64）

## 环境版本

- JDK：`C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot`，OpenJDK `17.0.21.0.2`（Microsoft build `17.0.21.0.2+1-LTS`）
- Gradle：Wrapper `9.5.0`，Kotlin `2.3.20`，Launcher JVM `17.0.21.0.2`
- Android SDK Build-tools：`37.0.0`（`C:\Users\Administrator\AppData\Local\Android\Sdk\build-tools\37.0.0`）
- 核验工具版本：`aapt2` `2.20-15087165`；`zipalign.exe`、`apksigner.bat` 来自 Build-tools `37.0.0`
- 环境准备（PowerShell，进程赋值无退出码）：`$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"`
- 环境版本命令均退出码 `0`：`java -version`、`.\gradlew.bat --version`、`aapt2.exe version`；详见 `environment.log`

## 必跑 Gradle 命令

以下命令均在上述 Worktree 根目录执行。

| 命令 | 退出码 | 结果摘要 | 完整日志 |
| --- | --- | --- | --- |
| `$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"; .\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` | `0` | `BUILD SUCCESSFUL in 4m 41s`；106 tasks executed | `group-preview-full.log` |
| `$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"; .\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | `0` | `BUILD SUCCESSFUL in 40s`；64 actionable tasks（39 executed，25 up-to-date） | `group-preview-androidtest.log` |
| `$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"; .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` | `0` | `BUILD SUCCESSFUL in 2m 49s`；68 actionable tasks（65 executed，3 up-to-date） | `mainline-regression.log` |

## 测试与 Lint 统计

测试统计来自 Gradle 生成的 JUnit XML；Lint 统计来自各变体 Lint XML 报告，汇总记录见 `test-lint-statistics.log`。

| 测试任务 | 套件数 | 测试数 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `testGroupPreviewUnitTest` | 45 | 304 | 0 | 0 | 0 |
| `testGroupPreviewReleaseUnitTest` | 1 | 1 | 0 | 0 | 0 |
| 群组预览合计 | 46 | 305 | 0 | 0 | 0 |
| `testDebugUnitTest` | 105 | 881 | 0 | 0 | 0 |
| 总计 | 151 | 1186 | 0 | 0 | 0 |

`testGroupPreviewReleaseUnitTest` 为策略单测；Gradle 日志中出现的 `> Task :app:pre*Build SKIPPED` 属于标准预构建任务，不是被跳过的测试用例。JUnit `skipped=0`。

| Lint 报告 | 错误 | 警告 | 其他 |
| --- | ---: | ---: | ---: |
| `lint-results-groupPreview.xml`（`lintGroupPreview`） | 0 | 98 | 0 |
| `lint-results-groupPreviewRelease.xml`（`lintGroupPreviewRelease`） | 0 | 98 | 0 |
| `lint-results-debug.xml`（`lintDebug`） | 0 | 88 | 0 |
| 合计 | 0 | 284 | 0 |

## APK 产物与核验

仅记录构建产物路径与元数据，未复制 APK 二进制到仓库。

| 产物 | 相对 Worktree 的 APK 路径 | 字节数 | SHA-256 | 核验范围 |
| --- | --- | ---: | --- | --- |
| 群组预览 | `app/build/outputs/apk/groupPreview/app-groupPreview.apk` | 124,860,853 | `14731b5d01bb1ddb71198815c41632371dd49539cd62acae0b6fa8ce9f9b6b41` | badging、zipalign、apksigner、隔离探针阳性对照 |
| 主线 debug | `app/build/outputs/apk/debug/app-debug.apk` | 58,475,104 | `d03d8bec21b232573105ee439f17444938c6b7837435eb691530e2287cdfebc1` | badging、zipalign、apksigner、隔离核验 |
| 群组预览 AndroidTest | `app/build/outputs/apk/androidTest/groupPreview/app-groupPreview-androidTest.apk` | 1,311,580 | `2f9be3cf5bec4413a10d33a426ba3938fbe964903d3a4bc984ba1ba810bce028` | 仅编译产出，未执行 badging/对齐/签名核验 |

### 群组预览 APK

- `aapt2 dump badging`（退出码 `0`）：包名 `com.kuma.motointercom.group.preview`，`versionCode=17`，`versionName=2.3.0-r5.preview.11+03b5fcf`，`minSdkVersion=23`，`targetSdkVersion=36`，`compileSdkVersion=37`，Launcher 为 `com.kuma.motointercom.GroupActivity`，`native-code: 'arm64-v8a' 'armeabi-v7a' 'x86_64'`，包含 `application-debuggable`；详见 `group-preview-apk-badging.log`。
- `zipalign -c -P 16 4`（退出码 `0`）：16 KB 页面对齐核验通过；详见 `group-preview-apk-zipalign.log`。
- `apksigner verify --verbose`（退出码 `0`）：v1（JAR signing）`true`、v2 `true`、1 个 signer；v3/v3.1/v3.2/v4 为 `false`。存在 AGP `META-INF` 条目未受 v1 保护的常规 warning，未影响退出码与 v2 全包签名校验；详见 `group-preview-apk-apksigner.log`。

### 主线 debug APK

- `aapt2 dump badging`（退出码 `0`）：包名 `com.kuma.motointercom`，`versionCode=7`，`versionName=1.2.3+f587472`，`minSdkVersion=23`，`targetSdkVersion=36`，`compileSdkVersion=37`，Launcher 为 `com.kuma.motointercom.MainActivity`，`native-code: 'arm64-v8a' 'armeabi-v7a' 'x86_64'`，包含 `application-debuggable`；详见 `mainline-apk-badging.log`。
- `zipalign -c -P 16 4`（退出码 `0`）：16 KB 页面对齐核验通过；详见 `mainline-apk-zipalign.log`。
- `apksigner verify --verbose`（退出码 `0`）：v1 `true`、v2 `true`、1 个 signer；v3/v3.1/v3.2/v4 为 `false`，存在同类 `META-INF` v1 warning；详见 `mainline-apk-apksigner.log`。
- 主线隔离核验（退出码 `0`，`mainline-isolation.log`）：
  - ZIP 条目扫描：`203` 个条目中 `volc=0`、`bytenn=0`、`ContextCompat=0`。
  - DEX 定义类扫描（`apkanalyzer dex packages --defined-only`）：`20112` 个类中预览专属 `volc=0`、`bytenn=0`、`android.support.v4.content.ContextCompat=0`。
  - 主线内存在 `7` 个 `androidx.core.content.ContextCompat*` 类，属于 AndroidX 正常基础依赖，不是 `groupPreview` 的最小 `android.support.v4` 兼容桥，故不计入预览泄漏。
  - 阳性对照：同一探针在群组预览 APK 上检出 ZIP `volc=3`、`bytenn=2`，DEX `volc=31`、`android.support.v4.content.ContextCompat=1`（DEX `bytenn=0`，bytenn 为原生库），证明探针非空跑。

主线隔离可复现命令（JDK 17 `jar.exe` 与 SDK `apkanalyzer.bat`；完整输出及退出码见 `mainline-isolation.log`）：

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot'; $env:Path="$env:JAVA_HOME\bin;$env:Path"
$apk = 'app/build/outputs/apk/debug/app-debug.apk'
$zip = & "$env:JAVA_HOME\bin\jar.exe" tf $apk
@($zip | Select-String -Pattern 'volc' -CaseSensitive:$false).Count
@($zip | Select-String -Pattern 'bytenn' -CaseSensitive:$false).Count
@($zip | Select-String -Pattern 'ContextCompat' -CaseSensitive:$false).Count
$dex = & 'C:\Users\Administrator\AppData\Local\Android\Sdk\cmdline-tools\latest\bin\apkanalyzer.bat' dex packages --defined-only $apk
$classes = @($dex | Where-Object { $_ -match '^C ' })
@($classes | Select-String -Pattern 'volc' -CaseSensitive:$false).Count
@($classes | Select-String -Pattern 'bytenn' -CaseSensitive:$false).Count
@($classes | Select-String -Pattern 'android\.support\.v4\.content\.ContextCompat' -CaseSensitive:$true).Count
```

## 证据文件索引

- `environment.log`：Worktree、分支、HEAD、OS、JDK/Gradle/aapt2 版本与命令退出码。
- `apk-metadata.log`：APK 路径、字节数与 SHA-256。
- `group-preview-full.log`、`group-preview-androidtest.log`、`mainline-regression.log`：三组 Gradle 命令完整日志（含命令、工作目录、起止时间与退出码）。
- `test-lint-statistics.log`：JUnit XML 与 Lint XML 统计。
- `group-preview-apk-badging.log`、`group-preview-apk-zipalign.log`、`group-preview-apk-apksigner.log`：群组预览 APK 核验日志。
- `mainline-apk-badging.log`、`mainline-apk-zipalign.log`、`mainline-apk-apksigner.log`：主线 debug APK 核验日志。
- `mainline-isolation.log`：主线隔离可复现命令、结果及群组预览阳性对照。

## 未执行或失败项

- 失败项：无，本目录记录的所有验证命令退出码均为 `0`。
- 未执行正式签名打包：按派单约束未运行 `assembleGroupPreviewRelease`，未读取或复制 `keystore`、`local.properties`，未读取或泄露任何密钥/token；本证据仅覆盖本地 `groupPreview` / `debug` 构建。
- 未执行设备测试：未运行 `connected*AndroidTest`、模拟器或真机/蓝牙/道路验收；`app-groupPreview-androidTest.apk` 仅完成编译，不声称设备侧 PASS。
- 本次派单未要求 beta 变体门禁，未运行 `testBetaUnitTest` / `lintBeta` / `assembleBeta`。
