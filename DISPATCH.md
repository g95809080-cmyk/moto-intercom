# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：<待用户提供>
- 集成基线：`main` @ `<base-sha>`
- 收口条件：<待批次目标确认后填写>
- 批次状态：待拆单（等待目标与验收范围）

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
|  |  |  |  |  |  |  |  |  |

## 依赖与串行约束
- 依赖关系：<任务间依赖与执行顺序；无则填「无」>
- 并行前提：各任务 Allowlist 互不相交；共享热点文件单写串行。
- 共享热点文件默认单写串行：`IntercomService`、`IntercomStateMachine`、`SessionOrchestrator`、`SignalingProtocol`、transport adapters、Gradle 文件、数据库 schema 等（完整清单见 `CONSTITUTION.md`）。

## 派单展开
- 每个任务按 `CONSTITUTION.md` 第 4 节模板补充完整派单：任务 ID/分支/基线、目标、验收标准、Allowlist、Denylist、锁定契约、必跑验证。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
