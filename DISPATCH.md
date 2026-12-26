# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：处理今晚真机实测后确认的两项群组预览体验问题：蓝牙对讲时高德通话播报提示、群组前台通知高频刷新限流。
- 集成基线：`main` @ `c5c11cd`
- 收口条件：两项任务验收通过，群组预览端全量验证通过，合并到 `main` 并更新 `PROGRESS.md`。
- 批次状态：已拆单，待派发。

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R5-NAV-HINT | `codex/r5-nav-hint` / `C:\Users\Administrator\orca\workspaces\moto-intercom\r5-nav-hint` | 蓝牙对讲用户在群组预览的声音通路/音频设置区域能看到清晰中文提示：与高德等导航同时使用时，请在导航 App 开启“通话时导航播报”，否则可能只有对讲声；文案不承诺 App 自动修改第三方设置。提示不破坏现有玻璃风格布局，并有群组预览 Compose 测试覆盖。 | `app/src/groupPreview/java/com/kuma/motointercom/group/ui/GroupInRoomScreen.kt`, `app/src/groupPreview/java/com/kuma/motointercom/group/ui/GroupSettingsAndLogsScreens.kt`, `app/src/testGroupPreview/java/com/kuma/motointercom/GroupScreenComposeTest.kt` | `PROGRESS.md`, `DISPATCH.md`, `version.properties`, `GroupIntercomService.kt`, 其他 Worker 文件/分支, 主线 `app/src/main/**`, `app/src/beta/**` | 不改 `AudioRouteSelection`、`AudioRouteController`、音频焦点/通话模式行为、wire contract、版本号或 Service 状态机；仅新增/调整群组预览 UI 提示与对应测试。 | `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`；`.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | 无 | 已派发 |
| R5-NOTIF-LIMIT | `codex/r5-notif-limit` / `C:\Users\Administrator\orca\workspaces\moto-intercom\r5-notif-limit` | 修复群组前台服务在 `publish()` 高频调用 `NotificationManager.notify()` 导致系统 `NotificationService` 限流（实测约 5.4 次/秒）的问题：相同通知内容不重复 notify，连续状态变化合并/节流但不丢失最终状态，首次前台通知及终态/错误状态仍及时显示；有单元测试覆盖高频发布、内容去重与尾态刷新。 | `app/src/groupPreview/java/com/kuma/motointercom/GroupIntercomService.kt`, `app/src/testGroupPreview/java/com/kuma/motointercom/GroupIntercomServiceTest.kt`, `app/src/testGroupPreview/java/com/kuma/motointercom/GroupNotificationThrottleTest.kt` | `PROGRESS.md`, `DISPATCH.md`, `version.properties`, UI 文件, 其他 Worker 文件/分支, 主线 `app/src/main/**`, `app/src/beta/**` | 不改变群组状态机、网络/音频行为、通知 ID/渠道/前台服务语义；不通过删除通知、降低前台服务优先级或跳过断言绕过问题；仅调整通知分发节流/去重与对应测试。 | `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`；`.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | 无 | 已派发 |

## 依赖与串行约束
- 依赖关系：无，可并行；两项 Allowlist 互不相交。
- 并行前提：各任务 Allowlist 互不相交；共享热点文件单写串行。
- 共享热点文件：`GroupIntercomService.kt` 仅由 `R5-NOTIF-LIMIT` 单写；`R5-NAV-HINT` 不得触碰 Service 或音频核心。

## 派单展开
### [TASK] R5-NAV-HINT | 分支: `codex/r5-nav-hint` | 基线: `c5c11cd`
目标:
- 在群组预览端补充蓝牙对讲与导航同时使用时的中文引导提示，告知用户需在导航 App 开启通话时播报。
验收标准:
- 房间内音频通路面板和设置页音频区域至少一处（优先两处一致）展示清晰、简短的中文提示，明确高德导航需开启“通话时导航播报”，且不承诺自动修改第三方设置。
- 保持现有玻璃风格和既有测试标签/交互；常见手机宽度下文案不溢出、不遮挡操作。
- 更新群组预览 Compose 测试断言提示可见，并跑通本端全量验证。
Allowlist:
- `app/src/groupPreview/java/com/kuma/motointercom/group/ui/GroupInRoomScreen.kt`
- `app/src/groupPreview/java/com/kuma/motointercom/group/ui/GroupSettingsAndLogsScreens.kt`
- `app/src/testGroupPreview/java/com/kuma/motointercom/GroupScreenComposeTest.kt`
Denylist:
- 默认 Denylist（`PROGRESS.md`、`DISPATCH.md`、`version.properties`、其他 Worker 文件/分支）以及 `GroupIntercomService.kt`、主线 `app/src/main/**`、`app/src/beta/**`。
锁定契约:
- 不改 `AudioRouteSelection`、`AudioRouteController`、音频焦点/通话模式行为、wire contract、版本号或 Service 状态机。
必跑验证:
- `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`
- `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`

### [TASK] R5-NOTIF-LIMIT | 分支: `codex/r5-notif-limit` | 基线: `c5c11cd`
目标:
- 修复群组前台服务通知更新风暴：`publish()` 高频调用 `NotificationManager.notify()` 触发系统限流。
验收标准:
- 相同通知内容重复发布时不重复调用 `notify`；连续变化被合并/节流，且最终状态、首次前台通知和错误/终态通知不丢失、不过度延迟。
- 不删除前台通知，不改变通知 ID/渠道/点击行为，不降低前台服务语义。
- 补充单元测试覆盖高频发布、内容去重、尾态刷新，并跑通本端全量验证。
Allowlist:
- `app/src/groupPreview/java/com/kuma/motointercom/GroupIntercomService.kt`
- `app/src/testGroupPreview/java/com/kuma/motointercom/GroupIntercomServiceTest.kt`
- `app/src/testGroupPreview/java/com/kuma/motointercom/GroupNotificationThrottleTest.kt`
Denylist:
- 默认 Denylist（`PROGRESS.md`、`DISPATCH.md`、`version.properties`、其他 Worker 文件/分支）以及 UI 文件、音频路由核心、主线 `app/src/main/**`、`app/src/beta/**`。
锁定契约:
- 不改变群组状态机、网络/音频行为、通知 ID/渠道/前台服务语义；不跳过断言或放宽门禁。
必跑验证:
- `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`
- `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
