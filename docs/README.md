# mall-dev 项目文档（入库、可审）

> 这里是**给审查者看的工程文档**。和 `plan/` 的分工是硬性的：
>
> | 目录 | 进 git | 内容 | 谁写 |
> |------|--------|------|------|
> | `docs/` | ✅ | 系统现状、接口契约、数据模型、决策依据、运维手册 | 每次改动代码的人（含自动化任务）**必须同步** |
> | `plan/` | ❌（`.gitignore:14`） | 实施计划、排期、工作稿、交接与队列 | 干活的人自己看，不作为交付物 |
>
> 判据一句话：**「别人 clone 仓库能不能看到」——能看到的结论写 `docs/`，只在推进过程中有用的写 `plan/`。**

---

## 文档地图

| 文档 | 内容 | 状态 |
|------|------|------|
| [architecture.md](architecture.md) | 服务拓扑、端口真值、网关路由与白名单、配置生效链、中间件实跑版本与 compose 漂移 | ✅ 已按实测写 |
| [api/README.md](api/README.md) | 接口约定：响应壳、鉴权形态、分页字段、错误码归属 | ✅ 已按实测写 |
| [api/seckill.md](api/seckill.md) | 秒杀 C 端 + 管理端契约（含 Redis 键、状态机、幂等与取消语义） | ✅ 冻结项已入库 |
| [api/comment.md](api/comment.md) | 评价：C 端提交/列表 + 管理端审核 | ⬜ 待补（阶段二已交付，属**补写**） |
| [api/payment-refund.md](api/payment-refund.md) | 支付回调、落账幂等、退款 | ⬜ 待补（阶段三已交付，属**补写**） |
| [api/search.md](api/search.md) | ES 检索、高亮、热搜词 | ✅ 检索/分词/高亮 **Q3**、热搜词与防刷 **Q3b**（§6 + D27）均已实测；**前端渲染与双源链路已按 Q4 接通**（见 [frontend/app.md](frontend/app.md) + D28） |
| [database/schema-changes.md](database/schema-changes.md) | DDL 台账：脚本、执行状态、回滚 | ✅ 已按实测写 |
| [decisions.md](decisions.md) | 决策台账（ADR）：为什么这么做，代价是什么 | ✅ 已有 29 条（D1–D29 连续，撞号已修） |
| [backend/auth-satoken.md](backend/auth-satoken.md) | 会员/后台双登录态、`StpMemberUtil` vs `StpUtil`、token 头与前缀 | ⬜ 待补 |
| [backend/mq-queues.md](backend/mq-queues.md) | 队列拓扑、per-message TTL 与 DLX、两条链路序列化差异、消费端容器配置 | ✅ 已按实测写（Q1） |
| [backend/observability.md](backend/observability.md) | Trace/Zipkin/Sentinel 接入现状与判据 | ✅ 已按实测写（Q1，含 Sentinel 四条判据证据） |
| [frontend/app.md](frontend/app.md) | C 端 `mall-app-web`：命令、接口基址、搜索双源链路、坑 | 🟡 **Q4 搜索链路已按实测写**（含两条接口基址与验证陷阱）；目录约定与其余页面状态机仍待补（Q8） |
| [frontend/admin.md](frontend/admin.md) | 后台 `mall-admin-web`：菜单由 `ums_menu` 控制等 | ⬜ 待补 |
| [testing.md](testing.md) | 测试门禁（unit vs `@Tag("integration")`）、回归网覆盖矩阵 | 🟡 **Q5 的 T0 容器冒烟门禁已跑通并按实测写**（镜像/tag、命令细节、5.7 dump 灌 8.0 的可行性结论）；B6 与并发/支付用例仍待补 |
| [operations/runbook.md](operations/runbook.md) | 起停顺序、健康门禁、Nacos 发布约定、内存预算、功能开关回滚 | 🟡 **§1/§2/§3/§4 已按 2026-09-21 00:14–00:24 实测写**（Docker Desktop 真实路径在 E 盘、各阶段最小服务集、启动耗时、回收判据）；🔴 记录了本机复发故障：**mall-redis/mall-mysql 与隔壁项目 `milk-tea-*` 抢同一对宿主端口 6380/3307**，谁先起谁赢，mall 起不来先 `docker port` 查占用别当成自己坏了。Nacos 发布细则仍待补（底稿在 `plan/2026-09-19-运行基线与环境处置.md`） |
| [security-review.md](security-review.md) | 越权/资损面清单与当前防护落点（幂等归属校验、退货金额封顶、CORS 待收敛） | ✅ 凭据面已实测（**Q2**）；其余 7 面条目已建但标「本轮未复验」，归 **Q8** 逐条判定 |

---

## 维护铁律

1. **改代码必改文档**：新增/修改对外接口 → 同步 `api/` 对应文件；动了表结构 → 同步 `database/schema-changes.md`；做了技术取舍 → 在 `decisions.md` 追加一条。漏同步视为本轮改动未完成。
2. **每条结论带证据**：写 `文件:行号`、命令输出或提交号。写不出证据的行为要么标 `⚠️ 未验`，要么别写。
3. **区分三态**：`已实测` / `已实现但未验（说明为什么验不了）` / `环境或工具造成的假异常`。第三份计划（AI）审查会拿这条对照，含糊处会被直接打回。
4. **不写理想态**：文档描述当前系统真实行为，包括已知缺陷（例如普通下单库存链路是 TOCTOU、`pms_comment.collect_couont` 拼写错误保留）。已知缺陷要写在哪：`decisions.md` 的「已知未做」段 + 对应 api 文档的边界说明。
5. **文档不掺水**：一页能写清的不要拆成三份；没有内容的待补文件**不要先建空文件占位**（会被判定为虚假交付）。
6. **跨仓内容标注仓库路径**：前端两个仓是独立 git 仓（`E:\java-agent\mall-app-web`、`E:\java-agent\mall-admin-web`），本文档只写「契约与约定」，不复制它们的源码细节。
