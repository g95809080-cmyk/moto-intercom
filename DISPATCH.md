# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：<目标>
- 集成基线：`main` @ `<base-sha>`
- 收口条件：<验收与合并条件>

## 任务
| 任务ID | 分支 / Worktree | Allowlist | 锁定契约 | 必跑验证 | 状态 |
| --- | --- | --- | --- | --- | --- |
|  |  |  |  |  |  |

## 依赖与串行约束
- 共享热点文件默认单写串行：`IntercomService`、`IntercomStateMachine`、`SessionOrchestrator`、`SignalingProtocol`、transport adapters、Gradle 文件、数据库 schema 等（完整清单见 `CONSTITUTION.md`）。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
