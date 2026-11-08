# 分计划 04 · AI 能力（M4）与 RAG 档位定稿
> 🔴 **2026-11-08 剔除对话链（用户直令，见 `docs/decisions.md` D114）**：M4 线中的 C 端对话图（客服/导购）、偏好记忆、营销建议链、运营对话票口已整体剔除；
> **继续有效**：短期票与换票口（AI 搜索 + MallOps 用）、`/retrieval/search`（AI 搜索）、洞察、评价分析、商家回复建议、商品摘要、Text-to-SQL 四道闸、MallOps 全线。本文对对话图的判据与排期为历史事实，照旧保留。

> **入口**：`plan/README.md`（计划目录）。**本文件只管一件事**：AI 那条线（M4）的门禁、红线、RAG 定稿、**单位总账与开工顺序**。
> 🔴 **门的状态（2026-09-28 20:1x 翻面）**：`plan3_entry` 已由 `false` 改 **`true`**（用户令「将M4部分的所有相关内容抽取出来，继续开发」，登记在 `docs/decisions.md` **D69**）。**要读 M4 全线，只读 §6.7 那张表 + §6.8 的顺序与外部件**，别再去拼 `Plan-humun.md` §12~§14。
> **来源**：由原总纲 v2.10 逐字拆出（§6 M4 门禁与红线（193~214 行）+ §6.5 RAG 定稿（215~284 行）），**内容未改写**；行号是拆出时的原文件位置，用于对账。
> **改动规矩**：动本文件的排期/判据/口径之前先读 `plan/README.md` 的「维护规矩」；台账（`logs/`、`docs/decisions.md`、`plan/automation-queue.md`）与本文冲突时**以实测与台账为准**并回头改本文。

> **展开件**：AI 前端的可见面契约（SSE 载荷、卡片类型、三仓令牌）在 `plan/04a-AI前端详细设计.md`，那是本分计划的设计正文，不是独立计划。

---

## 6. M4：AI 能力（原第三部分）的门禁与红线

**门**：🔴 **2026-09-28 20:1x 由用户口头放行 ⇒ `plan3_entry` 已改 `true`**（原值 `false` 是用户 09-22 12:09 亲手关的，改它的目的是「取消自动进入 plan3，改为人工排期」，所以**这一次走的就是人工放行这条路**）。⚠️ 诚实登记一句：**队列铁律 17 的四个硬条件并没有全满足**——条件③ 要的 `plan/automation-queue-plan3.md` **不存在**（本轮 `ls` 现证），条件① 的 `mode: awaiting-plan3-approval` 也不成立（现值 `halted`）。⇒ 本轮开工**不依赖铁律 17 那条自动衔接链**，只依赖用户当轮指令（D69 带原话）。条件② 那份门禁报告 `plan-archive/designs/REVIEW-ai-plan-v3-gate.md` 结论「修正后可开工」，其「必须先修项」已在正文就地改掉。

**放行前必须先做的两件代码/配置项**（不是文档层）：① 网关给 mall-ai 写**静态** `uri: http://<host>:8000` —— `lb://mall-ai` 永远不成立（`nacos-sdk-python` 只读配置、不注册服务），这属配置改动，动手前按 D22 判越界；② 白名单不含 `/mall-ai/**` ⇒ **只带 aiTicket 的真实行为要先取读数**（401 还是放行），再定前端 token 装配。

**已裁决，不再讨论**（`docs/decisions.md` **D43**）：单进程单图 S1–S5、`thread_id = {memberId}:{sessionId}`、交接靠 `pending_topic`/`hop_count`/`agent_path`、**全项目只有一个对话入口 `/ai/chat/stream`**（路由知识不许复制进 Java 或浏览器）；A2A、Nacos Agent 注册中心、`AgentSupervisor`/`CrossAgentStateManager`/`ThreadStrategy`、三层记忆（Redis `user_hints` 当真相）、`/ai/chat/poll`、`POST /ai/human-fallback`、`DELETE /ai/memory/{memberId}`、Zustand/react-window/`EventSource` **全部否决**。§3.4 记忆红线（归会员域 `ums_member_ai_preference`、Redis 只当可丢缓存、双要素鉴权、画像不入 checkpoint、会员自助清除必做）与 FA0–FA5 逐控件规格在 v1 稿 `# 第三部分`。

**冻结的接口契约（FA0 产物，前后端各引用这一份；已实测支撑，改动要两端同批）**：

| 项 | 口径 |
|---|---|
| 换票 | `POST /mall-portal/member/ai/ticket`（带登录态）→ `data{ticket, expiresIn:300, sessionId(服务端权威), scope}`。`memberId` **永不出现在前端请求里**；票只存内存，前端只持久化 `lastSessionId` |
| 对话 | `POST /mall-ai/chat/stream`，**双头同发**：`Authorization`（网关要）+ `X-AI-Ticket`（mall-ai 要）。body `{sessionId, content, resume?}`；`resume` 是**唯一续答通道**（追问/改道/「这不是答案」都走它）。商品上下文**不入 body**，拼进首轮消息文本 |
| 四类事件 | `delta{text}` / `card{kind,items[],note,preferenceHint}` / `ask{question,collected,retryCount}` / `done{finishReason,aiFallback,traceId}`。`card.kind` 不在前端白名单 ⇒ 降级成 `note` 文本不猜结构；`done.currentAgent` **只许埋点，UI 分支严禁读** |
| 错误判别 | 真 HTTP 401 + `code:40101` = **票过期** ⇒ 重换票重发，**不登出**；真 401 无 40101 = 登录态失效 ⇒ 走登出；真 429 = Sentinel ⇒ 只看 status、不重试；HTTP 200 + `code!=200` = 业务失败 ⇒ 轻提示。AI 会话**不走** `utils/http.ts` 的 401 分支 |

**反哺后端的九条（B-F 清单，A 系列必须一并接走；B-F7 已撤销）**：`B-F1` 换票响应补 `expiresIn` + 服务端权威 `sessionId`｜`B-F2` 票失效用 `401 + 40101` 且 401 不再表达别的语义｜`B-F3` `card.items[]` 字段与**绝对图片地址**冻结｜`B-F4` 网关静态 `uri` + `Path=/mall-ai/**` + `StripPrefix=1`｜`B-F5` 真判据换成「SCG `httpclient.response-timeout` 显式配置并实测长连接不被掐」（本机无反代 ⇒ `X-Accel-Buffering` 是空操作）｜`B-F6` `done.aiFallback` 与 `X-AI-Fallback` 同义｜`B-F8` **SSE 断连检测必须挂响应侧**（实测 `req.on('close')` 从不触发，只有 `res.on('close')`）｜`B-F9` 每帧 `data:` 必须**单行紧凑 JSON**。


**A1 开工日的探针清单：原四道 + 本轮加三道 = 七道**：① checkpoint-sqlite 3.1.1 × LangGraph 1.2.x 兼容性；② OpenAI SDK × langchain-openai 1.5.1；③ Langfuse 4.15.4 的 `@observe` 导入路径；④ **未消费 interrupt 时重新 invoke 的行为**（不实测不许写码）；⑤ 🆕 **ES 8.12.0 服务端的两条 feature 边界**（`dense_vector` 的 `index_options.type=int8_hnsw` 是否可用；有无服务端 RRF retriever）—— 🔴 我**没有**查过 8.12 的 feature 边界，v1 稿把「int8_hnsw」和「客户端 RRF」当已定事实写是**没有证据的**，这两格要么实测要么降级；⑥ 🆕 云端端点形状（见 §6.5 ③）；⑦ 🆕 **三模型内存总账**（bge-m3 + 本地 cross-encoder reranker + qwen2.5-7B 同时驻留的实测峰值，对着 15.8GB 与「4 容器后 free 2.67GB」算）。成本口径：~~本机走 Ollama 零计费 ⇒ 否决按 Agent 分账~~ 🔴 **09-23 17:5x 作废**，见 §6.5 ④。



## 6.5 RAG 档位定稿（2026-09-23 17:5x 用户拍板 · 只落档，`plan3_entry` 仍是 `false`）

**先说清楚这一节的性质**：这是**设计定稿**，不是开工许可。M4 的门（§6 第一行）一个都没动。

### ① 语料底账（17:5x 一手读数，`document/sql/mall.sql` 精确反引号表名计数）

| 语料面 | 表 | 种子数据 | 子系统现状 | 缺什么 |
|---|---|---|---|---|
| 商品 | `pms_product` | **38 行**（入 ES 的是 `publish_status=1` 的 **20 条**，`docs/api/search.md:56`） | 完整（admin CRUD + `importAll` 分批已实测 T-32） | **只缺量** |
| FAQ / 政策 | `cms_help`（`title` varchar(100) + `content` **text** + `category_id` + `show_status`） | **0 行** | MBG 层有（`CmsHelpMapper`），🔴 **admin 侧 Controller/Service 零、后台页零**（对照 `CmsSubjectController` 是有的） | 🔴 **09-24 04:4x 由「三缺」改「两缺 + 一待清洗」**：CRUD + 后台页仍零；**内容半边已到手**（12 条按 §7 放行，落库前必改 6 条）⇒ 缺的是**落库工装不是文案** |
| 评价 | `pms_comment` | **0 行** | portal 写路径在（`PortalCommentController` + `OmsPortalCommentServiceImpl`）；聚合表 `pms_comment_ai_aspect` 已按 v2.5 推荐②立项 | **只缺数据** |

🔴 **这张表是本节全部结论的地基**：v1 稿设计的 `BM25 top-50 + kNN top-50`，在今天可检的语料上是 **20 + 0 + 0 条** —— top-50 等于全库召回再排一次序。**「RAG 做到什么程度」这个问题被数据面压住了**，不补数据面，检索链路配到多深都无法证伪。

### ② 四格拍板原文与落定形态

| 格 | 用户口径 | 落定 |
|---|---|---|
| **A 语料面** | 全都做 | 三张面全上，但 A2 拆成 **A2.0 语料工装**（先做，零 LLM 花费）→ A2.1 hybrid 链路 → A2.2 rerank → A2.3 归一层。chunk 形态：**商品 1 条 = 1 向量**（文本短，切块无收益）；**`cms_help.content` 按标题+段落切**（text 字段，是唯一真需要切块的一面）；**评价按 `pms_comment_ai_aspect` 的 aspect 维度**，不按单条（单条一句话，一条一向量会爆量且信息密度太低） |
| **B 评测底座** | 按推荐 | 🔴 **判据降级**：A2 验收**不写**任何"检索质量提升"，只写「链路通 + 排序确定 + 降级真发生 + 增量达标」。质量类指标（recall@k / MRR / nDCG）**全仓零命中**的现状**本轮不补**，触发条件写死：等 A2.0 把可检语料做到 **≥300 条** 再开评测集，否则测出来的是噪声 |
| **C rerank** | 要补，选企业级 | **两层，见 ③** |
| **D 查询改写** | 按推荐 | **见 ④** |

### ③ C 定稿 —— rerank 两层（企业级 = 热路径不吃外部依赖）

| 层 | 实现 | 用在哪 | 硬约束 |
|---|---|---|---|
| **L1 热路径** | **本地 cross-encoder** `bge-reranker-v2-m3`（base 或 int8，Python sidecar + sentence-transformers CPU 推理，走 D23 已实测可达的 `hf-mirror.com`） | `aiSearch` 同步链路 | 零 per-query 费用、无 429、P99 可控；**内存要过 §6 探针⑦** |
| **L2 精排增强** | **云端 StepFun `step-3.5-flash`** listwise | 只给 A4 最终推荐（top-k ≤ 10）与 A5 摘要，**不进搜索热路径** | 并发闸 ≤ 5、日预算闸、超时/429 熔断 ⇒ 回落 L1 |

**③-b 两阶段的目标分工（18:0x 用户转来一份 bi-encoder→cross-encoder 参考稿核对：与我方 D48 同形，但它逼出三条原文没写的数值口径）**

| 口径 | 定稿 | 为什么必须写 |
|---|---|---|
| **进精排的候选数是融合去重后的 N，不是"每路 50"** | 两路各 top-50 ⇒ 实际 **N ≈ 90–100 对** | 参考稿"数量已经很少、Cross-Encoder 可接受"是**按 GPU/托管 API 算的账**；本机是 **CPU 推理 + base 级编码器**，N 从 50 变 100 直接倍乘 P99 ⇒ 不许照搬那句结论，只照搬它的**分工** |
| **召回阶段不设分数下限** | 🚫 任何 `min_score`/相似度阈值都**不许放在阶段一**，只能放 rerank 之后（判据 6） | 两阶段各自的目标不同：阶段一只管**不漏**、阶段二才管**准与不信**。在召回侧卡阈值 = 用错那把尺子，会把"该被精排捞回来的"先杀掉 |
| **kNN 的 `num_candidates` 必须大于 top-k** | `num_candidates ≥ 10 × top-k`（默认 top-50 ⇒ **≥500**），从配置读并打日志 | HNSW 是**近似**最近邻：不撒这个余量，"宁可多捞"是纸面的，召回率被 `num_candidates` 而不是被阈值悄悄限制 —— 参考稿没提这条，但它正是"速度换召回率"的兑现点 |

🔴 **还有一条要先认的现况**：语料只有 20 条时**阶段一等于空转**（全库都进了候选），两阶段的价值要等 **A2.0** 把可检语料做到 ≥300 条才成立 ⇒ 施工顺序不变（A2.0 先、A2.2 的两阶段才有意义），也别拿"20 条上跑通了"当两阶段有效性的证据。

🔴 **embedding 不换云端**：换模型 = 三张向量索引全量重刷，且新旧向量不可混检。
**接入形态**：端点 `POST https://api.stepfun.com/v1/responses`、模型名 `step-3.5-flash` 进 `app/config.py`；**密钥不写进任何仓库文件**（§8 末条），只入 Nacos —— 但这是**新的一组 dataId**，触 D22 授权范围（现 8 组），**动手前要点名问**。
**四格未实测，全进 A1 探针（不许照文档假设写码）**：① `/v1/responses` 的请求/响应形状与 `usage` 是否含 thinking 内部迭代；② StepFun **有无原生 rerank 端点** —— 若有，L2 直接用它、listwise 那套整段省掉；③ 并发上限与 429 的实际响应形状；④ 单价（🔴 本机历史实测同类模型一句问答 ¥0.12–0.27、且 thinking 计入 completion ⇒ **跑之前先报单价再问**，不擅自烧）。
🔴 **key 已在对话里明文出现过一次** ⇒ 按 `user-security-baseline` 口径**视同泄露**，接入前先作废重发，不做"清历史"。

### ④ D 定稿 —— 归一在热路径，LLM 改写移出

- 热路径做**规则化归一**：价格表达式（`500 以内` / `≤500` / `三百`）→ 结构化 filter、类目词表映射、全半角与停用词归一。**零 LLM 调用**。
- 🔴 缓存键从 `sha1(原始 query)` 改成 **`sha1(归一后 query)`** —— 不改这条，归一白做（同一意图不同措辞打不中缓存，而改写又不在热路径）。
- LLM `rewrite_query()` **从 A2 移出**，只在 A4 购物助手的长对话轮里跑（那一轮本就要过一次 LLM，复用 State，不额外加调用）。
- v1 稿 `app/chains/rag.py` 的 `rewrite_query()` 那句按此改读。

### ⑤ 六条判据（A2 收口用，全部标"未实测"直到跑出读数）

1. **链路通**：单条 Langfuse trace 五段 span 齐全（normalize → BM25 → kNN → RRF → rerank），🔴 **且搜索热路径零 generation span**（这条同时是 D 的证据）。
2. **排序确定**：同 query 连打两次，top-20 `skuId` 序列**逐位相同**；RRF 常数 `k` 从配置读并打日志。
3. **三张面各自召得回**：`aiSearch` 加 `corpus=product|faq|comment` 参数，各返回 ≥1 条 —— **只证链路，不证质量**。
4. **增量 ≤1 分钟**：三条写路径各测一次（商品改 `publish_status`、`cms_help` 新建、`pms_comment` 走现有 portal API）。
5. **降级**：分别断本地 Ollama / 断云端 ⇒ 回落 BM25 + `X-AI-Fallback: true` + **HTTP 200**；🔴 云端那格**必须测 429**（并发闸真触发），不是只测超时。
   🔴 **2026-09-29 21:4x 用户批复（D73）：「云端 429」这一格从本条移出，改归 `aiInsight`（⑤-6/FA3）** ——
   检索热路径零 generation（§6.5 ④），`/retrieval/search` 不发云端请求，这一格在 A2 里**没有承载体**。
   ⛔ 本条**其余部分照旧有效**：降级半边已有九格真读数（`docs/api/search.md` §8.2，含 kill 掉 mall-ai 与起回后的恢复对照）。
6. **证据不足不编**：top-1 分数低于阈值或命中 0 条 ⇒ `aiInsight` 输出固定话术、**不生成推荐理由**。（v1 稿完全没有这条，是本轮补的。）
7. **召回侧的"宁多不漏"要能被证伪**（🆕 随 ③-b 补）：两半，都是结构不变量而不是"看起来对"——
   ① **单调性**：同一 query 在 `num_candidates=50` 与 `=500` 各跑一次，kNN 命中集**允许变多、不许变少**（少了说明余量没生效或被截断）；
   ② **两路必须真的不同路**：造一条**只有语义能命中**的 query（选一个标题里没有该词、但类目/属性语义相近的商品，例：标题无「跑步」的防水耳机），断它在 kNN 命中 **且** 在 BM25 单路 0 命中 —— 两路结果集若逐位相同，则 kNN 那一路等于没接，**RRF 融合是假的**（🔴 阳性对照，别用"跑通了"当证据）。

### ⑥ 本轮批复夹带出来的三处连带改动（不是背景说明，同批落）

1. 🔴 **「零计费」口径作废**：§6 末行与 `Plan-humun.md` §15 那句「本机全走 Ollama，无外部 API 依赖 ⇒ **不做按 Agent 分账**（没有对账对象）」被"接入云端"直接推翻 —— **现在有对账对象了** ⇒ 按能力/按 Agent 的成本分账从"否决"升为 **M7 验收项**。
2. **D23 状态翻面**：它的前提是「rerank 缺模型 ⇒ 交付 RRF + 默认恒等实现」。缺模型这一条现在有两条解（本地 cross-encoder / 云端 listwise），**恒等实现不再是终态**；D48 记此变更，D23 原文不删（它是当时的真实读数）。
3. ~~**FAQ 内容生产是档 A 欠账**（只有你能定）~~ 🔴 **09-24 04:4x 本条整条作废（旧稿原文附后，一字未删）**：**12 条文案已在 09-23 18:4x 回收并按 §7 判决放行主体** ⇒ 内容生产这件事**不再卡在你手上**，本项已从 `plan/05` 档 A 出账。🔴 **A2.0 的欠账口径随之改写 = 「语料已到手，缺落库工装」**：① 规格文件 §7「落库前必改清单」6 条落完；② 新文件 `document/sql/upgrade-cms-help.sql`（只有 INSERT、零 DDL）；③ `MallMysqlContainer:29`／`AdminItMiddleware:53`／`SearchItMiddleware:46`／`ContainerSmokeIT:105` **四份**独立清单各点名一行（🔴 旧稿写「三处」已被 §7 现证推翻）；④ admin 侧 `CmsHelpController`/`CmsHelpService`（现零）+ 后台页；⑤ 切块 + embed + upsert。｜旧稿：3. **FAQ 内容生产是档 A 欠账**（只有你能定）：`cms_help` 表和字段都能用，但**政策/售后文案谁来写、写几条**不是代码问题 —— 已登记 §5 档 A。后台 CRUD + seed 数据**属"只缺我方实现"**，排进 A2.0，不占你的口径。

---

## 6.6 M4 前置底账（2026-09-28 现查 · 量这五条时门仍是 `false`；🔴 **同日晚 20:1x 门已开，见 §6.8**，五条读数照旧有效）

> 三条裁定已进 `docs/decisions.md` **D68**：落点＝本仓 `mall-ai/`（不进根 pom 的 modules）、**Langfuse 排到最后**、`done.traceId` 临时由服务端自生成（字段不动）。本节是**读数底账**，不是新决策。

### 6.6.1 现状五条（全部一手，2026-09-28 量）

| # | 查什么 | 现证读数 | 一开工意味着 |
|---|---|---|---|
| 1 | Java 侧换票端点（§6 冻结契约第一行） | `grep -rn "member/ai/ticket\|AiTicket" --include=*.java mall-portal/src/main` = **0 命中** | 批66 要在 `mall-portal` 新写 `POST /member/ai/ticket`（带登录态、`expiresIn:300`、服务端权威 `sessionId`、票只存内存） |
| 2 | 网关 AI 路由 | `mall-gateway/src/main/resources/application.yml` 里无任何 `ai` 路由；白名单（`:62-93`）**不含** `/mall-ai/**` | 批66 加静态 `uri: http://127.0.0.1:8000` + `Path=/mall-ai/**` + `StripPrefix=1`（B-F4）；✅ **批66 已取读数**：只带 `X-AI-Ticket` 经网关 = **放行**（答话方是 mall-ai 不是网关）⇒ 双头同发里**承重头是 `X-AI-Ticket`**（§8.1 [待验 4] 结案；读数落 `docs/api/ai.md` §4） |
| 3 | Nacos 配置位 | `mall-ai-dev.yaml` 与 `mall-ai.yaml` 都只回 **22 字节**（v1 API 的 not-exist 形状）| 批66 建 dataId 放三键（base_url / 模型名 / 密钥）——D50 免请示，但**密钥值要用户给**，我方不生成也不猜 |
| 4 | 记忆红线的表 | 云机 dev 库 `information_schema.tables` 数 `ums_member_ai_preference` = **0**；库内名字含 ai 的表只有 `pms_es_sync_fail_log`；`document/sql` 里没有定义它的脚本 | 🔴 **新 DDL** ⇒ 立 **T-53**（`plan/05` 档 A）：我方只出预检/建表/验证/回滚的纸面包，执行权在用户/DBA。没这张表 D43 那条红线落不了 |
| 5 | RAG 的语料位 | `GET localhost:9200/_cat/indices` = 只有 **pms（110 docs）** | A2.0 那件欠账（FAQ 落库工装 + admin 页 + 切块 embed）仍是**零**，且它依赖的第 4 格 CMS 表结构要不要动，等批68 现场定（🔴 不许借 RAG 塞 DDL） |

### 6.6.2 A1 探针：七道里六道能跑，第七道按 D68 推迟

- 执行体就位：`Python 3.13.15`（`E:\python3.13`）、`pip 26.2.1`；两条源直测都通 —— `pypi.org/simple/langgraph/` 与清华源都 **http=200** ⇒ "装不上包"不是借口。
- 可跑六道：① checkpoint-sqlite 3.1.1 × LangGraph 1.2.x 兼容性；② OpenAI SDK × langchain-openai 1.5.1；④ `/v1/responses` 请求/响应形状与 `usage` 是否含 thinking 内部迭代；⑤ StepFun 有无原生流式（SSE 帧形态）；⑥ `req.on(close)` vs `res.on(close)`（B-F8，实测过只有后者触发，要在真 FastAPI 上复量一次）+ 卡片绝对地址那条（B-F3）。
- 🟡 **推迟一道**：③ Langfuse 4.15.4 的 `@observe` 导入路径 —— 按 D68 进**批69**（最后）。⇒ 前期出问题时只有日志 + 自生成 traceId 可追，这条要写进每一批的三分法，别当成"探针全过了"。

### 6.6.3 开工顺序（等用户下令，四批，卡已挂在 `plan/08`）

| 批 | 内容 | 判据上限 | 为什么这个次序 |
|---|---|---|---|
| **批66** | mall-ai 骨架（FastAPI + `/chat/stream` 的 SSE 帧 + 双头鉴权）+ `mall-portal` 换票端点 + 网关静态路由 + `mall-ai-dev.yaml` dataId | ≤**7** 条（H5 端到端四条 W1~W4 从 mock 换成真服务 + 三条后端判据） | 先打通**最小通路**：没服务本体时 A2.0 的 embed 没处接，W1~W4 也一直在拿 mock 交差 |
| **批67** | **T-53 纸面 DDL 包**（`ums_member_ai_preference` 建表 + 预检 + 回滚 + 会员自助清除的验收形状）＋ 记忆红线两条读数（画像不入 checkpoint、Redis 只当可丢缓存）| ≤**5** 条，全纸面 | D43 的红线没表就落不了；但**我方一条 SQL 都不执行**（§2），出包即交 |
| **批68** | RAG：A2.0 落库工装（`document/sql/upgrade-cms-help.sql` + 四份 IT 夹具清单各加一行 + admin 侧 `CmsHelpController/Service` + 后台页 + 切块 embed）+ 六条 RAG 判据 | ≤**8** 条 | 语料表与 embed 通道要在服务能跑之后接，且这一步会真花钱（embedding 调用） |
| **批69** | 🟡 **Langfuse 与全链路复测（最后，用户明令）**：启动 `E:\langfuse` 那六枚**别人的容器前先要一句授权**；接 `@observe`、把自生成 traceId 换成关联键、重跑探针③ | ≤**6** 条 | 用户原话「等所有服务和功能都完成再测试」 |

⚠️ 两条硬约束照旧：M4 任一批都要 **E 档独占**（现可用内存 5.13 G 的实测口径，ES/mongo/search/JVM/AI 服务不能和别的事并批）；模型调用花真钱且要**总量闸**（发数上限 + 单发 max_token + 每发后再判，记忆里那条 76 字输入烧出 ¥1.73 的教训）。

---

## 6.7 M4 全线单位总账（🔴 2026-09-28 20:1x 用户令「把 M4 部分的所有相关内容抽取出来，继续开发」⇒ 本节是**唯一一张 M4 台账**）

> 为什么要有本节：抽取之前，M4 的**门禁与红线**在 §6、**RAG**在 §6.5、**底账与开工顺序**在 §6.6、**四张卡**在 `plan/08`、**单位级规格**（A1~A6.2/M7 的人日/落点/判据、FA0~FA5 现状）**只在归档 v1 稿与 `Plan-humun.md` §12~§14**（`plan/06:15` 明文「不重抄」）。结果是**批66~69 四张卡只覆盖了 13 个单位里的 3 个**，其余 9 项没有任何批次归属 ⇒ 按 `plan/08` 那条「并入即改卡，否则视为未立项」的规矩，它们**处在会静默掉出范围的位置**。本节把这些单位逐个登记，每个都挂上归属批或「待立项」，并写明卡在哪。

| 单位 | 装什么（一句话，规格指回原处） | 人日 | 归属批 | 判据上限 | 现状（抽取时现证 / 引 §6.6） | 卡在哪 |
|---|---|---|---|---|---|---|
| **A1 最小通路** | mall-ai 骨架、SSE 四类帧、`mall-portal` 换票、网关静态路由、Nacos `mall-ai-dev.yaml` 三键 | 3 天里的一小半 | **批66**（卡已挂） | ≤7 | 🔴 **2026-10-01 批90 复核：原写「零落地」是陈账** —— 批66 早已交付（`mall-ai/app/main.py`、`app/frames.py` 在盘；网关 `application.yml:55` 有 `mall-ai` 路由）。**（原文存档）** ~~零落地（§6.6.1 五条）~~ | 🔴 密钥值只能用户给，我方不生成不猜 |
| **A1 剩余能力** | 16 项里剩下那批：redact、prompt boundary、java_client、tool registry、permission check、fallback、requestId 与 traceId、Pydantic schemas、Agent 交接契约、会员画像只读、checkpoint | 约 2 | 🆕 **批70** | ≤8 | ✅ **批70 已交（2026-09-29 终态，`b086bc3` + 剩余半边）**：security 四件 + `state.py`/`checkpoint.py` + `java_client.py`（5 只读口；ES 口 **0 基换算已修**）+ 观测降级（scope 不足⇒403/40301、**Java 通道断⇒200+fallback**）；判据 **①②③④⑤⑥⑦⑧ 全 ✅**（pytest 19→**49**、变异各有牙、探针④ 读数、五口真调、降级改前/改后两读数；门禁零 Java 改动仍引 205） | 🔴 剩一件刻意不做：**自签票接进票链**（要 portal 同步改成签 JWT，跨服务另立一步）；两处卡口径按现证更正（原文不动）：5 口**跨两台服务**、判据⑥ 与 D43 冲突 ⇒ 改读「mall-ai 下游不可用 ⇒ 对外 200 + fallback」（已落码 + 真调）。⚠️ 顺带登记的跨仓缺陷：**H5 关键词搜索第一页会被 T-29 守卫拒**（ES 0 基 vs 守卫要 1 起；修法要两端同批），取证见 `logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md` |
| **§3.4 记忆接缝** | 唯一新增表 `ums_member_ai_preference` + 双要素鉴权 + 会员自助清除 | 1 | **批67** 出纸面包；落码在批74 | ≤5 全纸面 | 🔴 dev 库该表数到 0，`document/sql` 无脚本 | DDL 执行权在用户/DBA |
| **A2.0 语料工装** | `upgrade-cms-help.sql`（只 INSERT）+ admin `CmsHelp*` 与后台页 + 四份 IT 夹具各点名一行 + 切块 embed | 1.5 | **批68**（卡已挂） | ≤8 | 🔴 **批68 后端半边已交（2026-09-29）**：SQL（5 分类+16 条 FAQ，纯 INSERT 零 DDL）+ 四份夹具点名 + `ContainerSmokeIT` FAQ 装载断言（4/4 + 变异红）+ admin `CmsHelpController/Service` 六端点。🟡 剩 后台页（跨仓）、embed | 🔴 两处卡口径更正（原文不动）：① 「12 条文案在规格文件里」**不成立** ⇒ 语料由批68 据 §1 事实表生成 16 条、**待业务复核**；② 原回收件不在盘（见批68 日志 §2）。🟡 **embed 前移为批71 前置**（依赖 A2.1 才建的向量索引/mapping）；后台页留批68 剩余半边 |
| **A2.1 检索链路 + A2.3 归一** | ES `ai_product_vector`、BM25 与 kNN 各 top-50、客户端 RRF、`num_candidates ≥ 10 × top-k`、规则化归一与 `sha1(归一后 query)` 缓存键 | 2.0 | 🆕 **批71** | ≤8 | ✅ **已交付**（批90 复核：三段产物都在盘 —— `app/retrieval/service.py` / `es_hybrid.py` / `comment_face.py`；原写的「🟡 部分落地」是**第二段当时的快照**）：归一层 + `sha1(归一后 query)` 缓存键 + 客户端 RRF + TTL 缓存已落码，离线判据 30 条 + 变异 5 发各有牙（pytest 49→**79**）；索引/embed/双路真请求/`/aiSearch` 仍未落，ES 侧仍只有 `pms`（110 docs） | ✅ 探针⑤ 已结案：`int8_hnsw` 可用、服务端无 `retriever` 键 ⇒ 融合唯一路线 = 客户端；剩余卡点 = 本机有无 bge-m3（未查）+ 四条要起服务/花钱的判据 |
| **A2.2 rerank 两层** | L1 本地 cross-encoder 进热路径；L2 云端 listwise 只给 A4 最终推荐与 A5 摘要；429 熔断回落 L1 | 1.5 | 🆕 **批72** | ≤7 | ✅ **L1 已落并实测（09-30 01:2x）**：模型已拉（`rerank_server/models/`，gitignored）+ sidecar + 热路径接线（回落/熔断/`scoreKind`）；探针⑤=**StepFun 无原生 rerank**（L2 不变）、探针⑦=三件同驻 fp16 **8.03 GiB vs 可用 6.01** ⇒ **放不下**（真同驻未做，标算术）；CPU：N=20 3.5 s / N=100 17.5 s ⇒ 候选池默认 **20**。✅ **L2 已落并实测（09-30 02:0x；消费方 A4 已在批74 建好）**：`app/retrieval/rerank_l2.py`（五道闸 = 并发在途 ≤5 **超了不发请求** / 日发数 / 日 token / 单发 `max_tokens` / 单次等待；熔断四口径与 L1 同形；**复用 `app.state.llm` 那一枚客户端**）+ A4 接线（`shopping_guide.recommend(l2=...)`，**全仓唯一调用点**，机器可验）；真云端 **13 发**：一发生效改序（`ids` 由 `[101,102,103]` 变 `[101,103,102]`、579 tokens）、**12 并发拿到 7 发真 `http-429`**；`/retrieval/search` 真发一发两侧读数证**不在热路径**；回落 = `HTTP 200 + X-AI-Fallback: true`。🟡 只剩 A5 那个调用点（它的「摘要」片还没建 ⇒ 今天无处可接）；🔴 **批72-补（2026-10-01）：L1 的 CPU 延迟那条已结** —— int8 持久化权重动态量化（**零新依赖**，torch 自带 API），真 HTTP A/B **3598 → 1738 ms（2.07×）**，`MALL_RERANK_QUANTIZE` **缺省 int8**（`none` = 旧 fp32 档）；🔴 **代价**：top-1 与 top-5 集合不变、但**近分项内部会换位**（Spearman 0.976 / 最大位移 3 / 分差 ≤0.061）；⚠️ 1.7 s **仍未达"快"**，下一杠杆 ONNX Runtime（另立一步）。取证 `logs/2026-10-01-批72补-L1精排int8量化.md`、契约 `docs/api/ai.md` §14 | 探针⑦ 三模型同驻峰值要过；L2 花真钱 |
| **A3 智能客服** | `intent_classifier` 作顶层图入口（客服内部不再二次分类）+ 4 子节点 + 订单工具；🔴 政策类问题**必须**走 `corpus=faq` 拿 `cms_help` 原文 | 3 | 🆕 **批73** | ≤7 | ✅ **已落并实测（09-30 02:2x）**：规则分类器（全仓唯一 `classify`，机器可验）→ 条件路由 → 4 子节点 → `generate_final_reply`；**并补上 Java 侧缺失的只读订单口**（`java_client` 原本没有订单口 ⇒ 新增 `listForMember` + `AiOrderView` 最小投影 + `GET /internal/order/query`）。真读数：①「我的订单怎么还没到？」回**真单号与真状态**；② 同 session 第二轮靠 `thread_id` 取到上一单；③ 政策命中答**库里那行原文**（`policy-verbatim`）；④ 库外 ⇒ `policy-not-found` + 固定话术 + **零 LLM**。🟡 判据③ 的 kill-mall-ai 属网关/H5 面、判据④ 票 TTL 300 s 未动 | 政策语料得批68 先落库，否则那格只能回「没找到」（这是设计内行为，不是缺陷） |
| **A4 购物助手** | 偏好抽取 → 完备性判断 → `interrupt` 追问（retry<5）→ 复用 A2 推荐 → 跨会话读偏好 | 3 | 🆕 **批74** | ≤8 | ✅ **已落并实测（09-30 03:1x）**：`shop` 子节点（抽槽位 → 追问 ≤5 → 召回 → 按预算出卡片）+ `PreferenceStore`（超时即降级）；端到端七格真读数（① 追问闭环且卡片价全 ≤500｜②「太贵了」中位价 2699→649、库里只动 budget｜③ 新 session 不问预算｜④ 别人票读不到｜⑤ 清除后又追问｜⑦ 哨兵在**真 checkpoint 库** 0 命中）。🔴 `sink` 那处设计就是为「画像不入快照」造的（载荷走运行期 configurable）。🟡 批72 的 L2 未带上；判据⑥ 只有单测级 | 🔴 「跨会话不追问预算」与「画像不入快照」两条要那张表**真被执行**；没执行只能标 🟡，⛔ 不许拿 Redis 顶替真相 |
| **A5 评价智能分析** | 提交 → MQ → Python 分析 → 回写 `ai_*` 列；商品维度 pros/cons 走聚合 | 2 | 🔴 **2026-09-29 22:5x 升档：卡已挂 `plan/08` 批75**（原「待立项（暂定批75）」作废；同批动过就必须升） | ≤7 | 🟠 **mall-ai 分析口已落并实测**（`POST /analysis/comment`：401 阳性对照 + 真分析一条活库评价 6.0s/750 tokens，aspects 全在白名单、keywords 逐字在原文；pytest 152→166）；✅ **Java 侧也落了（09-29 23:3x）**：afterCommit 触发 + 手写 DAO 回写六列 + 按商品重算聚合；真读数：提交 0.12s 不被拖住、40.2s 写齐、聚合采样数恰为 2；🔴 **触发源按 D53/D54 走 afterCommit + 异步 HTTP，不是卡面的 MQ**（已登记待拍）；✅ **判据④ 活体读数已补**（09-29 23:5x 第三片：`POST /internal/comment/{id}/reanalyze` 连调两次 ⇒ 聚合逐格不变、与独立重算一致；`GET /comment/ai-aspect` 读口一并交）；🟡 仅剩**聚合并发边界**（要按 `product_id` 串行化，属设计取舍）；🆕 **FA4 的跨仓前置已立项 = 批76a**（评价列表带出这六列 + admin 侧带登录态的异步重分析代理，两件都在 mall-dev 侧） | 回写是手写 DAO（MBG 没有那六列）；aspect 白名单与 `ai_quality` 语义代定待复核 |：`pms_comment` 原 17 列、**没有任何 `ai_*` 列** ⇒ 17:4x 按 D71 增六列落地（T-54）+ 聚合表 T-55 已建，形态**代定待认可** | 聚合表 `pms_comment_ai_aspect` = **第四件新 DDL** |
| **A6.1 Text-to-SQL 与风控** | LLM 只产结构化查询对象，Java 侧四道结构闸门（`v_ai_*` 白名单、只读账号、LIMIT 200 + 5s、脱敏黑名单）；秒杀拦截在本地规则引擎 | 3 | ✅ **批76**（2026-09-30 交付；原写「待立项」是陈账） | ≤8 | 🔴 **2026-10-01 批90 复核：「待立项」不成立** —— 批76 三片 + 判据⑤⑦⑧ 共 **6 个提交**现证（`12ba351` 四道闸门 / `d538d56` 风控引擎 / `d8ec432` text2sql / `8a665d6` 判据⑤ / `7ce5063` 判据⑦ / `4d04550` 判据⑧；卡见 `plan/08` 卡·批76、日志 `logs/2026-09-30-批76-A6.1四道闸门与本地风控-一条判据留待.md`）。🔴 **2026-10-01 批102 更新**：**判据④ 的「limit=200 放行」已量到（✅ IT 层）** —— 夹具在容器里自建只读账号（`AiQueryGateAuditIT`），同时把**判据⑤ 缺的「放行 ⇒ 不增行」阳性对照**也补上了；变异（`limit > MAX_LIMIT` 改 `>=`）恰好红新用例。🔴 **2026-10-01 批103 更新：判据④ 的两格**都量到了** —— 「`limit=200` 放行」（批102）＋「**5s 超时**」（批103：把白名单那片视图**临时**换成 `SELECT BENCHMARK(3e8, MD5('x'))` ⇒ 5s 被 `setQueryTimeout(5)` 掐断 ⇒ `rejectedGate=3` + reason 含「超时」+ 留痕 +1；视图在 `finally` 逐字还原，⛔ 还原要带 `OR REPLACE`）。🟡 **A6.1 只剩最后一件**：**端到端**（自然语言→对象→过闸→回行集）—— 要**产品面的只读账号**（真实环境配置，归用户/DBA）。**（原文存档）** 🟠 09-29 17:4x 已落地：`ums_risk_event`（T-56）+ `v_ai_product_overview`/`v_ai_comment_aspect`（T-57 最小两片，脱敏黑名单命中 0）⇒ 闸门第 1 道有白名单可指了，但**只两片**，A6.1 立项要自己扩 | **第五、六件 DDL** + 「P99 增耗 <5ms」要压测基线（云机不出性能读数，得本机跑） |
| **A6.2 营销建议**（原写「营销 Agent」，按评审改名） | AI 建议 → **运营确认** → 现有营销逻辑；本仓标着「可裁剪项」 | 1.5 | 🔴 **形态已裁（2026-09-30 22:2x 用户令「做，走唯一对话入口」）⇒ 立项为批77**，卡在 `plan/08` | ≤5 | 🟠 **片1 已交**：`app/chains/marketing.py`（**归 `chains/` 不归 `agents/`** —— 无多轮状态）+ `cs.py` 的 `marketing` 意图/节点 + `SCOPE_OPERATIONS = "ai:operations"`；pytest 264→**286**，权限门有变异 | 🔴 **跨服务前置（① 的硬前置，归用户裁）**：运营拿不到带 `ai:operations` 的票 —— `X-AI-Ticket` 只由会员登录态签发、运营是 `ums_admin`；两条路见 `plan/08` 批77 卡。🔴 **2026-10-02 更正（原句照留，读时以本句为准）**：该前置**已由用户 09-30 22:2x 裁 (a2)**（签票端唯一、mall-admin 只做「后台登录态 + `ai:operations` 门 → 转调」）并**全片交完**（换票口 77-3 / 落库口 77-4 / 真 HTTP 端到端 77-7 / 纸面件 77-8 / 后台页 77-9；`plan/08` 末尾「A6.2 全片交完」段）⇒ 剩的**不是口径也不是代码**：**菜单行 + 折扣 DDL 两件 DBA 纸面**（`docs/backend/ai-marketing-admin-menu-change-order.md`、`docs/backend/ai-marketing-discount-change-order.md`），以及 admin 仓 `el-alert` 收档（要用才做） |
| **M7 评估与 CI** | Contract Test + Golden Set + LLM-as-Judge + 回归 + 按能力/按 Agent 成本分账与告警 | 2 | 🟠 **已立卡＝批80**（2026-10-01 复核更正：原写「待立项（暂定批78）/零落地」是陈账） | ≤8 | 🔴 **2026-10-01 批100 复核更正**：**M7 的「不花钱那半」已交付** —— 卡见 `plan/08` 卡·批80（成本分账 `app/cost_ledger.py` + 告警阈值可选键 / 契约测试 / **golden set** `mall-ai/evals/golden_set.json` + `tests/test_golden_set.py` + `tests/test_cost_ledger.py`，批80 系列日志见 `logs/2026-10-01-批80-*`）。**只剩「花钱那半」＝ LLM-as-Judge nightly**：`plan/08` 卡·批80 §4 明写「**不在本卡**，要你定预算与跑法（每晚几发 / 多少钱一天上限 / 超了怎么办）」。**（原文存照）** ~~⬜ 待立项（暂定批78）｜零落地｜nightly 真模型＝**持续花钱**，预算与跑法要你定（D48 之后成本分账已从"否决"升为验收项） |
| **FA0 / FA1** | 契约冻结 + 探针 + mock 脚手架 + 对话页最小闭环 | 2.5 | — | — | ✅ 已实测（H5 半，`ai-sse-check.mjs` 6/6 与 `ai-stream-probe.mjs` 15/15） | 网关那半格 `blocked-by-A1` ⇒ **批66 结案** |
| **FA2** | 卡片载荷、追问回显、降级标识、多轮恢复 | 1.5 | **批66**（W1~W4 从 mock 换真服务） | — | 🟡 已落码、四条判据从没点过 | 无 |
| **FA3** | 搜索面 `aiSearch` + `aiInsight` + 回退提示 | 0.5 | 🔴 **2026-09-29 21:5x 升档：卡已挂 `plan/08`**（原「待立项」作废，同批动过就必须升，见下方那条防静默掉出的规矩） | ≤7 | 🟠 **后端半边已交**：mall-ai `POST /retrieval/insight` + `app/insight.py`，pytest 125→139、六发变异逐发有牙、真云端一发 usage=365、真 HTTP 429 ⇒ 200+`X-AI-Fallback`；🟡 **前端半边未做**（搜索页 `.ai-insight` + 降级标识 + 像素/DOM 读数）；🔴 **判据⑤-6 的「分数阈值」无承载体**（RRF 分不是相似度）⇒ 🔴 **09-30 D75 裁丙：不做阈值，改判「命中 0 条或词面重叠证据不足 ⇒ 不编」** | 前端半边要 `mall-app-web` 起 dev:h5；「真压限流拿真 429」要你点头（≈¥1 且打第三方限流器） |
| **FA4** | B 端三面板：新建页 ×3 + 隐藏路由 ×3 + 入口挂载（含 SQL 拒绝态与审计留痕展示） | **2.5**（原估 1.5 作废） | ⬜ 待立项，随 A6.1 | — | 🔴 **2026-09-30 D74 裁 B 档**：本轮只做**评价 AI 分析面板**（数据源 = 批75 已交并实测的两条读口 `GET /comment/ai-aspect` + `POST /internal/comment/{id}/reanalyze`），**SQL 拒绝态 / 审计留痕两面板随批76**（A6.1 端点未建，现在建只能建空壳）。⚠️ 原「`mall-admin-web/src/views` 无 ai 目录」是**过期读数**——admin 仓批㊲（其 `9649743` 记档）已交帮助中心后台页，`src/views/ai/help/index.vue` 现证在盘（本轮现查）。执行单位在 admin 仓 `plan/phases/P5-cross-repo-ai-pages.md`，颜色与入口落点以**该仓契约为准**（本文件 §6 那句「锁 Element 默认蓝 `#409eff`」已被 admin 仓 D1 作废，不在本仓执行）；🆕 **2026-09-30 批76a 立项**：本轮先把**两处跨仓前置**落在 mall-dev（评价列表带 `ai_*` 六列 + admin 侧带登录态的异步重分析代理），面板本身仍归 admin 仓 P5 | FA0 待验第 5 格（有没有 `views/home/index.vue`）没跑；**admin 仓 P5 卡 §5 的熔断理由①「A5 未立项」已不成立**（A5 已立项并交付），本轮按 D74 重画 |
| **FA5** | 「按你确认过的偏好」说明条 + 会员自助清除入口 | 0.3 | ✅ **后端已交（批74）**：`GET /member/ai/preference`（读）+ `POST /member/ai/preference/clear`（软删）；卡片/追问帧里的 `preferenceHint` 由**服务端**给。🟡 前端两档页面仍在前端仓 | — | 🟡 前端未动 |

- 🔴 **2026-10-02 批107：M7 的 nightly 框架已落** —— `mall-ai/jobs/nightly_eval.py`（预算闸 + 四轴 LLM-as-Judge + 成本报告 + 真模型入口）+ `mall-ai/evals/nightly_smoke.json` 8 条；14 条离线判据、`pytest 358→372`、变异有牙。⇒ 表里 M7 行「只剩花钱那半」现在**只剩开窗跑真模型那一轮**（用户已给预算口径：每晚 1 轮 / 日上限＝1 轮 / 超限即停+告警）。
 ✅ **2026-10-02 批111：真模型那一轮已跑**（mean 4.34 过）；两条待接：~~nightly 未进 app 成本账~~（✅ **批112 已接**：出答案那发记该条能力、裁判那发记**单独一档 `judge`**；pytest 372→376、变异恰好红 2）、~~smoke 只覆盖 3 类能力~~（✅ **批113 已接**：新建 `evals/nightly_structured.json` + `run_structured` **三段机器判据** —— `text2sql`/`comment_analysis`/`rerank_l2` **逐条走产品链**（planner/analyzer/listwise reranker），schema/排序逐条硬判；pytest 376→384、两发变异各有牙）。
- 🔴 **2026-10-02 批121：自然语言段也接了产品图** —— `natural_answerers`：chat → **对话图**（`build_graph` + 文本面投影）、insight → **产品检索 + `InsightWriter`**、marketing → **A6.2 `MarketingPlanner`**；`main()` 改走产品 `lifespan`（⛔ 不再自建裸模型入口），新增 `--member-id`；语料 `nightly_smoke.json` v2 按产品能力塑形；pytest **399→407**、变异三发 3/2/1 红。⇒ M7 只剩**开窗真跑**（要 **Java 栈 + ES + ollama** 且会花真钱，等用户点）。取证 `logs/2026-10-02-批121-M7自然语言段接产品图.md`。
- **合计口径**：A 系列 25 人日（A2 已由 3 拆成四件 5）+ §3.4 接缝 1 + FA 7.3 ⇒ 计划 **33~39 人日（含预留）**。抽取轮不改这个数，只是把它落到「哪一批做哪一块」。
- ⚠️ **`plan3_entry` 已于本轮翻成 `true`**（见 §6.8 与 `docs/decisions.md` **D69**）⇒ 本节起，「未开工」不再由门解释，只由「待立项」与「卡在哪」解释。
- 🔴 **一条防静默掉出的规矩（批16 那笔账换来的）**
† **批164 复核（2026-10-05）—— 上面这张表有三行是陈的，本表是「唯一一张 M4 台账」所以必须就地标出来**（表格正文按 §2 不动，用注记更正）：
- **A2.1 / A2.2 / A5 / A6.1 / M7 那几行的「部分落地」口径**：`plan/08` 卡区 22 条余量标记逐条复证后，A2.1 的 ES mapping+建索引+`embedding_job.py`+BM25/kNN+`/aiSearch`+失败回退**五格全交**（`es_hybrid.py:15-35,59-70`、`jobs/embedding_job.py:32-38`、`AiSearchController.java:44` + `AiSearchService.java:250`）；A2.2 的 **L2 云端 listwise 整段也全交**（`rerank_l2.py:56,97,119,130,172`，并发闸 = in-flight 计数不是 Semaphore，接线只给 A4：`main.py:198`→`cs.py:286`→`shopping_guide.py:138-145`，真 429 见 `logs/2026-09-30-批72-L2云端listwise精排.md:60-67`）。
- **FA4 行「⬜ 待立项，随 A6.1」❌ 作废**：D74 已裁 **B 档 = 只做评价分析面板**，而后端两格都在盘（`AdminCommentController.java:60` 的 `GET /comment/ai-aspect` + `:81` 的 `POST /comment/{id}/ai-reanalyze` 代理，Feign `PortalCommentAiClient.java:34`）⇒ **剩的不是立项而是 admin 仓的形状**（跨仓，该仓 `plan/status.md` 是自己的真值）。
- **FA2 行「🟡 已落码、四条判据从没点过」应改判 ⚪**：H5（`mall-app-web`）已**裁出范围**（不是暂缓，AGENTS §2 / `plan/09` §2.2 第 9 行）⇒ 不排判据、不起微信 IDE，这条不该再以 🟡 挂着。
- 🔴 **本轮新暴露的两条真空**（都卡在授权不在工装）：① **AI 评论分析无失败账**（`git grep -i "ai_analyze_fail|analyze_fail|comment_ai_fail"` = 0 命中，失败只 log+metric：`CommentAiService.java:53,209`）⇒ 与 ES 同步链不同形（那条有 `pms_es_sync_fail_log` + 重放），补齐**要建表 = DDL** ⇒ 只能纸面方案 + 回滚，且要不要建归用户；② **自签票接进票链**仍未做（portal 还签不透明票 `AiTicketService.java:70-77`；mall-ai 侧 HS256 已就绪但 `ticket_secret` 默认 `None`、`sign_ticket` 零生产调用方）⇒ 跨服务一步，要口径。
：收口时**必须回本表勾一次归属**——凡本轮动过的单位还写着「待立项」，就要在同批把它升成 `plan/08` 的卡；只改本表不改卡 = 该件没有任何环节会执行 = 视同未立项。

## 6.8 M4 执行顺序、开门登记与外部件（2026-09-28 20:1x）

**开门**：用户本轮原话「**我现在需要要你整理好计划，也就是将M4部分的所有相关内容抽取出来，继续开发**」⇒ 队列 `plan3_entry` 由 `false` 改 `true`（旧值存档不删），`cursor` 指向批66。⚠️ 若这句读重了，撤销代价 = 改回一行。本轮**只做抽取与立项，零代码、零 pip 安装、零服务**。

**执行顺序（ID 不动，位次在这里定）**：批66 → 批67 → 批68 → 批70 → 批71 → 批72 → 批73 → 批74 →（待立项：批75 A5 → 批76 A6.1 → 批77 A6.2 → 批78 M7，FA3 随 71、FA4 随 76）→ **批69 收官**。
🔴 **批69（Langfuse）ID 虽在中间，执行位次钉死在最后**（D68 你原话「等所有服务和功能都完成再测试」）；ID 不改号是因其已被 D68、§6.6.3 与 `plan/08` 引用，改号会造出三处漂移。

**三条硬约束（每张卡都带）**：① **E 档独占一批**，不挂第二件事；② 模型调用批**先装总量闸**再发第一枪；③ **我方零 DDL 执行**——M4 全程要新建的东西里有**六件**落在 DDL 面上（`ums_member_ai_preference`、`pms_comment_ai_aspect`、`v_ai_*` 视图、`ums_risk_event`、`pms_comment` 那六列是否已在、ES 索引 mapping 属服务端配置不算 DDL 但要单独判据），除 ES 索引外全部只出**纸面包 + 回滚**，形状照 `docs/operations/dba-execution-package-T48-T19.md`。

**还缺的外部件（抽取后清点，共六件；🔴 09-30 19:4x 批76 出卡时现查到第 7 件 ⇒ 实为七件）**：

| # | 缺什么 | 挡在哪 | 谁能给 |
|---|---|---|---|
| 1 | ~~StepFun 密钥值~~ ✅ **20:2x 用户当轮直接给了一把新 key**（原话「用我给你的这个 key 和模型」）⇒ 本件**结案**。落脚点：`.qoder-tmp/mall-ai.key`（`.gitignore:18` 已忽略，值不入任何入库文件），归宿：66-4 发进 Nacos `mall-ai-dev.yaml` 后删本地并证其已删 | 批66 的 66-4 与探针 ④⑤ | 已自给；⚠️ 百炼那两把（embedding / rerank）用户同轮终裁「不用考虑」⇒ 不取用，见 §6.8.1 |
| 2 | 六件 DDL 面的执行 | ✅ **已结案（09-29 两轮）**：第一波 T-53 `ums_member_ai_preference`（库内 79→80），第二波 T-54 六列 / T-55 aspect 聚合表 / T-56 `ums_risk_event` / T-57 两片视图（82 基表 + 2 视图）；第六件 ES `ai_product_vector` 按原文**不算 DDL**、仍归批71 本体。全部带预检/验证/注释态回滚 + 两次全库备份；🔴 后四件形态是**代定待认可**（A5/A6.1 未立项到列清单粒度） | ✅ 不再卡（权限按 D71 当次移交，已用完） |
| 3 | `E:\langfuse` 那六枚**别人项目容器**的启动授权 | 批69 整批 | 用户一句「起」 |
| 4 | reranker 模型（`bge-reranker-v2-m3` 本机没有） | 批72 的 L1 | 我方自己拉（hf-mirror 已实测可达）⇒ **不算外部件，登记在此是为了别把它当已有** |
| 5 | 真机或有头面板读数（FA0 待验第 1、5 格） | FA4 入口挂载与 safe-area | 用户在场配合 |
| 6 | 「P99 增耗 <5ms」的压测口径与基线 | A6.1 判据 | ✅ **09-30 19:3x 用户已定**：量**四道闸门的纯开销**（同一查询对象「过 / 不过闸门」的耗时差，⛔ 不含 DB 往返、⛔ 不含 LLM 生成），本机跑（⛔ 云机不出性能读数那条照旧生效） |
| 7 | 🆕 **A6.1 闸门②的「只读账号」**（批76 出卡时现查到的第七件） | A6.1 判据② | 需在云机 dev 库 `CREATE USER` + 对 `v_ai_product_overview`/`v_ai_comment_aspect` 授权 `SELECT`，口令进 Nacos（⛔ 不进仓库）⇒ **我方零执行权，等用户/DBA** |

### 6.8.1 🆕 抽取轮顺手量到的一条实况：本机已有**云端 embedding 与原生 rerank 端点**（影响批72 与探针④⑤）

2026-09-28 21:0x 为核「StepFun key 到底在不在本机」而只读看了 `E:/Codeharness/.env`（**别人项目的配置，我方一字未改、值未进仓未进对话**，下面只落端点与模型名，它们不是凭据）：

| 用途 | 端点（主机 + 路径） | 模型名 | 对 M4 计划的冲击 |
|---|---|---|---|
| LLM | `https://api.stepfun.com/v1` | `step-3.5-flash` | ✅ 与 §6.5 定稿**逐字同一个模型**。key：**用户 20:2x 当轮直接给了一把新的**（不是这台机上 Codeharness 那把）⇒ §6.8 外部件第 1 件当场结案 |
| embedding | 阿里云百炼 workspace `…maas.aliyuncs.com/compatible-mode/v1` | `qwen3.7-text-embedding` | ⚠️ **与 §6.5 那条「embedding 不换云端」相对**（D48 的理由是"换模型＝三张向量索引全量重刷且新旧不可混检"）。⇒ 本行**只登记不采纳**：批71 建索引之前若要用云端 embedding，要你先裁「重刷三张索引」这笔账 |
| rerank | 同主机，`/compatible-api/v1/reranks` | `qwen3.7-text-rerank` | 🔴 **这是 A1 探针清单里第⑤道问的那个东西**（§6.5 ③ 原文：「StepFun 有无原生 rerank 端点 —— 若有，L2 直接用它、listwise 那套整段省掉」）。现在答案是「**别家有现成的**」⇒ 探针⑤ 的问法要改成两条：StepFun 自己有没有 **+** 这条百炼 reranks 端点能不能用（并发、P99、单价）。**若可用，批72 的 L1 本地 cross-encoder 那半件可能被整段替掉**，连带探针⑦ 三模型同驻内存峰值也失去动机 |

⛔ 边界（别把这条实况用过头）：那是**另一个项目的 key 与配额**，M4 要复用必须先经你点头（同 §6.8 第 1 件性质不同——第 1 件是"值已在本机"，这件是"额度与归属都是别人的"）；且本节全部是**配置面读数，不是服务实测**，探针⑤⑥ 该跑还照跑。

🔴 **2026-09-28 20:2x 用户终裁，本节两格当场结案**：原话「**阿里云百炼 workspace 的 key 和端点不用考虑，用我给你的这个 key 和模型**」。⇒
- embedding 行：百炼 `qwen3.7-text-embedding` **不采纳** ⇒ §6.5 那条「embedding 固定本地 bge-m3、换模型＝三张索引全量重刷」的定稿**不变**，本行只留作"曾经有过一条岔路"的记录。
- rerank 行：百炼 `/compatible-api/v1/reranks` **不用** ⇒ 批72 的 L1「本地 cross-encoder `bge-reranker-v2-m3` 进热路径」**照做**，探针⑦ 三模型同驻内存峰值**照测**，不因云端端点存在而豁免。
- 探针⑤ 的问法**收窄回原文那一半**：只问 StepFun 自己有没有原生 rerank 端点（`/compatible-api/v1/reranks` 那类），有则 L2 的 listwise 整段作废；**不再问"别家有没有"**。
- LLM 那把 key：用**用户当轮新给的那一把**（不是 Codeharness 里那把），模型 `step-3.5-flash`、端点 `https://api.stepfun.com/v1`；临时落点在 `.qoder-tmp/mall-ai.key`（`.gitignore:18` 已忽略，值不进任何入库文件），**66-4 发布进 Nacos `mall-ai-dev.yaml` 后当场删本文件并证其已删**。

### 6.8.2 🔴 key 与模型已落定（20:2x 结案，§6.8 外部件第 1 件销账）

| 项 | 值 | 来历与边界 |
|---|---|---|
| LLM key | 用户 2026-09-28 20:2x 当轮直接给的一把（原话「用我给你的这个 key 和模型」） | 🔴 值只落 `.qoder-tmp/mall-ai.key`（`.gitignore:18` 已忽略，`git check-ignore -v` 现证），⛔ 不进任何入库文件、不进提交信息；66-4 发进 Nacos `mall-ai-dev.yaml` 之后**当场删本地那份并证其已删** |
| 端点与模型 | ~~`https://api.stepfun.com/v1`~~ ⇒ 🔴 **`https://api.stepfun.com/step_plan/v1`**（09-29 用户裁定）+ `step-3.5-flash` | 原值 `…/v1` 当时与 §6.5 定稿**逐字相同**；🔴 **2026-09-29 用户三选一裁定选 B**：这把 key 是 **Step Plan 订阅**档 ⇒ 基址改 `https://api.stepfun.com/step_plan/v1`（模型名不变；StepFun 官方 Roo Code 接入指南给 Step Plan 的基址即此）。发布脚本模板 + 仓库副本 + `docs/api/ai.md` 已同步；**生效与读数交验证方 V0**（零花费判别过了才发布 + 重启）。探针④⑤ 的花钱部分照旧**先装总量闸再发第一枪**，且问形状按新基址问 🔴 **09-29 18:5x 现证推翻**：新 key 打在 `step_plan/v1` 上回 **`400 you have no active step plan subscription`**⇒ 裁定 B 的前提（这把是 Step Plan 订阅档）不成立 ⇒ **已回退 `https://api.stepfun.com/v1` 并发进 Nacos**（`POST true` + 18 s 回读 `MATCH=True`、键数 7 不变）；同一把 key 在 `/v1` 上 chat 跑通并拿到内容（`usage` 诊断见 `logs/2026-09-29-模型通路轮-新key验证与step_plan档位被现证推翻.md`）。他若真买 Step Plan，切回代价 = 一次行级 patch。 |
| 百炼那两把 | ❌ 不用（用户同轮明令） | 连带四处口径已在 §6.8.1 钉死：§6.5 embedding 定稿不变 / 批72 L1 本地 cross-encoder 照做 / 探针⑦ 照测 / 探针⑤ 问法收窄 |
| 本机解释器 | `E:\python3.13\python.exe` = **3.13.15**（现证 `python --version`，PATH 首位） | ⚠️ PATH 上另有两个候选（WindowsApps 转发器、`F:\anaconda`）⇒ 批66 建 venv **必须显式写解释器绝对路径**，别用裸 `python`（与"PATH 上的 node 是旧版"同族坑） |

---

## 7. 🔴 AI/RAG 优化战役线（2026-10-09 批251 起 · 用户令「全面优化 + 生产级 + 巨大数据量证明」）

### 7.0 为什么开这条线（一手读数，不是推断）

- **可检语料 20 / 16 / 0**：商品向量 20 条、`cms_help` 16 行、`pms_comment` **0 行**（§6.5① 那张底账，2026-10-09 复读仍同值）。
  🔴 **2026-10-10 批261 现值（云机 dev；两面分开记 —— 这两个单位此前混写过）**：ES 侧 `_cat/indices` = `ai_product_vector` **20** / `ai_faq_vector` **48 个 chunk** / `ai_comment_vector` **4** / `pms` **110**；MySQL 侧只读对账 = `cms_help` **16 行** / `pms_comment` **14 行** / `pms_product` **38 行**。⇒ 「评价 0」这一条**已过期**（14 行），但战役的**评价面语料**那一格照旧没做（§7.2 第 5 条）；`cms_help` 那 16 **行**是真语料、ES 那 48 是它切出来的 **chunk**，⛔ 不是同一件事。
  🔴 **批268 把这一行的单位钉开**（⛔ 不是更正 110，是补口径）：`pms` 有两个条数单位 —— `_cat/indices` 的 `docs.count` = **110**（含 `nested` 子文档 `attrValueList` 的 Lucene 条数，`GET /pms/_mapping` 现证），而 `/pms/_count` = **20** 才是**根文档 = 商品条数**。凡"pms 有多少商品"一律用 `_count`。
- **标注集 5 / 8 / 32**：检索评测 5 条查询（`evals/retrieval_cases.json`）、端到端冒烟 8 条（`evals/nightly_smoke.json`）、意图 golden set 32 条（`evals/golden_set.json`）。
- **指标只有 recall@k 与 MRR**（`evals/retrieval_metrics.py`，批208 交的 55 行），没有 nDCG、没有难度切片、没有延迟与成本口径。
- §6.5② 拍板 B 的原话：语料不到 ≥300 条时质量类指标「测出来的是噪声」；§6.5③ 又写「语料只有 20 条时**阶段一等于空转**」。

⇒ 在这份语料上，`rrf_k` / 精排候选池 / 字段权重 / 价格筛选 这些调参点**改与不改读不出差别**，"优化"只能是信仰。
🔴 **本节就是那条裁决的翻面**（用户 2026-10-09 令「要有巨大的数据量去证明是否进行优化测试」）。
翻面**不动** §6.5 的其余口径：embedding 不换云端（换模型 = 三张索引全量重刷且新旧向量不可混检）、召回侧不设分数下限、`num_candidates ≥ 10 × top_k`。

### 7.1 三格拍板（2026-10-09 22:3x，AskUserQuestion 逐字）

| 格 | 候选 | 用户选定 |
|---|---|---|
| 数据来源 | 隔离基准索引 / **灌进共享 dev 库** / 混合 | 🔴 **灌进共享 dev 库** |
| L2 端到端花费 | **先零成本（维持 8 条）** / 每轮 ≤¥50 / ≤¥200 / 按需报预估 | 🔴 **先零成本，端到端维持 8 条** |
| 语料规模 | **先跑吞吐探针再定** / 1 万 / 10 万 | 🔴 **先跑吞吐探针再定** |

⇒ 整条战役的"证明"全部落在 **L0 离线 + L1 检索指标**（两层都是零 LLM 花费），端到端不加量。

### 7.2 灌共享 dev 库的纸面方案（⛔ 执行权在用户；本节只是方案 + 回滚，批251 未写一个字进库）

批251 已生成的产物（`mall-ai/bench/out/`，该目录已进 `mall-ai/.gitignore`：确定性可复现 ⇒ 产物不入库）：

| 件 | 内容 |
|---|---|
| `bench_insert.sql` | 6.8 MB / **10,000 行** `INSERT INTO pms_product`，列名显式点名；`brand_id`/`product_category_id` 写 **NULL**（⛔ 不指向库里不存在的 id）；`product_category_name` 写真类目名 |
| `bench_rollback.sql` | **一条双守卫 DELETE**：`DELETE FROM pms_product WHERE id BETWEEN 900001 AND 999999 AND product_sn LIKE 'AIBENCH-%';` |
| `corpus.jsonl` | 4.1 MB，ES 文档形状（与 `jobs/embedding_job.py` 落的列同名，`vec` 由灌索引那批补） |
| `queries.json` | 310 KB，**999 条构造即标注查询**（9 类难度、gain 3/2/1 分级、id 一律 str） |
| `manifest.json` | seed / 计数 / 每类条数 / 阳性对照计数 / id 段位 |

双守卫标记：id 段位 **900001~999999**（种子库 `AUTO_INCREMENT = 46`，现值 id 1~45 ⇒ 零重叠）+ 货号前缀 `AIBENCH-`。

🔴 **blast radius —— 点头前必须知道的五条**：

1. **前端可见**：`publish_status=1` 的 **9,587** 条会出现在 admin 商品列表与 H5 页（另一会话正在做 `mall-admin-web` / `mall-agent-web` ⇒ 他们的列表与截图判据会被这批量冲掉）。要免这条影响就得灌 `publish_status=0`，但那样 AI 商品面的 filter（`retrieval/service.py:44`）会把它们全筛掉、语料等于没灌 ⇒ **两者不可兼得，需用户选**。
2. **共享 `pms` 索引**：谁跑一次 mall-search 的 `importAll`，这 9,587 条就进前端搜索面用的那一枚索引 ⇒ 搜索结果、分页、facet 的读数口径全变。
3. **1 万条硬天花板**：`jobs/embedding_job.py:85` `_MAX_RESULT_WINDOW = 10000`，`pms` 超过 1 万条时商品面对齐**当场抛**（fail-loud，⛔ 不静默截断）。现值 110 + 9,587 = **9,697**，勉强在阈值内；要上 10 万条**必须先改 `search_after`**（阶段0-3）。
4. **kNN 路不带 filter**：`es_hybrid.knn()`（`:114-118`）没有 `filter` 子句，而 `bm25()` 有 ⇒ 灌进去的 296 条下架 + 117 条已删**会被向量路召回**。这正是本战役要量的缺口（语料里刻意混了它们，否则判据恒真），但在修掉之前线上会读到下架品。🔴 **批267 已修**：两把在售闸现在也进 kNN（`service.py` 里一份 `gates` 喂两路），读数见 §7.5 批267 条。
5. **评价面没造**：`pms_comment` 0 行这件事本批**没解**（另一张表、另一套 schema），单独成批（阶段0-3）。

⛔ 本战役不做的事：任何 DDL；改 `document/sql/mall.sql` 种子文件（那是 IT 夹具的真值）；未获点头前连库写入。

### 7.3 批次编排（阶段0 = 数据面与底座；阶段1 = 逐项 A/B）

| 阶段 | 批 | 交付 | LLM 花费 |
|---|---|---|---|
| 0-1 | **批251 ✅** | 语料生成器（32 个真叶子类目逐字取自种子）+ 构造即标注查询集（9 类难度）+ nDCG / noanswer / 切片聚合指标 + 灌库纸面方案与回滚 | 零 |
| 0-2 | **批252 ✅** | embedding 吞吐探针（先 1 千条量 doc/s）⇒ **按实测定终值规模**（用户拍的就是这条） | 零（bge-m3 在**本机 GPU** 上跑：批252 现证 RTX 4060 8.0 GiB / CUDA compute 8.9，`logs/2026-10-09-批252-*.md` §排查 2 —— 原写「本机 CPU」是把 §6.5③ 针对 **L1 cross-encoder** 的那句前提错安到 embedding 头上了） |
| 0-3 | 批253 | `embedding_job` 改 `search_after`（解 1 万条天花板）+ 评价面语料生成（`pms_comment`） | 零 |
| 0-4 | **批261 ✅**（甲案；原槽位写批254） | 基准索引 `ai_bench_product_vector` **一万条** + 落盘"优化前"全切片基线（口径进 `docs/testing.md` §80）；MySQL 那半**按甲案不做**，只读现证 `product_sn LIKE 'AIBENCH-%'` = **0 行** | 零 |
| 0-3c | **批262 ✅** | 🔴 **阶段1 的那道前置结掉**：标注形状修复（取消 `MAX_RELEVANT_PER_QUERY=8` 截断 + paraphrase 成员判定改「带着这个词」+ 指标侧新增 `precision@k` / `recallCeiling` / `relevantAvg` 与两路 `LegPrecision`）。五档由「不可当 A/B」变回可用（口径与逐档读数进 `docs/testing.md` §81） | 零 |
| A1 | **批263 ✅** | 🔴 **Wave A 第一件（不依赖 ES）**：意图分类分层 = 规则 fast-path 命中即回 + 词面 TF-IDF 近邻兜底（`app/agents/intent_nn.py`，⛔ 无网络、⛔ 无新出口、判据⑥ 结构面+行为面双钉）；底账 = `evals/intent_set.json` **2409 条**构造即标注问法（`free`/`keyword`/`misroute`/`holdout` 四档，档位由 `classify(layered=False)` 反查）。前→后读数：总命中 **0.1997 → 0.3919**、兜住 463 条精度 **1.0000**、误伤闲聊 **0**；同集外 `holdout` **3/34** ⇒ 词面档泛化弱（口径进 `docs/testing.md` §82） | 零 |
| A2 | **批264 ✅** | 🔴 **Wave A 第二件（不依赖 ES）**：词面证据闸 `has_evidence` 补第二档 = ASCII 词/型号 token（下限 2）+ `ASCII+汉字` 混排整词（`t恤`/`4k屏`）；三处调用面仍共用同一把尺。底账 = `jobs/evidence_gate_probe.py`（999 条 × 一万条产物，`falseKill` / `falseKillDoc` / `undecidable` / **代价栏 `irrelevantPass`** 四栏分母各不同，⛔ 混引就是耍赖）。前→后：`falseKill 0.0100 → 0.0000`、逐对 `0.0177 → 0`、代价 `0.0681 → 0.0717`、🔴 `noanswer` 档 `0.0036` **一字没动**。⛔ **前提的另一半被读数推翻**：`paraphrase` 误杀 = `0.0000`（生成器把 `ALIASES` 也喂进了 `keywords`），而「同义折叠进闸」量出来是**净负**（`attr` 16812 条 gain=3 杀 15070）⇒ 没落码，归 A3 的缓存键那一侧 | 零 |
| A3 | **批265 ✅** | 🔴 **Wave A 收尾件（不依赖 ES）**：归一层别名表的**三栏读数 + 纸面候选表**（`jobs/lexicon_probe.py`）；⛔ 表的内容仍归业务（`config.py:351` 不许内置）。前→后（同一份 999 条 × 真类目表 38 条）：同义变体族归并率 `empty 0.0000 → 现值 7 条 0.0729 → 提案 35 行 0.9544`；不变量三档全 `literalRetention 1.0000 / canonicalLeak 0.0000`，而**反例档**（规范词顶掉字面词 = `service.py:121-124` 明令禁止的那件事）会把字面保有打到 **0.4737** ⇒ 这一栏有牙；代价栏误并 **1/125 组且三档同值**（表变大不加剧）。🔴 两处前提被一手读数翻面：① 简报那句「近乎空表」**形状错** —— Nacos 实有 **7 条**，与 `docs/api/ai.md:192` 的 10-01 读数逐字相同；② 建量具时现证 **缓存键随 `PYTHONHASHSEED` 翻转**（同长度重叠词面的消费序不确定）⇒ 本批唯一主干改动 = 给匹配序加确定次级键，⚠️ 三档读数逐字未变 ⇒ 买的是**可复现性**不是指标增益。pytest **649 → 657**，六发变异逐发有牙（M4 第一发是**等价变异**） | 零 |
| B1 | **批266 ✅** | 🔴 **Wave B 第一件（价格区间下推 ES filter）**：归一层早就解出 `price_min/price_max`，但那个数此前**只进缓存键、不进请求体**；本批做成**两路**的前置闸（BM25 进 `bool.filter`、kNN 进 `knn.filter`；`es_hybrid.knn()` 新增 `filters` 形参 ⇒ 缺省 `None` 时请求体逐字不变；`Face.price_field` 声明哪一面有数值价格列 ⇒ faq/comment ⛔ 不下推）。现证（同一份 999 条 × 同一枚一万条基准索引；「前」那一枪与批262 存档**逐格相同** = 逐条 nDCG 零差 ⇒ 量具没漂）：`price` 档 `precision@10 0.4745 → 0.9145`（**+92.72%**）、`nDCG 0.4756 → 0.9343`（**+96.46%**）、`MRR 0.6190 → 1.0000`、零命中查询 **9 → 0**、贴顶率 `recall/recallCeiling` **0.219 → 0.909**；`colloquial` 档 `precision +30.37% / nDCG +31.14%`；🔴 **其余七档逐条读数一字未动**（影响面动手前先离线量：999 条里只有 157 条带价格区间、且全是上界 ⇒ "只动两档"是构造出来的），`noanswer` 仍 **0.0**，全 999 条**没有任何一条变差**；机理栏 top10 超预算 **730 条（4.6497 条/查询，136/157 条查询有混入）→ 0**，代价栏「命中不足 10 条」两档同为 **0** ⇒ 没有"筛空位子"的代价。判据 657 → **664**，变异六发逐发有牙。⛔ **B2（kNN 补 `publish/delete`）没顺手做** | 零 |
| B2 | **批267 ✅（机理全量闭合 / 指标门槛①按构造达不到）** | 🔴 **Wave B 第二件（在售闸接进 kNN 那一路）**：`bm25()` 一直带 `publish_status=1 / delete_status=0`，而 kNN 到批266 只接到**价格**闸 ⇒ 向量路照旧把下架/已删交进 RRF（§7.2 blast radius 第 4 条那一格）。改动 = `service.py` 里 **一份 `gates = [*face.filters, *price_filters]` 喂两路**（两路各写一遍就允许分叉）；`es_hybrid.knn()` 逻辑一行没动（faq/comment 面 `gates` 为空 ⇒ 连 `filter` 栏都不发，请求体逐字不变）。🔴 前提先只读现证：**`knn.filter` 传数组是 AND 语义**（同传三把自相矛盾的闸 ⇒ 0 命中）⇒ 这是真闸不是"看着像筛了"。现证（同一份 999 条 × 同一枚一万条基准索引；「前」那一枪与 `b1_after.json` **52+11 格全等、逐条 nDCG/precision 差 0/999**）：**机理栏全量闭合** = top10 里非在售席位 **198 → 0**、受影响查询 **181 → 0**、逐路归因 `knnLegNonLive 352 → 0` 而 `bm25LegNonLive` **两档都 0**（那一路本来就有闸）；指标栏 `precision` 总体 **0.5911 → 0.6021（+1.86%）**、🔴 归因栏 `knnLegPrecision` **0.5856 → 0.6078（+3.79%）** 而 `bm25LegPrecision` **一字不动**；逐档 precision `price +2.19% / colloquial +2.11% / paraphrase +1.98% / attr +1.93% / crosslingual +1.71%`，`exact/typo/longtail` 0.0%（三档 `relevantAvg=1.0` ⇒ 位移只反映到顺序上）；`noanswer` **0.0 → 0.0**。⚠️ **门槛①「目标切片相对涨 ≥5%」不达标，且这份语料上任何修法都到不了**：非在售总共只占 `198/(999×10) = 1.98%` 的席位 = precision 的全部可用空间，实测涨 1.10 pp = **上限的 56%** ⇒ 处置 = **保留改动**（它修的是正确性缺口）+ 把上限登记成读数，**裁量归用户**（日志 §5 第一行）。`exact` nDCG **−0.97%** / `typo` **−0.68%** 的归因**翻了一次面**：先怀疑 filtered kNN 换遍历路径（近似噪声），探针用一枚**什么都不排除**的 filter（`_count` 现证 10000/10000）打 40 条真嵌入 ⇒ **40/40 与不带 filter 逐字相同** ⇒ 假设不成立，那两档是**筛除的真后果**（清掉 junk 后其他在池文档上移，挤掉该档唯一一条 `gain=3`），且都在 2% 跌幅允许内。代价栏 `zeroHitCases` **154 → 154**（含 `noanswer` 那 111）⇒ **没有一条查询被筛到空**；`recallCeiling/relevantAvg` 逐字不动。⚪ 生产那一格**量不出位移**：`ai_product_vector` 20 条只读 census = **全部在售**（`publish!=1` 0 命中、`delete!=0` 0 命中、字段零缺失）⇒ 本批在生产侧是**预防性**的（`embedding_job.py:220-221` 硬编 1/0 + 对齐作业"多的删掉"）；六条真问法带闸/不带闸都回 10 条命中（没打死）。判据 664 → **670**（+6，含一条**会真按 filter 筛的假 ES** 跑完整链路 + 不带闸必能拿到下架品的阳性对照），变异五发逐发有牙（M3/M4 第一版锚点 16 空格 vs `gates` 实际 8 空格 ⇒ 脚本如实报 `FAIL_ANCHOR`，没把"没改上"当"通过"）。口径进 `docs/testing.md` §86 | 零 |
| B3 | **批268 ✅** | 🔴 **Wave B 第三件（批量嵌入落进生产对齐链路）**：`Embedder.embed_many()` 走 `POST /api/embed`（一片 64 = 批252 实测最优档），`jobs/embedding_job.py` 里**两处调用面都改**（商品面 + faq/comment 共用的 `align_chunks()`，只改一处就是另一面照旧逐条）。🔴 **ES 写入那半一行没动**（仍逐条 `PUT ?refresh=true`）—— 一批只动一个点。落码读数（⛔ 不引批252 探针数）：真生产 `run_tick`（源 = 云机 `pms` 20 条根文档，只读）嵌入段 **7.1 → 35.37 doc/s**、整趟墙钟 **3.84 → 1.45 s**；1000 条同 seed（20261009）两档 **5.78 → 68.73 doc/s = 11.9×**（16 片），写临时基准索引 `_count` 逐条对账 `countMatches=true`。🔴 **位置对应关系实测**（`embeddings` 是纯位置数组，错位静默且 `src_hash` 看不出来）：1000 条逐位余弦 `ownCosMin = 1.000000` vs 交叉 `otherCosMax = 0.948515`、40 条 argmax 身份核对 **0 错**；⚠️ `exactEqualCount 0/1000` ⇒ 批量与单条向量有末位差（检索指标按构造不位移：基准索引向量出自 `bench_load`、查询嵌入走单条 `embed`，两处本批都没动）。两道 fail-loud（条数 / 维度）+ 三条契约保住（只 embed 变化集、模型与 dims 不动、批量失败**一条不写一条不删** ⇒ 带阳性对照）。判据 670 → **676**（+6），10 处旧断言从 `embed_calls` 迁移到 `batch_calls/batch_docs`（`embed_calls` 留作绊线），变异六发逐发有牙（红 2/1/1/8/7/4）。🔴 顺手抓到 `env` 夹具**浅拷贝污染**（`dict(PMS)` ⇒ 前一条测试就地改行会让后面的"我改了所以该重刷"对照恒真）。⚪ 新登记的墙换了位置：后档 **61% 墙钟在嵌入之外**（0.88/1.45 s）= 逐条 refresh PUT ⇒ "B3b 生产写入改 `_bulk`"是下一格，简报里没有 | 零 |
| B4-1 | **批269 ✅（量具落地 / 参数没落码，门槛① 12/12 全不过）** | 🔴 **Wave B 第四件的第一格（`rrf_k` 三档以上扫描）**：新增 `jobs/rrf_k_scan.py` = **一趟真链路取回两路 id ⇒ 离线在生产那枚 `rrf_merge` 上换 k**（成立条件：`rrf_k` 只在 `service.py:172` 那一步出现，两路请求体里没有它；⚠️ 与 B3 不同族，本格比的仍是检索指标）。🔴 **可信度三件**：① 口径②复证 base 档 vs `b267-after.json` = **IDENTICAL**（逐案 **3885 格差 0** + 逐切片 **70 格差 0** + 总体 7 栏全等）；② 离线 = 真链路：`baseVsReal` **orderMismatches 0 / ndcgMismatches 0 / 999**；③ 第二枪真链路 `--rrf-k 3`（新进程新腿）与离线 tier-3 **7 栏 + 9 切片 nDCG 逐格相同**。读数（十二档 1/3/10/20/30/45/60/80/100/150/250/500）：总体 nDCG `0.6834 → 0.6892`（k=1，**+0.85%**）、MRR 最好 `0.7065`（k=3）、目标切片 `longtail` 最好 **+3.43%**（k=3）、单切片最大 `typo` **+3.53%**（k=1）⇒ ⛔ **门槛①（≥5%）没有一档够**；🔴 **机理 = 空间按构造绑住**：`setChangedCases` 全网格只有 **3 条**（k=1）而 `changedCases` 有 531 ⇒ `precision@10` 十二档**逐字 0.6021**，能动的只剩顺序量（RRF 里「只在一路的文档」彼此次序与 k 无关，k 只改判「两路深」vs「单路头名」，分岔点 k=3：`2/(k+5)` vs `1/(k+1)`）；另有一格形状 = **k ∈ [45, 500] 逐字相同**（现网 60 坐在平台上）。处置 = **参数没落码**（`fusion.DEFAULT_RRF_K` / `config.py` / Nacos 键一行没动）——与批267 不同，这里没有正确性缺口要修，而低 k 的代价可陈述（共识优先 → 头名优先）且收益只在合成语料上量得出 ⇒ ⚪ 「要不要为 +3.4% 把 `mall.ai.retrieval.rrf-k` 配成 3」归用户。判据 676 → **694**（+18 新建 `tests/test_rrf_k_scan.py`；另把批261 那条 event-loop 判据的假对象补 `rrf_k` + 加"存档取对象那一栏"断言），变异七发逐发有牙（红 4/3/3/1/1/1/1）、复原 sha256 逐发相同。🔴 记账一处工装自伤：变异脚本第一版漏 `finally` 复原 ⇒ 两份文件留在变异态（症状 M2 `FAIL_ANCHOR` + 复跑基准 11 failed）⇒ `--restore` 止血 + 复原进 `try/finally`。⛔ 字段权重与精排候选池两格本批没顺手做 | 零 |
| B4-2 | **批270 ✅（三档扫描 ⇒ 战役阶段1 第一次过门槛①，落码）** | 🔴 **Wave B 第四件的第二格（商品面 BM25 字段权重）**：与 B4-1 不同族 —— 权重写在 **BM25 请求体**里（`es_hybrid.py:99-104` 的 `multi_match.fields`）⇒ ⛔ 离线重算不可能，**每档真发一次 ES**（四档 × 999 条 = 9 分 18 秒墙钟）。机理先落定：`multi_match` 没写 `type` ⇒ ES 缺省 `best_fields` = 各字段**取最高**（不是相加），所以那三段 boost 的语义是「让 `name` 当冠军」而不是「信息更全」。新量具 `jobs/field_weight_scan.py`（影响面/切片增减/门槛**复用批269 那三把尺**，判据钉 import 同一性），接缝 = `HybridSearch(field_overrides=…)` 镜像既有 `index_overrides`（`app/main.py` 一行没动 ⇒ 线上请求体逐字不变）。读数（999 条同集，`skippedEnv 0`）：落码档 `flat` = 摘掉 boost ⇒ `longtail` nDCG 0.297333→**0.339281（+14.11%）**、`crosslingual` 0.832176→**0.907633（+9.07%）**、precision@10 0.6021→0.6134，最差护栏 `paraphrase` **-0.21%**（allowance 2%）⇒ **门槛① 过**；🔴 同那张尺给的答案与 §88 相反：`setChangedCases` = **351**（`rrf_k` 全网格只有 3）⇒ 这里 precision **能动**。反例档 `name^6` 把 `crosslingual` 打死 **-31.31%**（94/111 条变更都在这档 ⇒ 品牌/型号词面在 sub_title/keywords，boost 一抬就让标题独裁）。`no_category` 档 BM25 腿 **0/999** 逐字不变 ⇒ `keyword` 型那个字段在这份语料上一次都没胜出，但⛔ 不据此删（裸单 token 恰等类目名那种形状没覆盖，记 🟡）。可信度三件：base 档 vs 批267 存档 **IDENTICAL**（3955 格差 0）、kNN 不变量三档全 **0**、`seam.suspect=False`（三档腿变 392/110/0）。🔴 落码 = `FACES['product'].fields` → `['name','sub_title','keywords','category_name']`，同批**删掉 `es_hybrid.bm25()` 里那份重复的权重兜底值**（`fields` 必传、缺则 `EsError`，`probes/p8_hybrid_real.py` 三处补传）⇒ 权重单一来源归一到一份。判据 694 → **715**（+21 新建 `tests/test_field_weight_scan.py`），变异 13 发逐发有牙（🔴 第一发有 2 条**等价变异体假绿**，根因是我判据没牙：副本测试只断言带覆盖那一面、假链路 `hits` 与 `bm25Ids` 给了同一个序 ⇒ 补强后 13/13 咬，逐发 sha256 复原）。⚠️ 落码后 `flat` 与基准同形 ⇒ 量具的 degenerate 守卫**当场拒绝复跑**（这一发守卫的牙就是这么现证的），候选轴已重指为 `pre_batch270`（钉历史值 ⛔ 不跟 `FACES` 走）。口径与逐档表进 `docs/testing.md` §89 | 零 |
| 1-x | 批255+ | 每批**只动一个调参点**并交前后同切片读数：价格区间下推 ES filter / kNN 补 filter / `rrf_k` / 字段权重 / 精排候选池 / 查询改写接线（🔴 **09 分诊轮更正：`rewrite_query` 并不存在** —— 全仓 `app/` 零命中，`app/retrieval/normalize.py:3` 那句「LLM 改写按定稿移出 A2、只在 A4 长对话轮里跑」是**移出记录不是实现记录**，所以这一格是"先新写再接"而不是"已有未接"；见 §8 第 5 行）/ 归一层分词与同义表 / 证据闸 ASCII 兜底 / 意图分类分层（规则 fast-path + 向量近邻兜底，仍保持全仓只有一处判定） | 零（L0/L1 全免费） |

🔴 **阶段1 的铁律：没有前后读数就不许改**（§6.2「变异证明」的同一口径）—— 每个调参点动手前先在 999 条标注查询上取基线，改完复跑**同一批**查询，按切片对比；总体均值不许当结论（`aggregate_by` 的存在理由）。

🔴 **门槛① 的一类例外：排除型改动按构造达不到 5%（2026-10-11 批312 · 用户令「按推荐做」）**。
**排除型改动** = 把某一类文档从候选里**剔掉**的那族（例：批267 把下架/已删商品从 kNN 那一路剔掉）。
它们能动的上限 = **那类文档占的席位比例**，所以「目标切片相对涨 ≥5%」在数学上就到不了 ——
批267 实测：非在售总共只占 top10 席位的 `198/(999×10)` = **1.98%**，实测涨 1.10 pp = **上限的 56%**。
⇒ **裁决**：这类改动一律按「**保留改动 + 把上限登记成读数**」处理，判据换成下面三条（缺一即回到门槛①原口径）：
  ① **正确性缺口机理全量闭合**（批267 = top10 里非在售席位 `198 → 0`、`knnLegNonLive 352 → 0`、逐路归因两路对照）；
  ② **指标不回退**（护栏「任一切片跌 >2%」那条照旧，含 `noanswer` 克制栏）；
  ③ **把上限算出来并写进读数**（本类改动的"满分"是多少、实得占几成 ⇒ ⛔ 不许拿"涨了"当结论，要拿"占上限几成"）。
⛔ 不比"有没有涨 5%"这个按构造达不到的数；⛔ 也不许把它读成「排除型改动可以不达标就落码」的通行证。
🔴 这条例外**只管"排除型"**：顺序类/权重类旋钮（如 `rrf_k`、字段权重）动的不是席位而是次序，⛔ 不适用这一条。

### 7.4 阶段0-2 探针读数与规模定档（2026-10-09 批252 · `probes/p12_embed_throughput.py`）

**读数（两枪交叉，B 档相差 2.8% ⇒ 稳）**：

| 档 | doc/s | 说明 |
|---|---|---|
| A 冷启动首条 | — | **3,365.6 ms**（模型载入；闲置后的第一次查询要付这一笔） |
| B 顺序单条 = **现网路径** | **7.03~7.23** | P50 139~143 ms / P95 154~157 ms（`embedding.py:25` 一次一条 + `embedding_job.py:214` 顺序 await） |
| C 批量 `/api/embed` | **57.93**（bs=32）/ **67.02**（bs=64） | **8.01×~9.53×**；这版 ollama 有这个端点（不是 404，探针会照实报） |
| D 并发单条 | 18.49（c=4）/ 28.30（c=8） | 2.56×~4.03×，**不如批量** |

⇒ **规模定档：10 万条嵌入 ≈ 25 分钟**（批量 64）、1 万条 ≈ 2.5~2.9 分钟。**嵌入不是瓶颈** ⇒ 用户要的"巨大数据量"在这一侧完全可行；瓶颈在 ES 写入路径（逐条 `PUT ?refresh=true`，**未实测** 🟡）与下面三条结构约束。
  🔴 **批261 把「未实测」补成现证，并且把它推翻了一半**：同样 1000 条 **chunk=500 ⇒ 270.01 doc/s**、**chunk=1000 ⇒ 345.97 doc/s**；一万条 chunk=1000 ⇒ **354.88 doc/s**（`writeSeconds=28.18`）⇒ 对现网逐条那档 7.03~7.23 = **≈49×**；同一枪嵌入段 `embedSeconds=144.28` = **69.31 doc/s**（bs=64，与批252 的 57.93/67.02 同档）。整枪一万条 `wallSeconds=172.94`（≈2.9 分钟）⇒ **"ES 写入是瓶颈"这句在 `_bulk` 档下不成立**，"灌不动"只发生在沿用现网逐条写法的时候。
  ⚠️ 十万条按这一档外推 ≈ 29 分钟写 + 24 分钟嵌（**估的，没跑过**），且必须先解 B5（`embedding_job.py:85` 的 `max_result_window`）与 §7.2 结构约束 1 ⇒ 本批⛔没放。

🔴 **顺带更正一处前提**：本机有 **RTX 4060 Laptop GPU 8.0 GiB（可用 6.9 GiB，CUDA compute 8.9）** ⇒ bge-m3 走 **GPU**。§6.5③ 那句「本机是 CPU 推理」是针对 **L1 cross-encoder 精排**说的，⛔ 别拿它推嵌入的账。

**三条新读出的结构约束（决定"怎么灌"，比"灌多少"更要紧）**：

1. `jobs/embedding_job.py:13` 与 `:227-229`：对齐作业会**把 `pms` 里没有的向量文档删掉**（"多的删掉 = 下架/删除"）⇒ **直灌 `ai_product_vector` 会在 30 秒内被清掉**。要么经过 `pms`（= 灌 MySQL + `importAll`），要么给评测器**一枚它自己的索引**。
2. `embedding_job.py:85` `_MAX_RESULT_WINDOW = 10000`：**只在"经过 `pms` 全量拉取"的方案里**才是硬约束（现值 110 + 9,587 = 9,697，勉强在阈值内）。
3. `embedding_job.py:220-221` 写向量文档时把 `publish_status`/`delete_status` **硬编成 1/0**，且卡片渲染字段随命中带回（`shopping_guide.CARD_FIELDS`，常规路径零回源）⇒ **A4 导购卡片不依赖 MySQL 行也能出**。

**🔴 因此 §7.1 那格「灌进共享 dev 库」提交复议**（拍板时上面三条还没量出来）：用户同轮拍的另一格是「L2 端到端**先零成本、维持 8 条**」⇒ 端到端不加量，那么 **MySQL 行对"证明检索优化有效"这件事零贡献**，而它的代价是 §7.2 blast radius 第 1、2 条（9,587 条合成商品进 admin/H5 列表与共享 `pms` 索引，而另一会话正在做前端）。两个形状（**批252 未写任何数据，等点头**）：

| 方案 | 写什么 | 证明力 | 代价 |
|---|---|---|---|
| **甲（推荐）** | 一枚**专用基准索引**（如 `ai_bench_product_vector`），只给评测器用；生产 `ai_product_vector` / `pms` / MySQL **一行不动** | L1 检索指标全切片（999 条标注查询 × 9 类难度）—— 战役要的证明**全在这一层** | 需要一处接缝：评测器可传索引名（`FACES` 的 `index` 现在硬编码，`service.py:42`）；不受对齐作业清理（不是它管的那枚索引） |
| **乙（原议）** | 灌 MySQL `pms_product` 9,587 行 + `importAll` 进 `pms` + 让对齐作业刷 `ai_product_vector` | 甲的全部 **+** 端到端真实（admin CRUD / 下架联动 / 卡片回源） | §7.2 五条 blast radius 全吃；且必须先解约束 2（`search_after`），否则规模顶在 1 万条 |

⚠️ 甲乙**不互斥**：先甲把阶段1 的逐项 A/B 全跑完（零污染、可反复重灌），真要验端到端那一层时再单独批准乙。

### 7.5 执行状态（2026-10-09 23:4x 批253a）

- 用户「开始吧」⇒ 按 **甲** 开工（专用基准索引 `ai_bench_product_vector`，生产四枚索引与 MySQL 一行不动）。
- 已交：`HybridSearch` 的 `index_overrides` 接缝（缺省 = 生产行为逐字不变，判据里有阳性对照）+ `jobs/bench_load.py` 灌载器（四枚生产索引拒写 / 复用 `MAPPING` / 批量 `/api/embed` / `_bulk` 幂等 / `_count` 对账分新建与追加两档）+ 19 条判据 ⇒ pytest **522 → 541**；真 ollama 批量嵌入自检 PASS（5 条进 5 条出、全 1024 维、向量互不相同）。
- 🔴 **唯一卡点（非代码）**：云机安全组 22 端口没放行当前出口 IPv4 **`120.85.124.214`** ⇒ `ssh -fN mallcloud` 建连超时、`:9200` 不通 ⇒「灌 1 万条 + 落优化前全切片基线」整段是 🟡，恢复后一条命令即可（`logs/2026-10-09-批253a-基准索引接缝与灌载器-隧道受阻.md` 三分法那一栏）。
  ✅ **批261 结案**：07:0x `curl -s localhost:9200` 现读 **HTTP 200 / `version.number=8.12.0` / `time_total 0.014605 s`**（隧道本批没动，开工即开）⇒ 一万条与基线都落了。
- 🔴 **批261（阶段0-3b 完成）**：`ai_bench_product_vector` **10 000 条**就位（`countAfter=10000`、`countExpectation=exact`、`countMatches=true`；`offShelfInIndex=296` / `deletedInIndex=117` 与 `manifest.json` **逐条相等** ⇒ B2 那一格有东西可召）；**「优化前」全切片基线** = `evaluated=999 / skippedEnv=0 / wallSeconds=157.75`：`exact 1.0000 / typo 0.9910 / longtail 0.6396 / paraphrase 0.0961 / crosslingual 0.0731 / attr 0.0413 / price 0.0273 / colloquial 0.0240`，总体 `recall 0.3224 / mrr 0.253 / ndcg 0.2359`，两路归因 `bm25LegRecall 0.289 / knnLegRecall 0.3277`；**阳性对照 = 变异位同一发**（不带 `--bench-index` ⇒ 摘掉 `index_overrides`，打在 20/48/4 那三枚生产索引上）九档 recall 与**两条腿**全 **0.0000**。口径与复现命令进 `docs/testing.md` §80，过程进 `logs/2026-10-10-批261-基准一万条与优化前全切片基线.md`；pytest **606 → 607**（+1 = 修那颗**只有隧道通了才会炸**的 event-loop 雷：`jobs/bench_eval.py:150` 用第二枚 `asyncio.run` 关连接 ⇒ `Event loop is closed`，而它在 `finally` 里会把**已经评完的报告一起吞掉**）。
  ⚠️ **L1 精排不在这一份基线里**（`build_search` 不传 reranker）⇒ 它覆盖的是「归一 → BM25 + kNN → RRF」三段；B4「精排候选池」动手前必须先把 reranker 装进评测器，否则那一格量不到。
- 🔴 **阶段1 开跑前多出来的一道前置（批261 量出来的，比"改哪个参数"要紧）**：`attr / paraphrase / colloquial / price / crosslingual` **五档的 recall 被标注封顶绑住** —— `corpus_gen.py:297-301` 把 `MAX_RELEVANT_PER_QUERY` 封到 8，21 条抽样实测**同一词面在索引里有 303~2696 条文档**（`attr-94` 12/1601、`colloquial-46` 9/2696、`price-43` 8/303、`crosslingual-98` 9/1746）⇒ N 条同词面里取前 10、分母只有 8~12 条标注时 recall@10 期望 ≈ `10/N`，`attr` 观测 **0.0413** 正对上 N≈300 那一档的预测 **0.033**。
  ⇒ 这五档**当前不能当 A/B 判据**（改好改坏都读不出差别），可用的只有 `exact / typo / longtail` 与两路归因栏；解法在**标注形状**那一侧（取消封顶 / 生成时约束同组合文档数 ≤ 覆盖窗口 / 指标改成"同词面池内的排序质量"），⛔ 不许先去调参数把量具缺陷"优化"成看起来变好了。
- 🔴 **批262（阶段1 前置结掉：标注形状）**：上一条那五档"不可用"是**量具**缺陷，本批改的是量具⛔不是检索。
  三处落点 = ①取消 `corpus_gen.py` 的截断位（旧 `MAX_RELEVANT_PER_QUERY=8` ⇒ 同词面全池，1 万条上 attr 池均 **299.7**）
  ②paraphrase 成员判定从「head 在 `attrs[0]`」改成「head 在 attrs 里」（属性排在第 2、3 位的对题文档原先**漏标**，召回了要按 gain 0 扣分）
  ③指标侧补 `precision@k`（分母 = k）、`recallCeiling`（= `min(1, k/|pool|)`）、逐片 `relevantAvg` 与两路 `LegPrecision`。
  现证（同一份 999 条、同一枚一万条基准索引；`corpus.jsonl` 重生成后 sha256 逐字节未变、999 条 id/text/type 逐条相等、旧标注 100% 仍是新标注子集且 gain 相同）：
  **nDCG 前→后** `attr 0.0564→0.9715 / paraphrase 0.0923→0.8666 / crosslingual 0.0661→0.8193 / colloquial 0.0246→0.4980 / price 0.0312→0.4756`；
  `precision@10` = `0.9811 / 0.9532 / 0.8973 / 0.5577 / 0.4745`，`recall/recallCeiling` = `0.981 / 0.952 / 0.888 / 0.332 / 0.219`；
  **未动标注的三档逐字复现**（exact 1.0000/0.8074、typo 0.9910/0.7411、longtail 0.6396/0.2969 与批261 那份完全相同）⇒ 评测器没漂，五档的跳动只能来自标注形状；
  阳性对照 = 同一件不带 `--bench-index`（生产三面）九档 recall/precision/nDCG 与两腿全 0.0000，而只依赖标注的 `recallCeiling 0.4331`、`relevantAvg 96.9` 纹丝不动。
  ⇒ **阶段1 的靶子由此重排**：B1 价格下推有 53%（`price` precision 0.4745）与 44%（`colloquial` 0.5577）的空间；B2 的 filter 缺口会直接掉进 precision 栏（下架/已删在 `_live()` 筛过的全池标注里**一条都不标**）；
  `longtail` 反成最大排序深度缺口（recall 0.6396 而 nDCG 0.2969 ⇒ 找得到排不上去，且 L1 精排仍未装进评测器）；`attr/paraphrase/crosslingual` 三档空间 ≤10%，改作**回归护栏**。
  判据 607 → **614**（+7，含拆掉那条钉住封顶的旧判据），七发变异逐发有牙（M1 封顶装回来 / M2 成员判定退回 / M3~M7 五处新栏位各摘一处）。口径全文进 `docs/testing.md` §81，过程进 `logs/2026-10-10-批262-*.md`。
  ⚠️ 残留的量具边界（⛔ 本批没动，别再当成检索问题）：`colloquial` 的分档规则仍不看 `scene`（类目 + 预算对题就给 2）⇒ 它对「场景词是否被 honoring」是**钝**的，不是错；要提敏得**单独成批**。
- 🔴 **批263（Wave A / A1：意图分层 + 两千条问法集）**：这一件的"前"读数此前**根本不存在**（分类器的评测底账是 `evals/golden_set.json` 那 28 条人工 case，⛔ 不是覆盖率）。
  先建量具 = `jobs/intent_set_gen.py` + `evals/intent_set.json`（**2409 条**，seed 20261010，复用 `corpus_gen.LEAVES` 的 32 个真叶子类目词表，四档 `free`/`keyword`/`misroute`/`holdout`；
  档位定义拿 `classify(layered=False)` **逐条反查**，⛔ 不是模板写法自述）⇒ 现测规则表在盲区句上命中 **0.0000**（1894 条里一条不中），总命中 **0.1997**。
  再分层：`classify` 第二档走**词面 TF-IDF 近邻**（`app/agents/intent_nn.py`；中文 bigram 复用 `faq_tools.cjk_bigrams`、⛔ 不写第二份；ollama 嵌入那一档按 §7.1 零花费拍板**没带进来** —— 它会把分类器变成网络依赖 + 单条 139~143 ms）。
  现证（同一份 2409 条）：**后 = 总命中 0.3919 / 命中精度 0.9311 / 意图正确率 0.4110**，近邻层兜住 **463 条**、那批精度 **1.0000**、**误伤闲聊 0**、**改动 fast-path 归属 0**；
  分片 `free:ORDER 0→0.5102`、`free:POLICY 0→0.5077`、`free:PRODUCT 0→0.1721`、`free:MARKETING 0→0.1351`，`keyword` 四档 1.0000→1.0000（阳性对照）。
  🔴 **同集外的对照读数是这批的真边界**：`holdout`（34 条手写、⛔ 没参与选型）只兜住 **3/34** ⇒ 词面档的增益集中在**句式像锚点**的问法上，换一个句式结构就接不住；这格不是 bug，是"词面 vs 语义"的表达能力边界（要越过它得付嵌入那一档的账）。
  闸门取值有现测过程与本批的一次翻车：`NN_MIN_SCORE=0.20`（0.15 开始误伤闲聊、0.25 覆盖腰斩）、`NN_MIN_MARGIN=0.10`（摘掉 = 469/0.9957，装上 = 463/1.0000），
  第三道「重合数 ≥2」在最终档**不咬人**（兜住那批最小重合数本来就是 2）⇒ 撤掉不留装饰；⚠️ margin 曾被在 `score=0.30` 档上误判成装饰而删掉，且当时拿 **464（只数 `free`）比 469（`free`+`holdout`）** —— **不同分母**的比较，教训进 `docs/testing.md` §82。
  判据 614 → **630**（+16，唯一来源 = 新建 `tests/test_intent_layer.py`），七发变异全红（含"锚点表掺一个不存在的意图"直接收集期炸）且三份被改文件复原逐字节相同。
  ⚪ 两块刻意没动：`misroute` 那族（「买的东西还没收到」落 PRODUCT）属**规则表顺序**的结构性代价，第二层按设计碰不到，要动 `RULES` 得单独成批；光秃秃的名词/槽位值仍归 `pending_topic` 管。
- 🔴 **批264（Wave A / A2：词面证据闸的 ASCII / 混排档）**：这一件的「前」读数同样此前根本不存在（`has_evidence` 只有 5 条手写 golden case 钉着，⛔ 不是覆盖率）。
  现证（`jobs/evidence_gate_probe.py`，同一份 999 条 × 一万条基准产物、干扰档每条 5 篇跨类目、seed 20261010）：误杀 `falseKillRate` **10/999 = 0.0100 → 0/999 = 0.0000**、逐对 `falseKillDocRate` **1712/96794 = 0.0177 → 0**；🔴 代价 `irrelevantPassRate` **340/4995 = 0.0681 → 358/4995 = 0.0717**，而 `noanswer` 档 **0.0036 → 0.0036 一字没动**（那 111 条纯中文查询不带 ASCII token ⇒ 「该说没有」那一格没被放宽，这是代价栏里最要紧的一格）。
  ⚪ **指令里那句「再加一档同义折叠」被本批的读数推翻、没做**：把 `corpus_gen.ALIASES` 双向折进闸（两侧都先归成规范词再比 bigram）之后 `attr` 档 16812 条 gain=3 被杀 **15070**、`price` 16067 杀 16066、`exact` 112 条查询 52 条全杀。机理 = 规范名 `T恤` **自身 bigram 盲**（`T` 是 ASCII），折叠等于把两侧仅存的词面证据一起抹掉。同义词的归处是归一层缓存键（`app/retrieval/service.py:115-117`「规范词进键、字面词进检索式」）= **下一件 A3**。
  另一处被推翻的前提：`paraphrase` 的误杀 = **0.0000**（不是「111 条被误杀」）—— 生成器把同义词同时喂进了 `keywords`，词面档对它**无东西可杀**。真实受影响的形状很窄：`{品牌英文} T恤` 3 条 + `{预算}元以内的T恤` 4 条 + `colloquial`/`typo` 各 1 条，全部属于「**汉字段只剩单字**」那一族。
  实现选型有扫描过程（五档，干扰文档跨变体共用同一批抽样）：`legacy` 杀 10 / 0.0681 → `+ASCII(≥2)` 杀 4 / 0.0717 → **`+ASCII(≥2)+混排整词` 杀 0 / 0.0717（选定）** → `下限降到 1` 杀 0 / 0.0727 → `要求含字母(≥2)` 杀 5 / 0.0715。选定理由 = 混排整词把残余 4 条接住而**代价与只加 ASCII 档逐字相同**；降下限同样接住但代价更高、且语义上等于拿一个字母当证据 ⇒ ⛔ 不用。⚠️ 第一版扫描每档重新播种 ⇒ 读出过「新档反而更严」这种**逻辑上不可能**的数（OR 只会让放过变多）。
  判据 630 → **649**（+15 新建 `tests/test_evidence_gate_ascii.py`、+4 条 golden case；`MIN_CASES` 32→36、`version` 1→2），四发变异逐发有牙、两份被改文件复原 sha256 相同。口径进 `docs/testing.md` §83；过程与那处量具自身缺陷（驼峰产物键漏读 `sub_title` ⇒ 代价率少一半、方向恰好是「看起来更严」）进 `logs/2026-10-10-批264-词面证据闸ASCII档.md`。
  ⚪ 没量的两格别当已证：① 端到端（导购面拿去比对的是 `build_query(prefs)` 拼的槽位串，不是用户原话）；② **政策面 `cms_help` / FAQ 的误杀** —— 战役这份标注集只有商品面，⛔ 本批读数不外推到 FAQ 面（要量得先有 FAQ 查询集）。
- 🔴 **批265（Wave A / A3：归一层别名表读数 + 跨进程键漂移修复）**：两件性质不同的东西一起交，⚠️ 别混着引 —— ① **读数**（`jobs/lexicon_probe.py`，三栏分母各不同）：同一份 999 条 × 真类目表 38 条（云机 dev `pms_product_category` 40 行展平，id=12 已删 ⇒ 13/14 走不到）上，同义变体族归并率 `empty 0.0000 / 现值 0.0729 / 提案 0.9544`；不变量 `literalRetention 1.0000`、`canonicalLeak 0.0000` 三档全过，反例档（规范词进检索式）跌到 `0.4737` 证明这一栏有牙；代价栏误并 **1/125 组、三档同一组** （`typo-32` vs `typo-39`：同一批块换语序，被 `sorted(blocks)` 抹成同一把键）。⚪ **提案表不能直接进 Nacos**：那 28 行增量词面只在合成语料里有影子，按 `docs/api/ai.md:190` 规矩② 属基准侧提案 ⇒ `0.9544` 是**基准侧上界**、不是生产收益。② **主干一处**：`normalize.py` 的 `sorted(folded, key=len, reverse=True)` 是稳定排序，平局保持 `set(lexicon)|set(categories)` 的插入序，而该序随 `PYTHONHASHSEED` 变 ⇒ 同长度重叠词面谁先吃重合段随进程翻转，现证 `智能手机配件 无线` 出**两把缓存键**（seed 0/1/2/42 vs 3/7/11）⇒ 加确定次级键 `(-len, 折叠串)`。改后 seed 0/3/11 三趟产物 sha256 相同，而三档读数逐字未变 ⇒ **可复现性，不是指标增益**。⛔ 没落码的两件：链式折叠传递（形状体检 0 条 ⇒ 无对象）、动 `sorted(blocks)`（会连正当同义归并一起削掉，代价只有 1/125）。另记两处工装错：`--queries 999` 只出 998 条（与基线不同批，改成 1000 后 `manifest` 逐字节相同）；`canonicalLeak` 第一版拿整条检索式判子串 ⇒ 凭空 `0.1398`（`短袖T恤` 自身含规范词 `T恤`），错的方向又是「看起来更严」。判据 649 → **657**，六发变异逐发有牙；取证 `logs/2026-10-10-批265-归一层别名表读数与跨进程键漂移修复.md` + `docs/testing.md` §84。
- 🔴 **批266（Wave B / B1：价格区间下推 ES filter）**：本战役到这一刻**第一次**拿到"改一个点 ⇒ 目标档接近翻倍、其余档零位移"的读数
  （`price` 档 `precision@10 0.4745 → 0.9145`、`nDCG 0.4756 → 0.9343`、`MRR → 1.0000`、零命中 9 → 0；`colloquial` `precision +30.37%`）。
  形状 = 归一层早就解出的 `price_min/price_max` 做成**两路**的 ES `range` 前置闸（`service.py:149,156,158` + `es_hybrid.knn()` 新形参 + `Face.price_field` 按面开关）；
  🔴 **只筛一路等于没筛**（变异 M2 现证：kNN 那半摘掉 ⇒ 超预算文档从向量路混进 RRF，红 2 条判据）。
  可信度三件：① 「前」那一枪与批262 存档**逐格相同**（逐条 nDCG 差 0/999）⇒ 量具没漂；② 影响面**先离线量**再动手（999 条里 157 条带价格区间、全为上界）⇒ 两档位移是构造出来的；
  ③ 机理栏独立复跑（同一进程内子类开关）：top10 超预算 **730 → 0**，而代价栏「命中不足 10 条」两档**都是 0**。
  ⚪ 三条边界登记：① **A4 路径本批没变**（`build_query` 只拼 `scene + category` ⇒ 槽位串里没钱，卡片后筛仍是唯一那道闸）；
  ② 新的失效模式 = 不带 `price` 列的文档从"有价格表达式的查询"里召不回来且 ES 不报错（现库只读 `_count`：生产 20/20、基准 10000/10000 都带 ⇒ **当下无缺口**）；
  ③ 「X 到 Y / X 以上」这类写法打商品面时现在会真的按价格筛（归一层本就这么解，过去只影响缓存键）。⛔ B2（kNN 补 `publish/delete`）不顺手做。
- 🔴 **批267（Wave B / B2：在售闸接进 kNN 那一路）**：本战役第一次出现"机理 100% 闭合、指标却达不到门槛"的读数，两件事要分开引 ——
  ① **机理全量闭合（一手）**：kNN 腿漏进 RRF 的下架/已删文档 **352 席 → 0**、top10 被占席位 **198 → 0**、受影响查询 **181 → 0**，而 `bm25LegNonLive` 前后都是 **0**（那一路本来就有闸 ⇒ 位移只该出现在被改的那一路，也确实只出现在它）；
  ② **指标达不到门槛①（≥5%）且按构造达不到**：这些文档只占 `198/(999×10) = 1.98%` 的席位 ⇒ precision 全部可用空间就是 1.98 pp，实测 `precision 0.5911 → 0.6021`（**+1.86%**，拿到 56%）、`knnLegPrecision` **+3.79%**、`attr` 档打到 **1.0000**；
  ⚪ 处置 = **保留改动 + 把上限登记成读数**（修的是 §7.2 第 4 条那条正确性缺口，简报也点名要修），⛔ 不写"✅ 达标"，也⛔ 不许为了绿把判据改成"相对可用空间"（那又是改量具）—— **这条裁量归用户**。
  实现形状 = `service.py` 一份 `gates` 喂两路（不是两处各写一遍）；`es_hybrid.knn()` 逻辑没动，faq/comment 面 `gates` 为空 ⇒ 连 `filter` 栏都不发。🔴 前提只读现证：**`knn.filter` 数组 = AND**（三把自相矛盾的闸 ⇒ 0 命中）。
  一处**归因假设被自家探针推翻**（值得留着）：`exact` nDCG −0.97% / `typo` −0.68% 先被当成"filtered kNN 换了 HNSW 遍历"的近似噪声，用一枚什么都不排除的 filter 打 40 条真嵌入 ⇒ **40/40 与不带 filter 逐字相同** ⇒ 那两档是**筛除的真后果**（在池文档名次上移挤掉唯一一条 `gain=3`），在 2% 允许跌幅内。代价栏 `zeroHitCases` 154 → 154 ⇒ **没筛空任何一条查询**。
  ⚪ 生产侧今天量不出位移（20 条全部在售，只读 census 三项全 0）⇒ 这一格是**预防性**的；新的失效模式与批266 同族：哪天 `publish/delete` 不再被写，带闸的 kNN 会**全召不回**且 ES 不报错。判据 664 → **670**、变异五发逐发有牙。取证 `logs/2026-10-10-批267-*.md` + `docs/testing.md` §86 + `docs/api/ai.md` §21
- 🔴 **批268（Wave B / B3：批量嵌入落进生产对齐链路）**：这一件的"达标"轴与 B1/B2 不同 —— 它改**吞吐**不改检索语义，
  所以前后读数读的是 doc/s 与请求形状，⛔ 不是 999 条的 recall/nDCG（那两栏按构造不动：基准索引的向量出自 `jobs/bench_load.py`、
  查询嵌入走 `Embedder.embed` 单条档，本批两处都没碰）。两档实测（冷启动 3.4 s 一律付在计时器外）：
  ① **真生产 `run_tick`**（源 = 云机 `pms`，`_count` 现证 **20 条根文档**，写入本批自建临时索引）嵌入段 **2.82 → 0.57 s**、
  **7.1 → 35.37 doc/s**、整趟墙钟 **3.84 → 1.45 s**（20 条只有一片，所以 35.37 低于 bs=64 的稳态档，别读成折扣）；
  ② **1000 条同 seed 20261009** 逐条 **173.08 s = 5.78 doc/s** vs 批量 **14.55 s = 68.73 doc/s**（16 片）= **11.9×**，
  并真灌临时索引（借 `bench_load` 四道护栏：`guard_index` 拒写生产四枚 / 复用生产 `MAPPING` / `_bulk` 有 `errors=true` 就抛 / `_count` 新建档逐条相等）
  ⇒ `written 1000 / countAfter 1000 / countMatches true`。🔴 **B3 最大的静默风险 = 位置对应**：`/api/embed` 回来的 `embeddings`
  没有 id 可对账，错一位照样是 1024 维、照样过 `src_hash` 查重、ES 照样 201 ⇒ 用真 ollama 两法交叉：1000 条逐位余弦
  `ownCosMin/ownCosMean = 1.000000`（6 位）而交叉 `otherCosMax = 0.948515`，40 条 argmax 身份核对 `identityMismatch 0`；
  ⚠️ `exactEqualCount 0/1000` ⇒ 两档向量**不是逐位相同**（末位差），这条边界留着别当"完全一致"引。实现形状 = `Embedder.embed_many()`（`/api/embed`，
  一片 64 = 批252 最优档，⛔ 不是 Nacos 键）+ `embedding_job.py` 里**商品面与 `align_chunks()` 两处都改**（只改一处就是另一面照旧逐条）；
  🔴 **ES 写入段一行没动** ⇒ 新登记的墙：**61% 的后档墙钟在嵌入之外**（0.88/1.45 s）= 逐条 `PUT ?refresh=true`，
  `_bulk` 那一档 bench 侧早现证 270~355 doc/s（批261）⇒ 「B3b」归排期。三条既有契约逐条钉住：只 embed 变化集（第二趟 `batch_calls` 增 0）、
  模型与 dims 不动（批量档同样过 1024 闸）、**批量失败 ⇒ 一条不写、一条不删**（`gone` 排在批量之后，判据带"端点修好后同一份语料重跑该删的真删"的阳性对照）。
  判据 670 → **676**（+6 新条 + **10 处迁移**：旧档 `env.embed_calls == N` 改判 `batch_calls/batch_docs`，`embed_calls` 降级成绊线；
  假 ES 的批量档由 `fake_vec(text)` **按内容**派向量 —— 按位置派就永远验不出错位），变异六发逐发有牙（M1 反序 zip 红 2 / M2 摘条数闸 红 1 /
  M3 摘维度闸 红 1 / M4 退回逐条 红 8 / M5 摘分片 红 7 / M6 吞异常 红 4），复原 sha256 六发逐发相同。🔴 顺手抓到一处**工装缺陷**：
  `env` 夹具 `FakeEs(dict(PMS))` 是浅拷贝，而 `test_only_the_changed_product_is_reembedded` 就地改 `env.pms[2]['name']` ⇒ 改的是模块级种子行，
  后面测试的"我改了一条所以它该重刷"对照**静默恒真**（本批新判据第一次跑到 `embedded=1` 而非 2 才暴露）⇒ 改逐行拷。
  ⚪ 部署面口径：批量档依赖 `/api/embed`，老版 ollama 上对齐作业会**整趟 fail-loud**（有判据钉"不许自动退回逐条假装成功"）—— 这是刻意的。
  🟡 三条没实测：faq/comment 两面的真 ES 档、常驻 `--interval` 循环、末位差的 maxAbsDiff（恢复后第一条命令在 `logs/2026-10-10-批268-*.md` §5）。
  取证 `logs/2026-10-10-批268-批量嵌入落码-生产链路7.1到35.4doc每秒而位置对应关系实测钉住.md` + `docs/testing.md` §87 + `docs/api/ai.md` §22
- 🔴 **批269（Wave B / B4 第一格：`rrf_k` 十二档扫描 ⇒ 参数没落码，这是"量具有效 + 空间不够"的一格）**：口径、逐档读数与门槛判定进 **`docs/testing.md` §88**，过程与两处工装自伤进 **`logs/2026-10-10-批269-rrf_k十二档扫描-999条只动顺序而席位只变3条.md`**。三句话摘要：① 离线扫 k 成立且已双证（`baseVsReal` 0/999 + 真链路 `--rrf-k 3` 与 tier-3 逐格相同）；② `precision@10` 十二档逐字 0.6021，因为 `setChangedCases` 全网格只有 3 条（机理在 §88.2）；③ 最大涨幅 `longtail` +3.43% < 门槛①的 5% ⇒ k 保持 60，旋钮（Nacos 现有键配 3）归用户拍。⚠️ 下一格（B4 第二格 = 字段权重）**动手前先读 §88.2**：字段权重动的是 BM25 那一路的次序，与 `rrf_k` 同族 ⇒ 先用同一把尺量"席位批次会不会变"，⛔ 别指望 precision 会动。
- 🔴 **批270（Wave B / B4 第二格：商品面 BM25 字段权重 ⇒ 战役阶段1 第一次过门槛①并落码）**：口径、四档表与可信度三件进 **`docs/testing.md` §89**，过程与两处等价变异体假绿进 **`logs/2026-10-10-批270-*.md`**。三句话：① 权重在 BM25 请求体里 ⇒ 每档必须真发一次 ES（与 §88 的离线档不同族），四档 9 分 18 秒；② 摘掉三段 boost 后 `longtail` nDCG **+14.11%**、`crosslingual` **+9.07%**、最差护栏片 -0.21%，`setChangedCases` 351（对照 §88 的 3）⇒ 门槛① 第一次过线，落码 `FACES['product'].fields` = 扁平那份；③ `name^6` 反向把 `crosslingual` 打死 -31.31%，`no_category` 在 999 条上腿零变 ⇒ 记 🟡 不删字段。⚪ 下一格 B4-3（精排候选池）前置未变 = 把 L1 reranker 接进 `jobs/bench_eval.py:build_search`；战役阶段1 九项**还没齐**（本批交的是第 8 格），⛔ 不写「完成」。
- 🔴 **批271（Wave B / B4 第三格：L1 精排候选池 ⇒ 补上批72「没有量化」的召回宽度代价，落码收回 20）**：口径、逐档表与容量警告进 **`docs/testing.md` §90**，落码说明进 **`docs/api/ai.md` §14.2**，过程进 **`logs/2026-10-10-批271-*.md`**。三句话：① 前置两件同批交 —— 评测器接 L1 sidecar 的接缝（`build_search(rerank_base=…)`，缺省 `None` = 不装 ⇒ 与批261 起的基线逐字同形）+ 新量具 `jobs/rerank_pool_scan.py`（四把尺与批269 **import 同一性**；含 IO 并发，`concurrency 1 vs 4` 等价对照 **0 差**）；② 999 条同一份标注集：`pool=10` `longtail` **+42.10%**（`precision@10` 逐字不动 = 只换序、`setChangedCases=0`）、`pool=20` **+65.78%**（precision +2.28%、overall nDCG 0.7523 全场最高）、护栏最差 `crosslingual` -0.21% ⇒ 门槛① 过；③ **落码 10 → 20**（三处同数：`Settings.rerank_candidates` 缺省 / `parse_config` 的 `_int_or` 兜底 / `HybridSearch(rerank_pool=…)` 构造缺省 —— 反向于批72-补4 的 20 → 10），代价 = 侧车 `tookMs` N=10 256 → N=20 500（本机 int8 短文本；生产长文本档 🟡 无新读数）。⚠️ **池 ≥30 在评测并发 4 下 `ReadTimeout`/`circuit-open` 高发（503/999）⇒ 容量档不是质量档**。🔴 抽样噪声一次现证：108 条样盘里 `exact` 护栏 -9~-12%（看着会否决），全量下实为 +5.9~+9.5% ⇒ 判据只认全量表。判据 715 → **734**（+19），变异 11 发逐发有牙（含三处落码值的反向变异）、复原 sha256 全等；base 档 vs 批270 收口存档 **IDENTICAL**（999 条 perCase 差 0）。⚪ 下一格 = B5（`embedding_job.py:85` 改 `search_after`，解一万条天花板）或 B3b（生产写入改 `_bulk`）——按队列头取；战役阶段1 九项**还没齐**，⛔ 不写「完成」。
- 🔴 **批272（Wave B / B5：对齐作业读侧 `from/size` → `search_after`，解 §7.2 结构约束 2 的 1 万条天花板）**：口径、A/B 真现证与三条不变量进 **`docs/testing.md` §91**，运维行为面进 **`docs/operations/runbook.md` ④.6**，过程进 **`logs/2026-10-10-批272-*.md`**。三句话：① 四处读路径同批换齐（`fetch_pms` / `fetch_vector_state` / `fetch_vector_payload` / `fetch_chunk_state`，后者 faq/comment 共用、`sort` 由调用方按面给 `FAQ_SORT`/`COMMENT_SORT`）；② **A/B 真现证正打在整除边界上**（真 ES、基准索引恰 10 000 条）：旧实现 `RAISED … 超过 10000 条 ⇒ from/size 窗口上限`，新实现 `pulled=10000 count=10000 ok=True unique=10000`；另压页 7 的四面对账改造前后**逐条相同**（20/20/48/4）；③ `_search_all` 三条 fail-loud 不变量 = **sort 必传**（缺即拒、一条请求不发）/ **sort 键必须唯一**（`pms.id` 只读现证 cardinality == `_count`）/ **游标不许停滞**（否则死循环）。判据 734 → **739**（+5），变异 5 发逐发有牙（⚠️ 刻意**不**变异"停滞守卫"本身 —— 摘它真死循环、只有 subprocess timeout 才收；用同区域 M2"满页无 sort 值"覆盖）、逐发复原 sha256 全等、零等价假绿。⚪ 位置：结构约束 2（本文档 §7.2 第 3 条）**本批解掉**；约束 1 在甲案下不适用（基准索引不是对齐作业管的那枚）；十万条量级只差 **B3b（生产写入改 `_bulk`）** 那一格，归用户拍；战役阶段1 九项**还没齐**，⛔ 不写「完成」。
- 🔴 **批274（Wave B / B3b：对齐作业写入段换 `_bulk` ⇒ 42-44× 且可见性口径不变；用户「按推荐做」放行）**：口径、三档表与语义边界进 **`docs/testing.md` §93**，行为面进 **`docs/api/ai.md` §23** 与 **`docs/operations/runbook.md` ④.6**，过程进 **`logs/2026-10-10-批274-*.md`**。三句话：① 两处写段同批换齐（`run_tick` 与 `align_chunks`：`need` 的 upsert 与 `gone` 的 delete 合成一批、分片 `_BULK_CHUNK=1000`、写后显式 `_refresh` 一次；⛔ payload 的 `_update` 就地补齐没动）；② **三档真 ES 实测（1000 条）**：逐条 `PUT ?refresh=true` **51.9 doc/s** vs `_bulk` **2193 / 2270 doc/s（42-44×）**，可见性延迟 10 ms / 130 ms / **16 ms**（落码档）⇒ 挂 B3b"归用户"的那个 ⑤-4「≤60 秒可见」顾虑**由读数消解**；整 tick 对读（真 ES + 假源 + 假 embed）**24.75 → 0.87 s（28.4×）**、幂等档不变；③ 🔴 语义边界（⛔ 与 §22 别混着引）：`_bulk` 是**部分成功** —— `errors=true` 时前几条可能已写入 ⇒ fail-loud 抛（带失败条目）、已写的不回滚、失败的那些因 `src_hash` 未对上在**下个 tick** 重刷（自愈，判据带阳性对照）；「一条不写一条不删」仍然只属于**嵌入失败**那一支。判据 740 → **744**（+4；另**迁移 ~15 处旧断言**：`put_calls`/`delete_calls` 降级为绊线、主口径换 `bulk_calls/bulk_indexed/bulk_deleted` —— 🔴 关键迁移点：几条 `== 0` 断言在 bulk 化后不加 `bulk_calls == 0` 就是**恒真假绿**），变异 4 发逐发有牙、复原 sha256 全等。🟡 真 embed 的端到端档（1000 条真向量 / 生产真 tick）没跑 —— **内存门**（ollama 载模型 `os error 1455`，需 ~4-5 GB commit 空闲）。⚪ 至此 §7.2 结构约束 1（甲案下不适用）/2（已解）与 B3/B3b 全结，**十万条量级只剩"真跑一发"**。
- ⚪ **批275（Wave B / B6：查询改写接线的纸面方案 + 成本预估 ⇒ 九格"纸面那半"交完，真跑冻结等拍）**：方案全文进 **`docs/operations/query-rewrite-plan.md`**（docs/README.md 已索引）。三句话：① 全部现状带 file:line —— `rewrite_query()` 不存在（"先新写再接"）；A4 的检索式现状 = `build_query(prefs)` 只拼 scene+category（`shopping_guide.py:99-103`），检索（`cs.py:352`）在唯一那发流式 LLM（`main.py:978`）**之前** ⇒ "并进本轮 LLM"在本轮内不可能生效；② **三案**：A 回答发"结构化前缀"搭车（零新增调用、下轮生效，推荐主案）+ C 零 LLM 兜底（降级档）/ B 检索前加一发（本轮生效但与 D 定稿 :85"不额外加调用"冲突 ⇒ 要用户改口径）；③ 成本按项目口径**只报 token 不折金额**（`nightly_eval.py:21`）：离线批量 999 条 ≈ 60 万 token、A4 真流量 ≈600 token/轮；单价未实测（`plan/04`:78 探针⑥ 未结）⇒ 金额由用户按控制台填。待拍三点（选案 / 钱与日闸 / 若选 B 改 D 定稿口径）写在方案文末 §7。⛔ 本批零代码、零调用、零花费。
- ✅ **批288（Wave B / B6 落码：案 A 搭车 + 案 C 兜底，零新增 LLM 调用）**：改写产物 = standalone 检索式，**下一轮生效**。协议行 `<rewrite>…</rewrite>` 由 `app/agents/query_rewrite.py:HeadStripper` 截获（⛔ 不进用户可见流），存 `thread_id → (话题指纹, 改写式)`，**一轮有效 + 换题即丢 + 有界**；话题指纹只看 `category/scene`（budget 变不算换题）。出口唯一 = `shopping_guide.recommend(query_override=…)`，下游 `has_evidence`/归一/缓存键一字不破。三档降级：模型不按协议 ⇒ 缓冲到上限原样放行、本轮无改写；无缓存但有指代词且画像有话题 ⇒ `fallback_query` 补全；只吐协议行正文 0 字 ⇒ 复用批224 的降级话术（⛔ 不出空气泡）。判据 14+2 条、变异四发逐发有牙（口径 `docs/testing.md` §94，行为面 `docs/api/ai.md` §24），mall-ai 基线 **744 → 760**。⚠️ **仍冻结的是效果那一枪**：999 条批量改写 ≈60 万 token 跑「改写集 vs 原话集」（目标切片 `paraphrase`/`colloquial`，门槛照 §7.3 ①）⇒ 要花钱，含 A4 真流量的日闸值，归用户拍。
- ✅ **批289（B6 的前置件：多轮指代标注集 + 案 C 覆盖面，零成本）**：🔴 **先推翻一条效果前提**——现有 999 条集里带指代/省略词的行 = **0/999**、且整表**没有历史字段** ⇒ 纸面 §5 那一枪按它测不出 B6。本批造 `jobs/multi_turn_gen.py` → `evals/multi_turn.json`（构造即标注，72 条 = 正类 60 + 负类 12），顺手把案 C 补成两种形状（指代 / 「通勤的呢」场景省略）并加**换题守卫**（本轮抽得出的类目与画像不一致 ⇒ 回空；没这道守卫时 12 条换题负类有 3 条被旧话题污染）。判据 +6 ⇒ pytest **760 → 766**；变异一发有牙。⚠️ `cHitRate=1.0` 是构造集上的形状覆盖，⛔ 不是改写质量；真指标要拿这张表跑 `bench_eval`（ES + ollama，不要钱）⇒ 下一批。口径 `docs/testing.md` §95。
- ✅ **批290（B6 案 A 的真模型第一枪，花 CNY0.091 / 用户给的闸 CNY3.00）**：60 条正类多轮集上跑 `step-3.5-flash`，**协议遵守率 56/60 = 0.9333**、0 错、token in/out 7,750/40,739、闸未触发（`--max-cny 3` + `--max-calls 60` + 单发 `max_tokens 1200`，发前估 + 记账那刻再判）。🔴 同一枪也**否掉了我自己定的判据**：`goldRewrite` 是机械拼接串 ⇒ 模型交回自然话术，**字符串相等恒 0**（`aEqGold=0`、与 gold 平均字符重合 0.3276）——是量错东西，不是模型没改对。⇒ 案 A 的效果只能靠**检索指标**裁（`aQuery`/C/gold 三种输入跑 bench 索引比 nDCG@10、precision@10，**不要钱**，要 ES+ollama），已列 `next_run_hint` ①。另现证一条纪律：`max_tokens=200` 时 3 发探价全部静默回空正文（推理吃光预算，`app/llm.py:65` 那条坑）⇒ 工装加 `truncated-empty` 且该档不进分母、缺省抬到 1200；极端读数（如「0 遵守」）第一动作是怀疑工装。钱闸另加 6 条离线判据（假 LLM）⇒ pytest **766 → 772**。口径 `docs/testing.md` §96。
- ✅ **批291（B6 效果枪·零花费：四档跑同一张 bench 索引 => 优先级按读数翻案）**：59 条正类 × `raw/c/a/gold` 四档（`bench_eval --bench-index ai_bench_product_vector --k 10`，⛔ 不开精排、`skippedEnv` 全 0、预登记 `bench/out/mt/PREREG.md`）：**`raw` nDCG@10 = 0.0000（59/59 全零）=> 洞是真的**；**案 C = 0.0950 / precision 0.1085 与 gold 逐值相同**；**案 A = 0.0582 / 0.0729，总体相对 C -38.7%**（只有 `ellipsis` 档微超 +0.0064；协议命中 56 条子集复算仍 0.0586 => 不是那 3 条拖的）。⇒ `shop_node` 取值顺序改成 **C 先、A 后**（A 缩到「画像里没东西可补」那一档，零新增调用故不删），判据 +2、变异一发（换回 A 先 => 1 红）⇒ pytest **772 -> 774**。⚠️ 两条口径同记：① `gold`/C 锚点本身词面友好 => 这一枪偏袒 C，A 的「更自然」要人工/LLM 评判才量得出（另一笔钱）；② 预登记的「涨 >=5%」写法在 `raw=0` 的档上**不可定义**（除零）=> 从 0 起的档只报绝对差。口径 `docs/testing.md` §97、契约 `docs/api/ai.md` §24。
- 🔴 **批292（用户拍板落账 · 零代码）把 Wave C 三批排进了批次链**：战役 **C1（六段分段延迟 P50/P95/P99）= 批293**、**C2（nightly 打印面现证 ⇒ 结掉挂了 11 批的批250 那个 🟡）= 批294**、**C3（零结果率与降级率进观测口径 ⇒ 三格全 ✅ 后在本节勾「阶段1 完成」）= 批295**。⛔ **本文件不复制细则**（简报门槛一条条抄进来必然过期）：每批的环境、判据、花费与「缺任一档不算完」的条款只在 **`plan/09` §5 那张十二批链**里，队列 `next_run_hint` 指回它。同时两笔授权入账：**D92**（数据库操作执行权下放给会话，闸门 = 备份先行四步硬序；范围 = 只对 `mall-dev` 这一目录）与 **D93**（驱动器改成「一批收口即开下一批」，⛔ 不再按小时起槽）。
- ✅ **批293（战役 C1 · 分段延迟 · 花费 0）**：六段 P50/P95/P99 落进 `docs/operations/ai-stage-latency.md` 与档案 `mall-ai/bench/out/stage_latency.json`（250 案等距抽样、九档各 27~28 条、`skippedEnv=0`、每档 `n=249`，本机 ES 8.12.0 + 本机 ollama + 本机 L1 sidecar）。🔴 结论四句：① 装精排后整趟 P50 **198 → 1,463 ms**，其中 `rerank` 段自己 **1,149 ms**（占增量 91%）；② **候选池 10→20 几乎不要钱**（对照档 190.9 ms，比窄池还低）⇒ 池宽不是成本，这点是加第三档的唯一理由；③ 不装精排时 **94% 在嵌入头**（186/198 ms），ES 两路 ~11 ms、归一与融合是微秒级 ⇒ 想压这一跳去调 ES/RRF 没有用；④ 冷启动单列 **10,699 ms**（`embed 2,663` + torch 载入与 int8 量化 `rerank 8,010`），`ollamaResidentBefore=[]` 是它真冷的证据。判据 8 条 + 变异 5 发逐发有牙（M1 计时串味 ⇒ 2 红）⇒ pytest **774 → 782**。🔴 两处工装自伤当批抓到并重跑：第一枪**取前 250 条** ⇒ `price` 那 110 条一条没进（改成等距 `--stride 4` 重跑，旧档案留 `.qoder-tmp/b293/stage_latency-run1-BIASED.json` 标 ⛔ 不许引用）；三档案集不同（`n` 249/250/250 ⇒ 改成每档都剔冷启动那条）。⚪ 两处留给用户：精排与嵌入的共租效应（ON 档 `embed` 289 vs OFF 档 178 ms）、与批252 那枪嵌入 +30% 的原因（都没量）。⛔ 本批零生产代码改动（`app/` 一行没动，判据 ⑧ 用源码守卫钉住）。
- ✅ **批294（战役 C2 · 成本打印面活体对账 · 真模型 19 发 / 20,827 token）**：简报点名的四档**逐字命中** `text2sql 2 / comment_analysis 2 / rerank_l2 1 / insight 2` ⇒ **批250 那笔挂了 11 批的 🟡 转 ✅**（勾的依据只有「打印面出现」这一条，⛔ 不是分数好看）。🔴 逐发对账：枪日志 completion 2xx **19 发** == 打印面逐档相加 **19**（`无usage=0`）—— 对照批249 那枪的 17 vs 12（缺的正是快照外那 5 发结构化调用）⇒ 时机缺陷闭。成本结构一格新读数：**`judge` 一档 10,687 token 占 51%** ⇒ 评估侧自己的开销是 nightly 最大的一格。两条红照实记：`t2s-product-top-price-1` = `PlannerUnavailable: empty-generation`（与批290 现证的 `truncated-empty` 同族，那一路的 `max_tokens` 没跟着提）；`chat-policy-1` = 裁判没给 JSON ⇒ 进 `unscored`（8 条案里有 1 条压根没打分）。⚠️ `insight-search-1 mean=2.25` **归环境不归产品**（本批按最小必要集没起 Java ⇒ 类目词表空 + FAQ 整行超时退回片段）。判据 +1（`test_22` 钉「打印晚于结构化段最后一处」，锚点取 `rindex`；变异 M6/M7 各 1 红、复原 sha256 逐发相同）⇒ pytest **782 → 783**；口径入册 `docs/api/ai.md` §26、读数 `docs/testing.md` §99。⛔ 端到端没加量（smoke 仍 8 条 = `chat 4 + insight 2 + marketing 2`，结构化 5 条），⛔ 没改 `.nightly_runs.json`（当日 marker 由程序自己加）。
- ✅ **批295（战役 C3 · 零结果率/降级率进观测口径 · 目标零花费但超发 5 发，见下）**：**a) 取法** = `mall-ai/jobs/problem_stats.py` 一条命令按原因分类计数（账本六档 + 每轮日志的 `finish=` + 检索行的 `rerankApplied=/rerankReason=`，后者是批295 给 `app/main.py:410` 那行补上的观测位）；**b) 实证** = `probes/p14_fallback_observability.py` 十一相位把**每一类真造一次** ⇒ 账本六档（含此前无法造的 `graph-error`）+ `shop-not-found`/`policy-not-found` 两个零结果码 + `rerankApplied=false` **全有活体读数**（逐档表在 `docs/operations/ai-fallback-observability.md` §3：降级率 6/20、零结果率 4/20、`hit=False` 12 轮 vs 答案层零结果 4 轮）。🔴 **三对不许混的口径落档**：① `policy-not-found`（头与帧都假 = 按设计答不出）≠ `policy-channel-unavailable`（两边都真 = 通道断）；② `X-AI-Fallback` 与 `done.aiFallback` **同义有边界** —— 头发得出去的四档同真，`llm-empty-reply`/`mid-stream-error` 两档**头补不了而帧为真** ⇒ 率按帧算、告警按头算；③ 简报点名的混读风险已现证分离：评测器 `noanswer=0.0` 说的是**检索层给了候选**，克制发生在 `has_evidence`（`mall-ai/app/tools/faq_tools.py:73`，🔴 不在 `app/agents/` 下）与 `card_items`（`app/agents/shopping_guide.py:174` → `cs.py:386`）两层。判据 10 条 + 变异四发逐发有牙（1/2/1/1 红、复原 sha256 全等）⇒ pytest **783 → 793**；零 Java ⇒ 门禁 **434** / IT **279** 照引。⚠️ **零花费目标没守住**：闸只换 `state.llm`+`state.llm_no_retry` 仍剩 `run5`/`run6` 各 1 发公网 200（落在 `plan=fixed` 的导购轮、logger `httpx2` ⇒ 装配期抓住旧客户端的对象换不掉，⛔ 归属未查清、usage 未回填），加加 `run3`（加闸前）3 发 693 token ⇒ 本批合计 **5 发超支**，如实入册并写进恢复后第一条命令。
- 🔴 **战役 Wave C 三批（C1=批293 / C2=批294 / C3=批295）到此三格全 ✅ ⇒ 勾「AI/RAG 战役阶段1 完成」**。⛔ **剩下的都要用户拍**：10 万条规模的重灌与复测、端到端判据加量（现行 8 条 smoke + 5 条结构化，用户 10-09 已裁"零花费先行、维持 8 条"）、线上真实流量评测（这台机没有真流量 ⇒ 一切"率"都是工装自打的 20 轮口径）。另三格留给后续批：`rerankApplied=true` 的本机现证（要起 L1 sidecar）、`turn-degraded` 里"精排坏了 vs 没装"的可分性（要给账本行补一个现有码的字段）、`run5/run6` 那两发公网的客户端归属。- ⚪ `noanswer=0.0`（111 条「该说没有」的查询在**一万条与 20 条两档上都没克制**；`retrieval_metrics.py:84-90` 的方向与 recall 相反）与标注封顶无关，是真的产品形状；而召回侧刻意不设分数下限是拍过的口径（§6.5②③、`docs/api/ai.md` §9 卡过"拿 RRF 分当阈值"）⇒ 归"用什么当克制判据"那一拍，⛔ 不由实现方自证。

## 8. 归档 v3.0 计划里那「16 条没做」的分诊（2026-10-09 分诊轮 · 逐条对过现码）

**起因**：用户拿 `plan-archive/_archive/2026-09-19-AI能力实施计划.md` 逐条对码，列出 16 条「计划里有、代码零命中」，令「都开始做吧」并要求先给处理方案。
**结论先摆**：16 条里**只有 6 条是真欠账**，其余是「已用别的形态交付」或「被 D43/D48/D74 明确改判」。一张表一个轴：每行给**现码事实（带 `文件:行号`）**与**去向**。

| # | 归档稿那行说什么 | 现码事实（一手位置） | 判定 | 去向 |
|---|---|---|---|---|
| 1 | `AI_CHECKPOINTER` 开关 + prod 档 `AsyncPostgresSaver`（:78,247,394） | `app/checkpoint.py:19` `BACKEND="sqlite"` 硬编码、无开关；`requirements.txt` 无 `langgraph-checkpoint-postgres`；`.venv` 里 `psycopg`/`psycopg_pool` 零命中 | 🔴 **不是"评估后否决"，是那一档没执行到**；且换后端此刻买不到能力（见下"四个面"） | ✅ **批256 已改判并交付**：真待办不是换后端而是**保留期**（`app/retention.py`，缺省 30 天；12 条判据 + 六发变异逐发有牙）；换后端那半留在纸面 —— `docs/operations/dba-execution-package-ai-checkpoint-postgres.md`（⚪ 未执行，四条 blocker 各有确定解法）+ **D86**（三条触发条件） |
| 2 | 三档模型路由 `get_llm("fast/standard/heavy")` + `app/deps.py`（:243） | 无 `deps.py`、无 `get_llm`；全进程 2 枚 `LlmStream` 同模型只差重试策略（`main.py:138,143`，D75）；成本分层已由 **bge-m3 本地嵌入 + L1 cross-encoder sidecar + 云端 L2 五道硬闸**这套形状承担（D48、`retrieval/rerank_l2.py:93-121`） | ⚪ **已换形态**，"三档"这个词不再有指代物 | 登记触发条件：出现按延迟定价的批处理口，或 L2 那五道闸要按调用方分档 |
| 3 | 交接契约 `current_agent` + 防环 `next_agent in agent_path` + `hop_count>=2` 停止移交（:135） | `current_agent`/`next_agent` 全仓零命中；`hop_count` 只有初值（`state.py:32,60`），生产图单跳；`agent_path` **每轮重置**（`cs.py:140-141`）是审计读数不是防环；实际刹车是 `ask_retry < MAX_ASK_RETRY(5)`（`cs.py:278`） | 🟡 **契约先行死重**（字段进仓、守卫没进） | ✅ **批258 已交付**：`hop_count` 从死字段变活（`classify_node` 在真改道时 +1、饱和在 `MAX_HOP=2`；`route_after_classify` 到顶先把挂着话题收掉）。⚠️ `MAX_HOP=2` 是代定待追认。原稿的 `next_agent in agent_path` **没照搬**：`agent_path` 刻意每轮重置（本轮路径审计读数），跨轮刹车由 hop 承担 —— 理由与代价记 D88 |
| 4 | `interrupt` + `resume` 续答通道（含「改道也走 resume」）（:135,231,298） | `interrupt`/`Command` 只在 `probes/p4_interrupt_reinvoke.py`（探针只打印不断言 ⇒ **三格读数不在仓里**）；`ChatBody.resume`（`main.py:90`）只进一行日志（`main.py:710`），从不进图（唯一 `ainvoke` 在 `main.py:725-730`，载荷里没有它）；现接续=「再 invoke 一次 + 规则表续问」（`cs.py:138`） | 🔴 **真欠账** | ✅ **批258 交了一半、另一半按证据改设计**：`ChatBody.resume` 真进图（先探再投的结构化续答通道，只在装了 checkpointer 时才探测），⛔ 不新增 configurable 顶层标量键（探针④ 实测标量会进 metadata）；`interrupt()` **不做** —— 探针现证挂起时节点不 return ⇒ `pending_topic`/`ask_retry` 都不落盘，会打断既有追问接续与 `MAX_ASK_RETRY` 刹车。四条读数与推翻条件记 **D88** |
| 5 | LLM `rewrite_query()`（:265,85） | `app/retrieval/normalize.py:3` 就是那句「移出 A2」的**记录本身**，函数不存在；热路径是 174 行规则化归一（NFKC/价格表达/中文数字/词表最长匹配，`tests/test_retrieval_normalize.py` 22 条） | 🔴 **真欠账，但属 RAG 战役件** | 归 **§7.3 阶段1**（本表已把「已有未接」改成正话）；⛔ 不在本轮抢那一格 |
| 6 | 会员画像只读口 `/internal/member/profile`（消费统计/标签/浏览记录进 prompt）（:150,164,308） | Java 注册的内部口里**没有任何 `/internal/member/**`**；实际是白名单 3 键偏好表：`java_client.py:167-179` ↔ `InternalAiPreferenceController.java:31,38,45`，消费在 `memory/preference.py` → `cs.py:262,272`；画像值**刻意禁入 State/checkpoint**（`state.py:10`） | ⚪ **已换形态**（且比原设计更窄：只 3 个键、身份只从票来） | 无（重新打开的条件：要做跨域画像聚合 = 先解 §3.4 红线第 4 条） |
| 7 | 风险 LLM 复核归因 `risk_agent.py` + MQ 异步（:346） | `app/agents/` 只有 `cs.py`/`shopping_guide.py`；`risk` 在 mall-ai 里**1 次命中且是注释**（`main.py:617`）；真引擎在 Java：`portal/risk/RiskRuleEngine.java:25-69`（抬头明令「⛔ 不调 LLM、不上网、不查库、不碰 Redis」）+ `RiskEventRecorder` + `ums_risk_event`（T-56）；异步那半被 afterCommit HTTP 取代（D53/D54） | ⚪ **已换形态 + 原设计被安全口径否掉**（同步路径上放一次 LLM 归因 = 把 <5ms 的拦截变成一次网络往返） | 登记触发条件：风险事件量到需要离线归因批次 |
| 8 | 营销推送文案 `generate_push_message`（:359） | 零命中；已交付的是券方案 `chains/marketing.py`（`Proposal:75-89`、全或无校验 `:138-173`、⛔ 百分比券因 `sms_coupon` 无存储位而拒绝 `:40-44`）+ Java 确认后才落库（`AiMarketingController.java:45,54`） | 🟡 **半件已交、半件没排**（券 = 已交；推送 = 无渠道） | 纸面件：推送要先有"发给谁/走哪个渠道"的**业务件**，不是先写 prompt |
| 9 | 评价回复建议 `POST /comment/reply-suggestion/{id}` + `suggested_reply`（:326,327） | 两侧全零命中（`replies` 命中的是 `cs.py:173-211` 的**回复计划**，同名不同物） | 🔴 **真欠账** | ✅ **W4 / 批259 已落地**：三跳只回文本**不落库** ⇒ 零 DDL；`suggested_reply` 那一列不做（业务若要「建议留痕」该另建表，触发条件记在 D89）。判据 12（mall-ai）+ 6（portal）+ 4（admin）+ 4（前端）条，六发变异 HG1~HG6 逐发有牙 ⇒ 门禁 424→**434**、pytest 594→**606**、前端仓 198 条全绿；口径见 `docs/api/ai.md` §17 与 `docs/testing.md` §78 |
| 10 | 可疑评价识别 `is_suspicious`（:322） | 全仓零命中；T-54 那六列实际是 `ai_sentiment/ai_aspects/ai_keywords/ai_quality/ai_model/ai_analyze_time`（`upgrade-t54.sql:23-28`、IT 夹具 `MallMysqlContainer.java:37`）；原稿的 `ai_tags/ai_summary/ai_analysis_status/ai_analyzed_at` 也各自换了落法 | 🔴 **真欠账，且卡持久化**（六列没有"可疑"位 ⇒ 第 7 列 = DDL） | ✅ **批257 已交付**：`SUSPICIONS` 六值有界面 + 面内校验（面外值/缺字段 ⇒ `NULL` = 没判定，⛔ 不回落 `normal`）+ Java 写回 + 第七列**已在云机 dev 库执行**（备份→ALTER→验证→删备份走完，见 D87）。⛔ 全程不挪用 `ai_quality` 顶替（把「质量低」读成「刷单」是语义错误不是便宜）。✅ 读面已由批259 补上（`PmsCommentWithAi.aiSuspicion` + `dao/PmsCommentAiListDao.xml` 列清单 + admin-web 列表 popover 的「可疑」一行，🔴 null 显示**未判定**、⛔ 不显示「正常」）；剩余尾巴 = IT 复证待 Docker 起|
| 11 | Java SSE 透传 `AiChatController /member/ai/chat/stream`（:287） | 该类零命中；真实链路 = 网关静态路由 `mall-gateway/application.yml:55-62`（`uri: http://127.0.0.1:8000`、`Path=/mall-ai/**`、`StripPrefix=1`）+ Java 只发票（`AiTicketController.java:24,33`）；🔴 **归档稿 `:287` 自己就订正了「Java 侧不得按 Agent 拆 Controller」** | ⚪ **原设计被否**（把路由知识复制进 Java = 第二套真相） | 无 |
| 12 | CI 流水线 `.github/workflows/ci.yml`（:371,378） | 无 `.github`/`.gitlab-ci.yml`/`Jenkinsfile`；但三件工装齐全：`pytest.ini` + 37 枚测试模块（445 个 `def test_*`，基线现值读队列 `baseline_mallai_pytest`）、夜间 `jobs/nightly_eval.py`（LLM-as-Judge + 成本账）、9 枚 `probes/` | 🔴 **真欠账 = "没有自动触发"，不是"没有测试"** | 纸面件：`docs/decisions.md:246`、`runbook.md:296` 已明写"CI 侧扫描待接入"；**等有可信 runner 再写 yaml**，现在写就是不能跑的假件 |
| 13 | 单用户级限流 RPM（:372,379） | 现有两族闸全是**进程级**：`cost.py:99-110` 两条告警线（总 token / 每能力调用数，**只 WARNING 不拦**）+ `rerank_l2.py:93-121` 五道硬闸（只作用于 L2 那一步）；按会员的档位零命中 | 🔴 **真欠账**（花钱的口子没有"某个人一秒问几次"这一档） | ✅ **W1 / 批255 已交付**：`app/rate_limit.py`（进程内 LRU 桶 + 惰性滚窗 + 返回 `Decision`，形状照自家 `rerank_l2` / `cost`）；闸位在 `/chat/stream` 与 `/retrieval/insight` 的**票门与 scope 门之后**（⛔ 没验完票就拒 = 把限流变成"枚举谁在册"的口子）；🔴 键 = **`member_id`** 而不是 `session_id`（依据 `AiTicketService.java:74` 每次发票都 `UUID.randomUUID()` ⇒ 拿会话键当身份等于免费重置）；拒的是**真 429 + `42901`**（D18 早给这档留了码位）。缺省 20/min（代定待追认，两键可配），17 条判据 + 六发变异逐发有牙 ⇒ pytest 549→566。⚠️ 生效半径 = **每 worker**（多进程各算各的；要跨实例共享计数器 = 另一张牌，触发条件记 D85） |
| 14 | `Dockerfile`/`.env.example`/`README.md`/`pyproject+requirements.in`（:179-184,87） | `mall-ai/` 顶层只有 `requirements.txt`（手工逐行 pin 带理由）+ `pytest.ini`；`.env.example` 的角色由 `config.py:43-48` 的 `ENV_KEY_SOURCE` 在代码里承担；非密钥缺省值在 `config/ai/mall-ai-dev.yaml` | 🟡 **与 D77 定的常驻形态（独立进程 + systemd/NSSM）冲突**，且文档已明写"没有 workflows/没有镜像" | 纸面件：真要进多机/编排时再议，第一枚 Dockerfile 得和"本机 Docker 只归 Testcontainers"一起复议 |
| 15 | A3 验收「SSE 中途 token 过期 ⇒ 自动续签 / 降级无状态」（:281） | mall-ai 只有**过期信号**：`main.py:78` `40101`（真 401 + 该码 = 票要重换，不是登出），且**流内不再鉴权是刻意的**——身份已在 `grant`、`thread_id` 由票定（`main.py:697`），票过期打断不了在跑的流 ⇒ **危险源被设计消除**；自动续签在**客户端**：`mall-app-web/src/apis/ai.ts:315-316,342-349`（重换票并**只重发一次**） | ⚪ **换了形状**（服务端无状态模式确实没有；现有降级档是 `PortalUnreachable`→200+`X-AI-Fallback`，`main.py:664-681`） | 已登记的自签票接进票链（`:151`、`:177`）才是那条真尾巴 |
| 16 | 组 C 环境档（中间件 + mall-ai(Postgres) + observability 的阶段四验证）（:389,394） | 无 mall-ai 的 compose 文件（只有 `document/docker/docker-compose-{app,cloud,env,observability}.yml`，里面 `mall-ai`/`langfuse` 零命中）；observability 那半**是活的**：`langfuse>=4.15.4,<4.16` + `app/langfuse_report.py`（root/子 span/degraded 分）+ 同形 `traceId` 进契约；"组C"这个词在 `logs/ plan/ docs/` 里零命中 | ⚪ **那一档从未存在过**；现运行时形态 = 云机中间件 + 本机只跑 JVM/前端（AGENTS §3.9） | 随第 1 条一起复议，不单独补 |

**四个面（第 1 条的判据，也是"为什么换 Postgres 买不到能力"）**：「侧车是单实例」这个假设同时坐在 ① SQLite 快照 ② 进程内检索缓存 `retrieval/cache.py` ③ 进程内成本账 `cost.py`（"别 new 第二枚否则长出第二本账"）④ SSE 长连接。**只换第①个仍然是一个 worker**。要付的：第 8 件有状态中间件（本机唯一那枚 PG 属 langfuse 栈、AGENTS §2 禁碰）、Nacos 多一枚凭据、saver 自建表撞零 DDL 纪律、画像哨兵与跨轮恢复判据全部重跑。规模侧一手读数：10 天流量 = 675 条 checkpoint / 2441 条 writes / **3.0 MB** ⇒ 这种事务量本机文件比一跳隧道更快。
🔴 **checkpoint 这块真正的待办不是换后端，是保留期**：`checkpoint.py` 全文 35 行**零 ttl / 零 purge / 零 VACUUM**，而快照里存着 `user_text` 与 `grounding.text`（渲染后的订单事实：单号/实付/时间，`state.py:38-40`）。作为 gitignored 的本机文件可接受，**一旦进共享库就变成无界 PII 存储** ⇒ 保留期必须排在任何后端搬迁**之前**（做完之后换后端的理由更弱）。

**若多实例成真，推荐 MySQL 不是 Postgres**：同业务库引擎、既有 DBA/备份/凭据路径、与 `ums_member`/`oms_order` 同库可 JOIN；代价是 LangGraph **无官方 MySQL saver**（要么探社区包，要么手写 `BaseCheckpointSaver`）。

**换后端四条 blocker 的确定解法**（落成 `docs/operations/dba-execution-package-ai-checkpoint-postgres.md`，⚪ 未执行）：① 开关进 `OPTIONAL_KEYS` 且做成**枚举**（拼错当场 `ConfigError`，`redis` 值显式拒——那句 FLUSHDB 双杀的理由由开关自己执行）；② DSN 进 `ENV_KEY_SOURCE` 当第 5 枚 env-only 锁，`config.py:233-236` 那条"dataId 里带敏感键 ⇒ 拒绝启动"的反向守卫会自动覆盖它；③ **零 DDL 由代码形状保证**：`langgraph-checkpoint-postgres` 3.1.2 里 PG saver **没有任何内部 `setup()` 调用点**（SQLite 那侧有 5 处，`aios.py:360/452/530/583/636`），所以"永不调 `setup()`"是一条可 grep 的断言，建表交 DBA 按那份 MIGRATIONS 原文执行；④ 启动期一次 `to_regclass` 只读核对 ⇒ 表不在就**起不来并指到变更单**，⛔ 不把"没建表"演成"图坏了"（今天那形状会被 `main.py:731-741` 兜成 `X-AI-Fallback` 误归因）；另加 `_dsn_host()` 而不是复用 `config.py:187` 的 `_host()`（后者会把 DSN 里的 `user:password` 整串切进 `/health` 与启动日志）。

⚠️ **批次号口径**：本线 W0..W5 取 **批254~批259**；§7.3 那张表里原写 254/255+ 的槽位号**按队列 `cursor:` 现值顺延**（真值只认 cursor，不认这张计划表——这是 §1 第一行的口径）。
