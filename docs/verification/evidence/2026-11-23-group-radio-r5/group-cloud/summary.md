# R5-VERIFY-02 Node 群组云控制面验证摘要

## 结论

`tools/group-cloud` 全量门禁 `npm test` 通过：退出码 `0`，60 项测试全部通过，0 失败、0 取消、0 跳过、0 待办。完整命令、退出码与原始 stdout/stderr 见同级 `npm-test.log`。

## 执行环境与身份

| 项目 | 值 |
| --- | --- |
| 执行日期时间 | 2026-12-26 17:01:00 +08:00 至 2026-12-26 17:01:19 +08:00 |
| Worktree 路径 | `C:\Users\Administrator\orca\workspaces\moto-intercom\r5-verify-02-cloud` |
| 分支 | `codex/r5-verify-02-cloud` |
| 基线/HEAD commit | `ce3c19e937a0fae26eac51d593cfd1880b838979` |
| Node 版本 | `v22.23.2`（满足 `>= 22`） |
| npm 版本 | `10.9.8` |

## 实跑命令与结果

- 工作目录：worktree 根目录
- 实际命令：`cd tools/group-cloud; npm test`
- 展开命令：`node --test server.test.mjs entitlement.test.mjs`
- 退出码：`0`
- 日志文件：`docs/verification/evidence/2026-11-23-group-radio-r5/group-cloud/npm-test.log`

## 测试统计

| 指标 | 数值 |
| --- | --- |
| TAP 顶层测试编号 | `1..58` |
| 测试总数（含嵌套子测试） | `60` |
| 通过 | `60` |
| 失败 | `0` |
| 取消 | `0` |
| 跳过 | `0` |
| 待办 | `0` |
| 测试耗时 | `16502.3873 ms` |

## 说明与边界

- 仓库未配置独立 lint/typecheck 工具，Node 端门禁为 `npm test`。
- `npm-test.log` 先写入执行环境与命令，再合并记录 stdout/stderr，末尾记录结束时间与退出码；其中两次 `ExperimentalWarning: SQLite is an experimental feature` 为 Node 运行时提示，不影响测试结果。
- 本次未产生需提交的临时文件或数据库；未读取或创建 `.local/` 真实配置、生产 DB、密钥，未访问真实公网或真实火山 API。
- 仅验证 Node 群组云控制面，不替代 Android/iOS 端验证或物理设备门禁。
