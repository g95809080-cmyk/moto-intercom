# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：减少 Android 本地对讲风噪、轰鸣及 VOX 误触发，保护人声
- 集成基线：`codex/group-radio-r5` @ `a479137`
- 收口条件：同源对照、Diff 审核、Android 两端全量通过；道路听感另验
- 批次状态：执行中（续派复审补交）

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R5-WIND | codex/r5-wind / ../r5-wind | 见下 | 采集与滤波 | 其余 | PCM/VOX/NS | Android 两套 | 无 | 补交中 |

## 依赖与串行约束
- 依赖关系：无，单写
- 并行前提：各任务 Allowlist 互不相交；共享热点文件单写串行。
- 共享热点文件默认单写串行：`IntercomService`、`IntercomStateMachine`、`SessionOrchestrator`、`SignalingProtocol`、transport adapters、Gradle 文件、数据库 schema 等（完整清单见 `CONSTITUTION.md`）。

## 派单展开
[TASK] R5-WIND | 分支: codex/r5-wind | 基线: a479137
目标：在 RiderAudioEngine 采集处抑制低频风噪及轰鸣，改善 VOX 输入，兼顾低沉语音。
验收标准：离线同源前后对比，覆盖多采样率、低频混合语音、纯语音、阵风、误触发、静音恢复和边界；量化噪声衰减和语音保留，不靠整体压低音量。不新增整帧延迟或逐帧分配。
Allowlist：app/src/main/java/com/kuma/motointercom/{RiderAudioEngine,WindNoiseFilter}.kt 和 app/src/test/java/com/kuma/motointercom/WindNoiseFilterTest.kt
Denylist：其余全部（含治理、版本、构建、第三方、云端）
锁定契约：PCM 格式/游标、静音隔离、线程所有权、VOX 参数、RNNoise 开关/重置、AEC/AGC、协议不变。
必跑验证：宪章第 3 节主线及群组预览全部三条 Gradle 命令；总控另查设备条件。

复审补交（同分支 `240bd26`，范围不变）：处理同线程 I/O revision 变化、VOX 关门后重开、旁路后重启的滤波历史隔离；限制在有效 PCM 窗口内。保留现有测试，补强阵风与低男声复合信号对照，如实报告强风误开麦边界。VOX 禁用保持原直通。

暂停交接：Worker 因额度中断，半成品已复原到 `240bd26`，工作树干净。以下尚未完成，不合并：上述复审四项、补强测试、当前 HEAD 全量重验、超时环境根因与真机听感。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
