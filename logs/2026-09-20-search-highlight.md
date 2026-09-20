# 2026-09-20 · 队列 Q3：阶段五搜索增强（spike → 分词 → 高亮）

时间基准：本机 +08:00，`date` 实测 16:40 开工、17:12 收尾取证。相关提交：见文末「相关提交」。

---

## 1. 五步 spike 跑绿，并暴露「高亮静默丢失」的真坑【已修并实测】

**现象**：按 `document/es/` 三个文件（本轮新建，目录原本不存在）建临时索引 `pms-spike`、bulk 写 3 条中文商品、跑与业务同形状的 `function_score` + `highlight` 查询 —— **命中数正常（3）、分值正常（17.0），但响应里根本没有 `highlight` 块**，也不报错。

**排查过程**（逐层剥，每层只改一个变量）：
```
# 先证文档在、分词在
GET /pms-spike/_count                                   → count=3
GET /pms-spike/_search {"query":{"match_all":{}}}        → 3 条，中文名正常返回
POST /pms-spike/_search {"query":{"match":{"name":...}},"highlight":{"fields":{"name":{}}}}
                                                        → 3 条且片段正确 <em>小米</em>… ✅
# 说明 bulk/mapping/分词器都没问题，坑在查询形状。继续二分四个可疑参数：
pre_tags/post_tags + fragment 参数  → 高亮正常
number_of_fragments/fragment_size   → 高亮正常
sort: [{"_score":"desc"}]           → 高亮正常
把主查询换成 function_score(只有 functions[].filter) → 高亮消失 ← 锁定
```
**根因**：ES 高亮器靠**主查询的检索词**决定标哪些 term。`EsProductServiceImpl.search()` 的主查询是 `function_score`，打分全在 `functions[].filter` 里，**顶层没有 query**（等价 match_all）→ 高亮器拿不到任何 term → 整块 highlight 被静默丢弃。

**解决方案**（两条候选都做实测再选）：
- 方案 a：把主查询改成 `function_score.query = bool.should[name/subTitle/keywords]` → 分值从 `17.0/17.0/17.0` 变成 `56.4/6.92/6.92`（**相关度回归**），而且高亮**依然没出来** → 否。
- 方案 b：主查询不动，给字段单独指定 `highlight_query` → 分值与改动前逐条相同，片段正确 → **采用**。
- 顺带证伪一个凭猜写法的字段名：`highlight.query` 在 ES 8.12 直接被拒 `[highlight] unknown field [query]`，合法的是 **per-field 的 `highlight_query`**。

**解决后效果**：spike 五步全绿（mapping 落 `search_analyzer` → `{'type':'text','analyzer':'ik_max_word','search_analyzer':'ik_smart'}`；bulk `errors=False statuses=[201,201,201]`；查询 `total=3` 且三条都带 `<em>`；临时索引已 `DELETE`，`pms` 未受影响）。产出物三份文件入库：`document/es/pms-spike-mapping.json`、`pms-spike-bulk.ndjson`、`pms-spike-query.json`。取舍登记为 **D25**。

## 2. `searchAnalyzer=ik_smart` 落地【已修并实测】

**现象/前置**：`@Field(analyzer="ik_max_word")` 已在，但**没有 searchAnalyzer**（`GET /pms/_mapping/field/name` 实测只有 `analyzer`）→ 检索侧在用细粒度分析器。

**排查过程**：队列留了个条件分支「若 5.5.x 已 deprecated 则改走手工 PUT mapping」。取源码定论，不猜：
```
javap -p .../spring-data-elasticsearch-5.5.11.jar!org/springframework/data/elasticsearch/annotations/Field.class
  → public abstract java.lang.String searchAnalyzer();
源码 annotations/Field.java:78 → 该方法上无 @Deprecated
```
分支不触发 → 走注解路径。

**根因（为什么光改注解没用）**：mapping 属性只在**建索引时**生成，已存在的 `pms` 不会因为改注解而更新。

**解决方案**：`EsProduct.java:31,33,35` 三个 text 字段加 `searchAnalyzer = "ik_smart"` → `DELETE /pms` → 源码起 `mall-search`（`mvn -o -pl mall-search spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"`，8081，`Started MallSearchApplication in 10.085 seconds`）→ `POST :8081/esProduct/importAll` 重导。

**解决后效果**：`GET /pms/_mapping/field/name,subTitle,keywords` 三个字段都带 `search_analyzer: ik_smart`。**行为侧证据**（比读 mapping 更硬）：同一查询串 `小米旗舰手机壳`，钉 `analyzer=ik_max_word` 得 **9** 命中，不钉（走 mapping 默认）得 **7** 命中 → 生效的分析器确实不再是 `ik_max_word`。
⚠️ 附一条方法学纠正：`POST /pms/_analyze {"field":"name",...}` 这一轮**没给出结论**（返回的 token 与显式 `ik_max_word` 一致），所以别拿它当 search_analyzer 生效的证据，用上面的分差法。

## 3. 综合搜索接入高亮并回填 VO【已修并实测】

**现象**：`/esProduct/search` 返回的是裸 `EsProduct`，前端拿不到高亮片段。

**排查过程**：读 SDS 5.5.11 的 API 面而非凭印象 —— `NativeQueryBuilder` **没有** `withHighlightBuilder`；highlight 挂在 `BaseQueryBuilder.withHighlightQuery(HighlightQuery)`（`BaseQueryBuilder.java:320`），字段级 `highlightQuery` 由 `HighlightCommonParametersBuilder.withHighlightQuery(...)`（`:209`）提供，最终由 `HighlightQueryBuilder.java:184` 转成 ES 的 `highlight_query`。`SearchHit` 侧取片段用 `getHighlightField(String)`（`SearchHit.java:129`）。

**根因**：无（功能缺失，非缺陷）。

**解决方案**：新增 `domain/EsProductVO.java`（继承 `EsProduct`，只多 `highlightName`，**不污染 `@Document` 实体**）；`EsProductServiceImpl.search(...)` 里在 keyword 非空时挂 per-field `highlight_query`（`multi_match`，值走 ES 客户端序列化，不手拼 JSON 避免转义问题），命中后用 `BeanUtils.copyProperties` + `getHighlightField("name")` 回填 VO。

**解决后效果**（经网关 `:8201`，匿名）：
```
GET /mall-search/esProduct/search?keyword=小米旗舰&pageSize=3
→ code=200 total=7
  list[0].highlightName = <em>小米</em>8 全面屏游戏智能手机 6GB+64GB 黑色 全网通4G 双卡双待
  list[2].highlightName = <em>小米</em>（MI）<em>小米</em>电视4A
回归：search/simple code=200 total=5 / recommend/27 code=200 total=13 / search/relate code=200 brandNames=['小米']
门禁：mvn -o test → Tests run: 16, Failures: 0, Errors: 0 / BUILD SUCCESS
```
**未验边界**：① 前端渲染（`<rich-text>`）属 Q4，本轮没碰 app 仓；② 分页/排序参数与高亮的组合只抽了 `pageSize=3` 一种；③ `highlightName` 在无命中词时**缺省不出现**（不是空串），前端要按可缺省字段处理。

## 4. 「110 docs」到底是什么：一次我自己踩下的指标误读【先误判、后自我证伪，结论已改】

**现象**：`POST :8081/esProduct/importAll` 返回 `data=20`、`GET /pms/_count` = 20，而队列与计划文档都写「实测 110 docs 可全量重放」；同时 `GET /_cat/indices` 在重导**前后**都显示 `pms 110`。

**排查过程（第一回合，结论是错的）**：
```
EsProductDao.xml:41 → where delete_status = 0 and publish_status = 1
MySQL: total=38  published=20     ← 与 importAll 返回值精确相等
```
我当时据此判定：旧的 110 条是「含未发布/已删商品的陈旧残留，重导即收敛」，还把它写进了 D26 与队列漂移。

**排查过程（收尾复核时自己推翻了自己）**：收口前例行复跑运行态判据，发现 `_cat/indices` 仍是 `pms 110`，而 `_count` 是 20 —— 两个数对不上，且**重导前后 `store.size` 一模一样是 36.6kb、`docs.count` 一模一样是 110**。内容若真从 110 收敛到 20，段大小不可能不变。于是查 `_stats` 并做 nested 计数：
```
GET /pms/_count                       → 20
GET /pms/_search match_all            → total 20
GET /pms/_stats/docs                  → docs.count = 110, deleted = 0
GET /pms/_doc/1|2|5                   → 不存在（说明没有旧商品残留）
GET /pms/_search {aggs:{child_docs:{nested:attrValueList, aggs:{cnt:value_count}}}}
                                      → 90
20（父文档）+ 90（nested 子文档）= 110  ← 与 _stats / _cat 精确相等
```
**根因**：`attrValueList` 在 `EsProduct.java` 里是 `@Field(type=FieldType.Nested)`，ES 把**每个嵌套属性值索引成一个隐藏的 Lucene 子文档**。`_cat/indices` 与 `_stats` 的 `docs.count` 是 **Lucene 文档数**，不是商品数。所以「110」从来就不是 110 个商品，而是 **20 个商品 + 90 个属性子文档** —— 旧索引和新索引的这个数相等，恰恰说明**内容完全没变**。我上一段把它读成「陈旧数据被收敛」，是拿错指标做的推理，**该结论作废**。

**解决方案**：把 D26 与 `docs/api/search.md` §3 的说法改成实测口径，并显式写下这条防坑说明（`docs.count` ≠ 商品数，要数商品用 `_count`）。队列漂移 ① 与计划文档 §12 的对应陈述同步改正。

**解决后效果**：**唯一成立的口径**是 —— `importAll` 导入 **20 个商品**（`publish_status=1 and delete_status=0`，MySQL `total=38/published=20` 精确对齐），**18 个未发布商品搜不到**；这才是对 Q4 前端有实际影响的约束（可见商品集只有 20 条），与「索引陈旧」无关。
**遗留**：旧索引被我在确认口径前 `DELETE` 了，因此**无法再对旧索引做一次 `_count` 复核**；但「重导前后 `docs.count`+`store.size` 完全一致 + 老 id 全部不存在」两条已足以否定「110 个商品」的说法。教训照实记：**别拿 `_cat` 的行数当业务条数**，也别在拿到两个互相矛盾的数时就先把叙事写进文档。

## 5. 非代码问题（环境与工具造成的假异常）【不是代码问题】

1. **`_bulk` 后立刻查询得到 `total=0`**：ES 近实时 refresh 默认 1s，写入未完成 refresh → 看起来像「查询写错了」。隔 2s 重跑同一条命令即 `total=3`。第一次差点按「查询形状有 bug」去改 DSL，是假异常。
2. **`jq` 本机不存在**：`which jq` → 未找到（PATH 全量枚举无 jq），队列验收命令里的 `| jq .code` 照抄即 `exit 127`。本轮全部判据改用 `python -c` 解析（`PYTHONIOENCODING=utf-8` 避免 Windows GBK stdout 报错），语义等价。**后续会话别再照抄 jq 命令**。
3. **`MSYS_NO_PATHCONV=1` 与 `mvn` 同条命令 → mvn 起不来**：症状是
   `错误: 找不到或无法加载主类 org.codehaus.plexus.classworlds.launcher.Launcher / ClassNotFoundException`。
   对照实验一条命令定论：`MSYS_NO_PATHCONV=1 mvn -o -pl mall-search validate` 报上述错，去掉该变量同一条命令 BUILD 正常。根因：关掉 MSYS 路径转换后，mvn 脚本递给**原生 Windows java** 的 `/f/apache-maven-3.9.9/boot/...jar` classpath 不再被翻译成 `F:\...`。**铁律 6 要求 curl 前设 `MSYS_NO_PATHCONV=1`，但对 mvn 必须只对 curl 内联设置**（`MSYS_NO_PATHCONV=1 curl ...`），别 export 到整条命令。本轮先把它误判成内存不足，白跑两次。
4. **`&` 绑定整个 `&&` 链**：`cmd1 && cmd2 && nohup mvn ... > log 2>&1 &` 里 `&` 让**整条链**进后台，于是 DELETE 与 `docker ps` 式的前置输出全丢，看起来像「命令没执行」。改用工具的后台执行 + 单独一条命令取证。

## 6. 本轮自己引入的问题（照实记）【已修】

1. **凭猜写 API 导致编译失败**：`new NativeQuery(new NativeQueryBuilder().withQuery(...).build())` —— `NativeQueryBuilder.build()` 返回的**已经是** `NativeQuery`，套娃报「找不到合适的构造子」。正解是用 `NativeQuery(co.elastic...Query)` 构造子（`NativeQuery.java:76`）。教训：`javap`/源码先行这条路上一段省了一次重启，这一段还是踩了。
2. **凭猜写 ES 字段名**：`highlight.query`（不存在）→ 应为 `highlight_query`。
3. **文档笔误**：`docs/architecture.md` 写出「为为 ES」（已改「为给」）；`docs/decisions.md` 引用 pom 行号写成 `22-29`，实测 exclusion 在 `mall-search/pom.xml:23-29`（已改）。

## 7. 本轮没做与运行态【未做 / 显式取舍】

- **热搜词（ZINCRBY + Top1000 + reverseRangeWithScores）与「同 IP+词 60s 去重」防刷未做**，拆为队列 **Q3b**。前置成本已实测：`mall-search` **根本没引 Redis**（`mall-search/pom.xml:23-29` 显式 exclude 了 `spring-boot-starter-data-redis`），要做热搜必须先给它接 Redis（依赖 + 连接配置），属新增中间件依赖而非纯查询层改动。
- 另有一条**未实测**的约束（接口尚不存在，无从验证，标 ⚠️ 未验）：网关白名单只有 `/mall-search/esProduct/search/**` 与 `/recommend/**`（`application.yml:69-70`），其余走兜底登录校验（`SaTokenConfig.java:54`）→ 命名成 `/esProduct/hotwords` 的话免登录前端会拿 `code:401`。
- **运行态取舍**：为给 ES + mall-search 腾内存，`docker stop zipkin sentinel-dashboard` 是故意的（16:40 起 ES 前可用内存 3690MB → 17:0x 约 2GB）。队列 next_run_hint 里「收尾后 `docker start zipkin` 复原观测栈」这条**本轮主动没执行**：复活它会挤掉 Q3b 的前置。恢复命令与影响已写进 `docs/architecture.md` §4。

---

## 相关提交

- `mall-dev` **`dab73fc`** `feat(search): 阶段五检索侧落地，ES 分词与商品名高亮实测跑通（队列 Q3）` —— 12 个文件、+336/-9：代码三处（`EsProduct.java` searchAnalyzer、新增 `EsProductVO.java`、`EsProductServiceImpl.java` 高亮回填）+ `document/es/` spike 三件套 + 入库文档（`docs/api/search.md` 新增、`docs/README.md`、`docs/architecture.md`、`docs/decisions.md` D25/D26）+ 本日志。
- 紧随其后的 `mall-dev` 更正提交：改掉本日志 §4 记录的那处**假结论**（把 `_cat/indices` 的 Lucene 文档数 110 当商品数、据此写「重导后收敛到 20」），同步修 `docs/decisions.md` D26、`docs/api/search.md` §3、`logs/README.md` 索引行，并记入队列漂移 ① 与变更日志 17:1x 那条自纠。**代码零改动**（更正只涉及文档与 plan）。
- 前端 `mall-app-web` / `mall-admin-web`：本轮**零改动**（搜索面接线属 Q4）。
