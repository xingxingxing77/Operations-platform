# 分计划 04 · AI 能力（M4）与 RAG 档位定稿

> **入口**：`plan/README.md`（计划目录）。**本文件只管一件事**：AI 那条线的门禁、红线、RAG 四格拍板与六条判据。🔴 `plan3_entry: false` ⇒ 未开工。
> **来源**：由原总纲 v2.10 逐字拆出（§6 M4 门禁与红线（193~214 行）+ §6.5 RAG 定稿（215~284 行）），**内容未改写**；行号是拆出时的原文件位置，用于对账。
> **改动规矩**：动本文件的排期/判据/口径之前先读 `plan/README.md` 的「维护规矩」；台账（`logs/`、`docs/decisions.md`、`plan/automation-queue.md`）与本文冲突时**以实测与台账为准**并回头改本文。

> **展开件**：AI 前端的可见面契约（SSE 载荷、卡片类型、三仓令牌）在 `plan/04a-AI前端详细设计.md`，那是本分计划的设计正文，不是独立计划。

---

## 6. M4：AI 能力（原第三部分）的门禁与红线

**门**：`plan3_entry: false`（用户 09-22 12:09 亲手关，人工排期）。开工判定还看队列铁律 17 的四个硬条件与 `plan-archive/designs/REVIEW-ai-plan-v3-gate.md`（结论「修正后可开工」，是否成立由你判）。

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
6. **证据不足不编**：top-1 分数低于阈值或命中 0 条 ⇒ `aiInsight` 输出固定话术、**不生成推荐理由**。（v1 稿完全没有这条，是本轮补的。）
7. **召回侧的"宁多不漏"要能被证伪**（🆕 随 ③-b 补）：两半，都是结构不变量而不是"看起来对"——
   ① **单调性**：同一 query 在 `num_candidates=50` 与 `=500` 各跑一次，kNN 命中集**允许变多、不许变少**（少了说明余量没生效或被截断）；
   ② **两路必须真的不同路**：造一条**只有语义能命中**的 query（选一个标题里没有该词、但类目/属性语义相近的商品，例：标题无「跑步」的防水耳机），断它在 kNN 命中 **且** 在 BM25 单路 0 命中 —— 两路结果集若逐位相同，则 kNN 那一路等于没接，**RRF 融合是假的**（🔴 阳性对照，别用"跑通了"当证据）。

### ⑥ 本轮批复夹带出来的三处连带改动（不是背景说明，同批落）

1. 🔴 **「零计费」口径作废**：§6 末行与 `Plan-humun.md` §15 那句「本机全走 Ollama，无外部 API 依赖 ⇒ **不做按 Agent 分账**（没有对账对象）」被"接入云端"直接推翻 —— **现在有对账对象了** ⇒ 按能力/按 Agent 的成本分账从"否决"升为 **M7 验收项**。
2. **D23 状态翻面**：它的前提是「rerank 缺模型 ⇒ 交付 RRF + 默认恒等实现」。缺模型这一条现在有两条解（本地 cross-encoder / 云端 listwise），**恒等实现不再是终态**；D48 记此变更，D23 原文不删（它是当时的真实读数）。
3. ~~**FAQ 内容生产是档 A 欠账**（只有你能定）~~ 🔴 **09-24 04:4x 本条整条作废（旧稿原文附后，一字未删）**：**12 条文案已在 09-23 18:4x 回收并按 §7 判决放行主体** ⇒ 内容生产这件事**不再卡在你手上**，本项已从 `plan/05` 档 A 出账。🔴 **A2.0 的欠账口径随之改写 = 「语料已到手，缺落库工装」**：① 规格文件 §7「落库前必改清单」6 条落完；② 新文件 `document/sql/upgrade-cms-help.sql`（只有 INSERT、零 DDL）；③ `MallMysqlContainer:29`／`AdminItMiddleware:53`／`SearchItMiddleware:46`／`ContainerSmokeIT:105` **四份**独立清单各点名一行（🔴 旧稿写「三处」已被 §7 现证推翻）；④ admin 侧 `CmsHelpController`/`CmsHelpService`（现零）+ 后台页；⑤ 切块 + embed + upsert。｜旧稿：3. **FAQ 内容生产是档 A 欠账**（只有你能定）：`cms_help` 表和字段都能用，但**政策/售后文案谁来写、写几条**不是代码问题 —— 已登记 §5 档 A。后台 CRUD + seed 数据**属"只缺我方实现"**，排进 A2.0，不占你的口径。

---

## 6.6 M4 前置底账（2026-09-28 现查 · 🔴 门仍是 `false`，本节只回答"一开工要面对什么"）

> 三条裁定已进 `docs/decisions.md` **D68**：落点＝本仓 `mall-ai/`（不进根 pom 的 modules）、**Langfuse 排到最后**、`done.traceId` 临时由服务端自生成（字段不动）。本节是**读数底账**，不是新决策。

### 6.6.1 现状五条（全部一手，2026-09-28 量）

| # | 查什么 | 现证读数 | 一开工意味着 |
|---|---|---|---|
| 1 | Java 侧换票端点（§6 冻结契约第一行） | `grep -rn "member/ai/ticket\|AiTicket" --include=*.java mall-portal/src/main` = **0 命中** | 批66 要在 `mall-portal` 新写 `POST /member/ai/ticket`（带登录态、`expiresIn:300`、服务端权威 `sessionId`、票只存内存） |
| 2 | 网关 AI 路由 | `mall-gateway/src/main/resources/application.yml` 里无任何 `ai` 路由；白名单（`:62-93`）**不含** `/mall-ai/**` | 批66 加静态 `uri: http://127.0.0.1:8000` + `Path=/mall-ai/**` + `StripPrefix=1`（B-F4）；⚠️ 白名单不含 ⇒ **只带 `X-AI-Ticket` 的真实行为还没量过**（§8.1 待验 4 至今是 ❌），这格必须先取读数再定前端 token 装配 |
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
