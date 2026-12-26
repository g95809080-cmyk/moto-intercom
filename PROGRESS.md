# PROGRESS

仅由 Coordinator 维护。Worker 只读，进展写入交卷报告，由 Coordinator 合并后更新本文件。

## 当前基线
- 分支：`main`
- 版本与发布：以 `version.properties` 与 `docs/releases/versioning.md` 为准

## 已完成批次
- 2026-12-26 R5 真机体验修复（`R5-NAV-HINT` / `R5-NOTIF-LIMIT`）：合并导航通话播报提示 `629d455`（房间音频面板与设置页提示卡 + Compose 测试）及群组前台通知节流 `a3748b3`（350ms 合并/尾态刷新/内容去重 + 单测）。总控在合并结果上验证：`testGroupPreviewUnitTest` 317/317、`testGroupPreviewReleaseUnitTest` 1/1、双 Lint 0 错误、群组预览 APK 与 AndroidTest 构建通过。
- 2026-12-26 真机复测（`319dbbb`，Android 16 / API 36，`groupPreview` 调试签名）：本地单人房间内 3.64 秒内发出 60 次频道切换点击，前台通知入队 10 次，未观察到系统限流，最终通知与公共频道一致。常规字号下房间音频面板和设置页均完整显示高德播报提示。未验证超大字号、双机通话或道路场景，未跑 `connected*AndroidTest`。
- 2026-12-26 R5 群组预览验证记录整理（`R5-VERIFY-01`/`02`/`03`）：合并 Android 证据 `463eaa7`、Node 证据 `be2ed15`、文档整理 `5364f8b`；证据位于 `docs/verification/evidence/2026-11-23-group-radio-r5/`，验证记录见 `docs/verification/2026-11-23-group-radio-r5.md`。
- 总控验证在 `ce3c19e` 上通过：Android 三组 Gradle 退出码 `0`、Node `npm test` 60/60；后续仅合并文档与证据。正式签名打包与物理设备门禁仍 `NOT RUN`。

## 进行中
- 无

## 阻塞 / 待决策
- 无
