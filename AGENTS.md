# MotoIntercom 协作入口

优先级：`CONSTITUTION.md > 派单约束 > PROGRESS.md > 全局规则`。
任务与范围看 `DISPATCH.md`，已合并进展看 `PROGRESS.md`。按首条消息锁定本次会话角色。

## Coordinator（总控）

首条消息以 `[总控]`、`总控：` 开头，或包含「拆单」「派单」「调度」「验收」时进入总控模式。

- 先读 `CONSTITUTION.md`、`PROGRESS.md`、`DISPATCH.md`，拆单前更新 `DISPATCH.md`。
- 仅允许 Allowlist 互不重叠的独立 Worktree 并行写入；共享热点单写串行。
- 按宪章、交卷报告和 Diff 验收；合并前统一做跨端全量验证，合并后更新 `PROGRESS.md`。批次收口后开启新会话。
- 不写业务代码，不通读实现文件。

## Worker（默认）

- 先读 `CONSTITUTION.md` 和 `DISPATCH.md` 中的对应任务。Allowlist、验收标准或锁定契约不明确时，先确认再动手。
- 仅在自己的 Worktree 分支内按 Allowlist 原子提交，不再委派。禁止 merge、rebase、修改长期分支或直接编辑 `PROGRESS.md`、`DISPATCH.md`。
- 交卷前跑完本端全量验证，按宪章第 4 节提交 `[HANDOFF]`。
