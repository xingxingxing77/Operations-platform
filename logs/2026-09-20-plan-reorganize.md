# 2026-09-20 plan/ 目录重整与三份计划合并

时区 +08:00，窗口 22:1x–22:3x（`date` 实测 22:18 前后开始）。触发原因：用户指出 `plan/` 下命名混乱（`*-v2.md`、`*-v3.md`、`stage-07`、`handoff-*`、`.baton-test.md` 混在一堆，无法排序也无法判断哪份是现行版），要求统一为「日期 + 项目开发方向」，并把**三份实施计划合并成一份总计划，不得缩减内容**。

## 1. 当前执行的是哪份计划（回答用户的问题）

- **总纲**：`plan/2026-09-20-商城全栈交付与AI能力总计划.md`，分三部分 —— ① 后端阶段一～六、② 前端阶段七、③ AI 能力（`mall-ai` sidecar）。
- **进度真值**：`plan/automation-queue.md`（状态头 + Q1~Q10 队列）。
- **现在做到**：第一部分与第二部分已基本落地（Q1~Q5-T0 见队列），**第三部分（AI 能力）一行未动**，入口受铁律 17 的四个硬条件约束，且门禁产物 `plan/REVIEW-ai-plan-v3-gate.md` 与 `plan/automation-queue-plan3.md` **至今不存在**。当前 `cursor: Q5`，下一刀是 Q5 第 2 步 B6 MockMvc。

## 2. 合并：逐字节拼接 + 可验证的不缩减（已实测）

**做法**：不手写、不摘要，用脚本 `plan/_merge_plans.py` 把三份原文按字节读入、加分部标题后拼接，然后**重新读取产物做包含校验**：任一原文的完整文本未出现在产物里就 `sys.exit(1)`，不产出半成品。

```
master bytes = 179248, sources total = 176029, header+separators = 3219
OK: 三份原文均逐字节完整包含
| implementation-plan-stages-1-6-v2.md | 109983 | d961d8eb1fceee68 | ✅ 是 |
| frontend-plan-stage-07.md            |  45010 | 1dfb549f90e677e0 | ✅ 是 |
| ai-implementation-plan-v3.md         |  21036 | 79e0ffce9aabb67a | ✅ 是 |
```

产物 1644 行，尾部自动写入这张校验表（字节数 + sha256 前 16 位 + 包含判定），所以「没缩减」这件事是**文档里自带可复核凭据**的，不是我口头保证。

**归档而非删除**：三份原文改名后移入 `plan/_archive/`。理由写在 `plan/README.md` —— `plan/` 被 `.gitignore` 排除，**这里没有 git 历史兜底**，删了就找不回来。

## 3. 改名与引用同步（已实测）

`plan/_reorganize.py` 做三件事：移动改名 → 替换活文档里的旧路径 → **残留校验**（再扫一遍，任一活文档仍含旧名即退出）。

| 旧名 | 新名 |
|---|---|
| `implementation-plan-stages-1-6-v2.md` | `_archive/2026-09-19-后端六阶段实施计划.md`（内容并入总计划第一部分） |
| `frontend-plan-stage-07.md` | `_archive/2026-09-19-前端阶段七实施计划.md`（第二部分） |
| `ai-implementation-plan-v3.md` | `_archive/2026-09-19-AI能力实施计划.md`（第三部分） |
| `env-run-baseline.md` | `2026-09-19-运行基线与环境处置.md` |
| `api-contract-seckill.md` | `2026-09-19-秒杀链路契约.md` |
| `Sentinel-spike-结论.md` | `2026-09-20-可观测性Sentinel限流spike结论.md` |
| `handoff-2026-09-20.md` / `-q3b.md` | `2026-09-20-会话交接-后端阶段收口.md` / `-Q3b热搜词.md` |
| `.baton-test.md` | `2026-09-20-实测记录-排程能力与接力机制.md` |

**日期取文档自己正文里写的制定/修订日期，不取文件 mtime** —— 否则会出现「文件名说 09-20、正文说 09-19」的自相矛盾。

引用同步覆盖 10 个文件（4 个 plan 文档 + `automation-queue.md` + 5 个 `docs/`）。校验输出 `OK: 活文档里已无旧文件名引用`。

**两个刻意保留原名**：`automation-queue.md` 与门禁产物 `automation-queue-plan3.md` / `REVIEW-ai-plan-v3-gate.md` —— 两个排程作业的 prompt 里逐字写着这些路径，改名等于让作业找不到进度真值。已在 `plan/README.md` 记为例外。

## 4. 改名带来的连带破坏（自查后修掉）

**排程作业的 prompt 里引用了被我改名的文件**。若用户日后重新 enable，作业会读不到 handoff / 运行基线 / 三份计划 —— 尤其门禁作业会「找不到计划」而可能误判为阻塞。

处理：用 `qoder_cron update` 把两个作业（驱动器 `0c184a29…`、门禁 `aabbb1a6…`）的 prompt 同步到新路径，并顺手把本轮新增的三条规则写进 prompt：收尾四件套里加「未解决问题写进 `error/`」、加「只启动当前必要服务，停 JVM 前先确认是谁起的」、把「判据一律 `jq .code`」改成「用 `python -c`（本机没有 jq）」。两个作业**仍保持 `enabled:false`**，未擅自启用。

⚠️ **本轮自纠**：更新门禁 prompt 时我打错一个字（「绝不写业务代码」写成「绘不写业务代码」），发现后又发了一次修正。

## 5. 另一条自纠：批量替换污染了历史日志

`_reorganize.py` 的字符串替换是全局的，它把 `automation-queue.md` 变更日志里 **15:40 那条历史记录**改成了「用户把第三份计划放进 `plan/…总计划.md 第三部分`」—— 而当时放进来的确实是独立的 `ai-implementation-plan-v3.md`，总计划是 6 小时后才合并的。**历史行不能被"顺手更新"**，已改回事实表述并括注当前落点。

教训：批量改名要区分**活引用**与**历史记录**，后者只能追加不能改写。

## 6. 环境与其他

- 按用户要求**已关闭小程序工程**（`cli close`），并按「只开必要服务」把 `mall-mongo`、`mall-rabbitmq` 停着未启（Q5 后续用 Testcontainers 自带容器）。
- **App 端（Android/iOS 打包）与真机验证已按用户指示推迟**，边界保留在 `docs/frontend/app.md` §6 与队列 Q4 的未验项里。
- 规则已写入记忆：`project-plan-output-dir.md`（只写 plan/、执行前必须读 plan/、命名规范、两个例外、plan/ 无 git 兜底）、`feedback-minimal-services.md`、`feedback-error-log-convention.md`。
- 提交：本仓一条（`docs/` 5 处路径同步 + 本日志 + `logs/README.md`）。`plan/` 在 gitignore 内，不进提交。未 push。
