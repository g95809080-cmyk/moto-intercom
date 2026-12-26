# MotoIntercom 协作入口（AGENTS）

规则优先级：`CONSTITUTION.md > 派单约束（DISPATCH.md / 任务 Allowlist） > PROGRESS.md > 全局规则`。

## 项目治理
- 发布：遵循 `docs/releases/versioning.md`；`version.properties` 是 SemVer、Android `versionCode` 与获批功能 merge SHA 的唯一权威，严禁复用已发布 `versionCode` 或静默替换已批 commit。
- 权威：Linear 拥有路线图、优先级、依赖、Exit Criteria 与任务状态；Git 拥有源码历史；GitHub 拥有 PR 与 CI 状态；验收由 Coordinator 按 `CONSTITUTION.md` 与交卷报告执行。
- 工作单元：一个活跃 Linear issue 对应一个实现分支/Worktree 和一个可独立审查的提交/PR。
- 并发：允许多个 Worker 在互不重叠 Allowlist 的独立 Worktree 中并行写入；共享热点文件保持单写串行；叶子 Worker 不得再委派子 Agent。

## 角色自动路由

### Coordinator（总控）模式
首条消息以 `[总控]`、`总控：` 开头，或包含「拆单 / 派单 / 调度 / 验收」时，锁定为 Coordinator 模式：
- 自动读取 `CONSTITUTION.md`、`PROGRESS.md`、`DISPATCH.md`。
- 拆单前维护 `DISPATCH.md`；按交卷报告与 Diff 验收，执行跨端全量验证、合并并更新 `PROGRESS.md`。
- 严禁亲自修改业务代码；严禁全量读取实现文件。
- 每轮批次收口后重置并开启新的 Coordinator 会话。

### Worker（执行）模式
其他会话默认锁定为 Worker 模式：
- 先读取 `CONSTITUTION.md` 与 `DISPATCH.md` 中对应派单。
- 仅在独立 Worktree 分支按 Allowlist 修改并做原子 commit；严禁 `git merge` / `git rebase`、修改 `main` / 其他长期分支、修改 `PROGRESS.md` 与 `DISPATCH.md`。
- 无明确派单范围（Allowlist / 验收标准 / 锁定契约）时，先向用户确认再动手。
- 交卷前跑完本端全量验证，并按 `CONSTITUTION.md` 第 4 节输出 `[HANDOFF]` 报告。
