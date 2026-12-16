# 搜索域接口（mall-search）

> 状态：**检索与高亮已实测（2026-09-20 17:0x，队列 Q3）**；**热搜词与防刷已实测（2026-09-20 18:2x，队列 Q3b）**，见第 6 节。
> 包路径 `com.dev.mall.search`；服务端口 **8081**，网关前缀 `/mall-search/**`（`mall-gateway/src/main/resources/application.yml:38-43`，`StripPrefix=1`）。

## 1. 接口清单（实况：读侧在 `controller/EsProductController.java`，类级 `/esProduct` `:32`；🔴 写侧自 2026-09-22 起在 `controller/EsProductInternalController.java`，类级 `/internal/esProduct` `:34`）

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/mall-search/internal/esProduct/importAll` | **内部凭据**（经网关还要后台登录态） | MySQL → ES 全量重导，返回导入条数（`EsProductInternalController.java:40`）。**B5 起按主键游标分批**，批大小 `search.import.batch-size`（默认 200），见 §7 |
| POST | `/mall-search/internal/esProduct/delete/{id}` | 同上 | 按 id 删文档（`:49`）。改前是 GET，2026-09-21 BUG-B5 改 POST；2026-09-22 第②步挪进 `/internal/` 前缀 |
| POST | `/mall-search/internal/esProduct/delete/batch` | 同上 | 批量删（`:57`），条数上界 `mall.web.max-batch-ids`=200 |
| POST | `/mall-search/internal/esProduct/create/{id}` | 同上 | 单商品重建索引（`:65`） |
| GET | `/mall-search/internal/esProduct/exists?ids=1,2,3` | 同上 | **只读对账**（MO-M11card3）：这批 id 里**在 ES 有文档**的那些（返回子集，顺序不保证、查不到的不出现）。🔴 刻意用 **GET** —— `EsProductInternalGuardTest` 按**动词**判「会改索引的端点**恰为 4 条**」（GET 一律算读），写成 POST 会被数成第 5 条写口；落在 `/internal/` 下是**故意**的（索引在位情况要内部凭据才给看）。消费方 = mall-admin 的 `OpsRepairVerifier`（判定集 E2） |
| GET | `/mall-search/esProduct/search/simple` | 匿名 | `keyword` + 分页（`:41`），走 repository 派生查询，**无高亮**、**不计热搜** |
| GET | `/mall-search/esProduct/search` | 匿名 | 综合搜索/筛选/排序（`:52`），**带 `highlightName`**，并在此记热搜 |
| GET | `/mall-search/esProduct/search/hotwords` | 匿名 | 热搜词列表（`:69`），入参 `size` 默认 10，见第 6 节 |
| GET | `/mall-search/esProduct/recommend/{id}` | 匿名 | 按商品 id 推荐（`:87`） |
| GET | `/mall-search/esProduct/search/relate` | 匿名 | 聚合品牌/分类/属性（`:97`） |

匿名边界以配置为准：白名单只有 `/mall-search/esProduct/search/**` 与 `/mall-search/esProduct/recommend/**`（`application.yml:74-75`），其余 `/mall-search/**` 由兜底登录校验拦住（`SaTokenConfig.java:66`，`StpUtil.checkLogin()` ⇒ 要的是**后台态**，会员 token 也过不了）。⚠️ 这道校验在网关侧；**服务侧自 2026-09-22 第②步起也有鉴权了，但只覆盖 `/internal/**`**（`MallSearchApplication` 上 `@Import(InternalAuthConfig.class)`，真值键 `mall.internal.token`）⇒ 四个写端点因挂在 `/internal/esProduct` 下而要内部凭据，读端点仍在 `/esProduct` 前缀下保持匿名可直连。绕过网关直连 `:8081` 的实测形态见本节末「写侧覆盖面」与 §7 末、`error/2026-09-21-BUG-B5后-ES同步与直连鉴权面.md`。

> ✅ **Q3b 的命名约束已按第一条出路落地**：热搜读接口叫 `GET /esProduct/search/hotwords`，落在既有白名单 `/mall-search/esProduct/search/**` 的形状内 → **零网关改动**，匿名实测 `code:200`（不是 `code:401`，判据见第 6 节）。若当初命名成 `/esProduct/hotwords` 就会命中兜底登录校验。

## 2. `GET /esProduct/search` 契约

入参：`keyword`、`brandId`、`productCategoryId`、`pageNum`（默认 0）、`pageSize`（默认 5）、`sort`（0 相关度 / 1 新品 / 2 销量 / 3 价升 / 4 价降）。

🔴 **批30 N-11 新增两个可选入参 `minPrice` / `maxPrice`**（单位是元，`BigDecimal`）：给了就按 `price` **闭区间**筛，只给一端就是**半开区间**；两者都不给 = 不设价格条件（H5 与既有打法零影响）。守卫：负数、或 `minPrice > maxPrice` ⇒ `Asserts.fail("价格区间不合法")` → 本仓失败体（`code:500` + 该文案），**不是**静默回空列表。🔴 **这句在 09-26 之前是假的**：本模块的启动类只扫 `com.dev.mall.search`，`mall-common` 那枚 `GlobalExceptionHandler` 从来没被登记 ⇒ `ApiException` 一路裸抛成 `HTTP 500` + Boot 白标体（`{"timestamp":...,"status":500}`），前端读不到 `message`，「区间写反」和「ES 挂了」长得一模一样。09-26 把它加进 `MallSearchApplication.java:23` 的 `@Import` 清单，现证：直连 `:8081` 与经网关 `:8201` 都回 `HTTP 200 + code:500 + "价格区间不合法"`，同一条口给合法区间仍是 `code:200 条数=5`（不是口坏了）。区间与 `brandId`/`productCategoryId` 挂在**同一个 bool** 里 —— `EsProductServiceImpl` 改前是各调一次 `withFilter`，后一次会把前一次整条覆盖，所以这里不许再拆回去。portal 侧同语义（以及 2026-10-13 批341 的可见口径对齐注记）见 `docs/api/member-order.md:496` 与 `docs/decisions.md` D28。

⚠️ **`pageNum` 是 0 基**，与 portal 侧 PageHelper 那套 1 基相反（同一份 `CommonPage` 返回体里 `pageNum` 也是 0 基：`CommonPage.restPage(Page)` 取 `page.getNumber()`）。实测 `keyword=小米&pageSize=6` 时 ~~`pageNum=0` 得 6 条~~、`pageNum=1` 得 `total=6` 但 `list=[]` —— 前端直接沿用 1 基就会「第一页空列表」，换算落在 `mall-app-web/src/apis/product.ts` 的 `searchEsProductListAPI`。

🔴 **2026-09-29 批70 更正（读到本句先读这里）**：上面那句「`pageNum=0` 得 6 条」**已随 T-29 入参守卫（`RequestParamGuardInterceptor:41`）失效** —— 该守卫拒任何**显式** `pageNum < 1`（`code:404 pageNum 必须从 1 开始`，HTTP 200）。批70 真调两读数（`:8081`）：显式 `pageNum=0&keyword=小米&pageSize=6` ⇒ `code:404`、list 0 条；**省掉 pageNum**（控制器默认 0）⇒ `code:200 total=6 list=6`。⇒ 现状是「0 基语义 + 守卫要 1 起」并存，**第一页只能省参发**；`AI` 侧 `JavaClient.es_search` 已按此收口（1 ⇒ 省参、n≥2 ⇒ 发 n−1）。⚠️ H5 的 `searchEsProductListAPI` 现仍按 −1 换算发 `pageNum=0`（第一页），**该形状会被守卫拒** —— 这是批70 登记的跨仓缺陷（修法要两端同批：把 ES 口收成 1 基 + 前端去掉 −1），取证与两半读数见 `logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`。

🔴 **2026-10-13 批341 复核（分页基线定稿，读到本句先读这里）**：两侧语义**保留分叉、一个都不改** —— ① ES 侧 0 基：`PageRequest.of(pageNum,…)` + 守卫拒显式 0，第一页只能省参；② portal 侧 1 基：PageHelper + 守卫「pageNum 必须从 1 开始」。**两个消费端都已各自换算**（改任一侧语义都会让 n≥2 的翻页整体错一格）：PC 在 `mall-agent-web/src/utils/format.ts:57`（`esPageParams`：首页省参、n≥2 发 n−1）、H5 在 `mall-app-web/src/apis/product.ts:51`（同形状，注释写着「首页必须不传该参数，不能传 0」）。⇒ 上一段那句「H5 跨仓缺陷」**早已关掉**：H5 `d6acaa0`（2026-09-29，修法是「首页省参」而不是「把 ES 收成 1 基」）——引它的人别再当 live 工作项。本批另修门户侧唯一的自相矛盾处：`PmsPortalProductController` 的 `pageNum` 默认值 `0 → 1`（改前省参经 PageHelper 打空页：`total` 有值、`list` 空 —— 变异 M4 在 IT 里原样复现）。判据：`PortalProductSearchFaceTest.controllerDefaultPageNumIsOne`（gate）+ `PortalSearchFaceIT.omittingPageNumYieldsFirstPage`（真链路）。另：门户 DB 搜索已补 `publish_status = 1`（与 ES 的可见集口径归一，见 `docs/decisions.md` D28 批341 注记）。

消费方（Q4 已接通）：结果页 `mall-app-web/src/pages/product/list.vue` **只在有关键词时**调本接口，纯分类浏览仍走 `mall-portal` 的 `/product/search`；搜索页 `src/pages/product/search.vue` 的「猜你想搜」调下面第 6 节的热搜接口。

返回 `CommonResult<CommonPage<EsProduct>>`，`data.list[]` 的元素运行时是 **`EsProductVO`**（`domain/EsProductVO.java`，继承 `EsProduct` 只多一个字段）：

| 字段 | 类型 | 说明 |
|------|------|------|
| `highlightName` | string，**可缺省** | `name` 的高亮片段，形如 `<em>小米</em>8 全面屏…`。**含 HTML 标签，前端必须用 `<rich-text>` 渲染**，用 `<text>` 会把标签当字面量。⚠️ 且**不能只靠 `<em>`/`font-style:italic` 表达高亮**：小程序实测内联 style 生效但 **italic 不作用到中文字形**（H5 会斜），所以前端 `mall-app-web/src/utils/highlight.ts` 转成 `<span style="font-style:italic;color:#f63c41">`，**可辨性由颜色承担**（见 `docs/decisions.md` **D29**） |

实测（2026-09-20 17:0x，经网关 `:8201`，匿名）：

```
GET /mall-search/esProduct/search?keyword=小米旗舰&pageSize=3
→ code=200 total=7
  list[0].name          = 小米8 全面屏游戏智能手机 6GB+64GB 黑色 全网通4G 双卡双待
  list[0].highlightName = <em>小米</em>8 全面屏游戏智能手机 6GB+64GB 黑色 全网通4G 双卡双待
  list[2].highlightName = <em>小米</em>（MI）<em>小米</em>电视4A
```

无命中词时 `highlightName` 不出现（如 `keyword` 为空走 `matchAll`，跳过高亮构造）。回归面同步验过：`search/simple` `code:200 total=5`、`recommend/27` `code:200 total=13`、`search/relate` `code:200 brandNames=['小米']`。

## 3. 索引与分词（实测）

- 索引 `pms`，ES 服务端 **8.12.0**（镜像 `mall-es-ik:8.12.0`，`curl localhost:9200` → `lucene 9.9.1`），`analysis-ik` 已装（`docker exec mall-es ls plugins/analysis-ik` → `elasticsearch-analysis-ik-8.12.0.jar`）。
- 三个可检索字段 `name`/`subTitle`/`keywords` 的 mapping 实测为 `{'type':'text','analyzer':'ik_max_word','search_analyzer':'ik_smart'}`（`GET /pms/_mapping/field/name,subTitle,keywords`），来源是实体注解 `domain/EsProduct.java:31,33,35`。
- 检索侧确实走 `ik_smart` 的**行为证据**：同一查询串 `小米旗舰手机壳`，钉 `analyzer=ik_max_word` 得 9 命中，不钉（走 mapping 默认）得 7 命中 → 生效的分析器不是 `ik_max_word`。
- **`search_analyzer` 只在重建索引时才落地**：mapping 属性不会因改注解而更新到已存在的索引上，必须先 `DELETE /pms` 再 `POST :8081/internal/esProduct/importAll`（2026-09-22 第②步起写端点带 `/internal/` 前缀且要内部凭据）（代价与判据见 `docs/decisions.md` **D26**）。
- 索引数据口径：`importAll` 走 `EsProductDao.xml:41` 的 `where delete_status = 0 and publish_status = 1` → MySQL 实测 `total=38 / published=20` → 索引里是 **20 个商品**（`GET /pms/_count` 与 `match_all` 都得 20）。⚠️ 别看 `GET /_cat/indices` 的 `docs.count=110` 就以为有 110 个商品 —— 那是 **Lucene 文档数**，`attrValueList` 是 `nested`，实测 = 20 父 + **90 个 nested 子文档**（nested 聚合 `value_count` = 90）。重导前后 `docs.count` 与 `store.size` 完全一致 → 索引内容未变（细节见 `docs/decisions.md` **D26**）。

- 🔴 **批71 探针⑤ 实测（2026-09-29 17:1x，ES 8.12.0 服务端 = 云机那枚，一手读数在 `logs/2026-09-29-批71-第一段-分工翻面落档与探针⑤结案.md` §4）**：
  - `dense_vector` 的 **`index_options.type=int8_hnsw` 可用**：`dims=1024` + `similarity=cosine` 建索引 `http=200`，`GET /<idx>/_mapping` 回读到的就是 `int8_hnsw`（服务端没静默降级成 `hnsw`），在该索引上跑 kNN `http=200` 正常出命中 ⇒ A2.1 的向量索引 mapping 照 `int8_hnsw` 写。
  - **`num_candidates=500` 接受**（`http=200`）。⚠️ 这条只证明参数上界，**不证明召回单调性** —— 探针语料只有 5 条，⑦-① 那条要在真商品索引上测。
  - **服务端没有 RRF retriever，而且缺的比 `rrf` 更大**：顶层 `retriever` 键本身不被解析（`parsing_exception: Unknown key for a START_OBJECT in [retriever]`），`retriever.rrf` 与只含 `standard` 的 `retriever` **同一条错、同一列**；同索引同字段的普通 `query` 请求 `http=200` 作阳性对照。⇒ 不是许可或特性开关挡路（`_license` = `basic`，而 `telemetry.feature.technical_preview.enabled` 这个设置在这枚 build 上 `not recognized`）。
  - **设计后果**：A2.1 的 BM25 + kNN 融合**必须落在客户端**（两次独立请求 + 应用内 RRF）。`plan/04` §6.5 那张表原本写的也是「客户端 RRF」，但当时的理由是猜测，现在换成了实测的唯一路线。

## 4. 高亮实现约束（非显而易见）

主查询是 `function_score` 且只有 `functions[].filter`、**顶层没有 query** → ES 高亮器拿不到检索词，整块 `highlight` 会**静默丢失**（不报错、命中数正常、就是没有片段）。修法：给字段单独指定 `highlight_query`。Java 侧落点是 `EsProductServiceImpl.search(...)` 里的 `HighlightFieldParameters.builder().withHighlightQuery(new NativeQuery(QueryBuilders.multiMatch(...)))`。取舍与被否方案见 `docs/decisions.md` **D25**。

spike 三件套（五步跑绿才动业务代码，命令与断言在 `logs/2026-09-20-search-highlight.md`）：`document/es/pms-spike-mapping.json`、`document/es/pms-spike-bulk.ndjson`、`document/es/pms-spike-query.json`。

## 5. 依赖版本事实

`elasticsearch-java` 在**全仓 pom 里没有任何显式声明**（`grep -rn "elasticsearch-java|co.elastic.clients" --include=pom.xml .` → 0 命中），版本由 BOM/`spring-boot-starter-data-elasticsearch` 传递决定；本地仓库只有 `~/.m2/repository/co/elastic/clients/elasticsearch-java/8.18.8` 这一个版本，故生效版本 **8.18.8**，与 8.12.0 服务端构成同 major 的版本倒挂，已在真实链路上跑通（第 2、3 节判据即证据）。

## 6. 热搜词与防刷（Q3b，2026-09-20 18:2x 实测）

热搜属搜索域且 Q4 前端已按 `/mall-search/**` 写死 → **记数落在 mall-search**，不放 mall-portal。实现文件：`service/SearchHotwordService.java` + `service/impl/SearchHotwordServiceImpl.java` + `domain/EsHotwordVO.java`，记数入口挂在 `controller/EsProductController.java:84` 的综合搜索里。

### 6.1 存储与配置

| 键 | 类型 | 说明 |
|----|------|------|
| `mall-dev:search:hotwords` | ZSET | member = 归一化后的词（裸字符串），score = 累计搜索次数 |
| `mall-dev:search:hotword:dedup:<clientIp>:<word>` | STRING + TTL | 防刷闸门，`setIfAbsent` 抢不到就不加分 |

命名空间取 `${redis.database}`，本仓真实值是 **`mall-dev`**（`mall-search/src/main/resources/application.yml:41`），与 `mall-dev:seckill:*`、`mall-dev:ums:member:1` 同前缀。

三个配置键（`application.yml:40-45`）：`redis.database=mall-dev`、`search.hotword.top-n=1000`、`search.hotword.dedup-seconds=60`。Redis 连接写在**本地 yml**（`:28-33`）且端口必须是宿主 **6380** —— `mall-search-dev.yaml` 这个 Nacos dataId 里没有任何 redis 键，而 `mall-portal` 能用本地的 `port: 6379` 只是因为 Nacos 把它覆盖成了 6380。

记数五步：归一化 → `setIfAbsent(dedupKey)` → `ZINCRBY +1` → `ZREMRANGEBYRANK 0 -(topN+1)` 留 Top N → 整体 `try/catch(DataAccessException)` **fail-open**。`@CacheException` 帮不上忙：全仓只有注解定义和一处使用，**没有任何 Aspect 实现**，是个死注解。

### 6.2 四条约束（不显而易见）

1. **用 `StringRedisTemplate`，不用 `mall-common` 的 `RedisTemplate`**：`BaseRedisConfig` 的 value 序列化器是 Jackson 且开了 `NON_FINAL` 类型信息，走它写 ZSET 会把 member 存成带引号的 `"小米手机"`，`redis-cli` 读出来不干净、Q4 前端也难对齐。mall-search 因此**不建 `RedisConfig extends BaseRedisConfig`**，也不扩 `@SpringBootApplication` 的扫描面（扩了会把 mall-common 的 `GlobalExceptionHandler`、`RedisServiceImpl` 一起拉进来）。
2. **`RedisService` 撑不起热搜**：`mall-common/.../service/RedisService.java`（181 行）没有任何 ZSET 操作也没有 `setIfAbsent`。
3. **`size` 必须夹取**：`reverseRangeWithScores(key, 0, size-1)` 在 `size=0` 时 end 变成 `-1`，Redis 负索引语义等于**返回全集**。实现里 `limit = min(max(size,0), topN)`，`limit==0` 直接返回空列表 —— 实测 `GET …/hotwords?size=0` → `data: []`。
4. **只有综合搜索计分**：`/search/simple` 不记，否则前端一次搜索会被 `search` + `simple` 计两次。实测跑完 `search/simple` 后 ZSET 无新增。

### 6.3 防刷口径与一条实测纠正

🔴 **2026-10-13 批332 更正：本节下面那段「客户端 IP 只能取 `getRemoteAddr()`」已过期** —— 前置（网关会洗 XFF）由批329 的 `ForwardedHeadersSanitizer` 兑现，本服务已改为「对端 ∈ 可信集时取 XFF 末跳」。现口径与活体读数见 **§6.6**；本节原文按台账纪律**保留不改**（它是 2026-09-20 那一刻的真实结论）。

⚠️ **`X-Forwarded-For` 在本链路不可信，客户端 IP 只能取 `request.getRemoteAddr()`**。原方案（含 `plan-archive/handoff/2026-09-20-会话交接-Q3b热搜词.md` §3）判断「取 XFF 最后一跳是网关追加的那跳，客户端伪造不了」—— **本轮实测证伪**：`mall-gateway/src/main/resources/application.yml` 里没有任何 `forwarded`/`trusted-proxies` 配置（`grep -n -i "forwarded|trusted" ` → 0 命中），Spring Cloud Gateway 2025.0.2 要求对端命中 `spring.cloud.gateway.trusted-proxies` 才会追加 XFF，因此客户端自带的头被**原样透传**：

```
带 -H "X-Forwarded-For: 8.8.8.8, 9.9.9.9" 调 /mall-search/esProduct/search?keyword=伪造测试词
→ 改前：dedup 键 = mall-dev:search:hotword:dedup:9.9.9.9:伪造测试词   ← 攻击者自选去重桶，防刷形同虚设
→ 改后：dedup 键 = mall-dev:search:hotword:dedup:192.168.100.1:伪造测试词 ← 与不带伪造头的请求同桶
```

代价（**已知取舍，见 `docs/decisions.md` D27**）：经网关的匿名流量共用网关这一个源 IP，去重从「每客户端每词 60s 一次」退化为「全局每词 60s 一次」。要恢复每客户端粒度，需**先在网关侧**配 `spring.cloud.gateway.trusted-proxies` 让它追加真实跳，再回到这里解析最后一跳 —— 那是影响所有下游服务的网关变更，未列入 Q3b。

### 6.4 验收判据（2026-09-20 18:2x，全部实跑）

| 判据 | 命令 | 结果 |
|------|------|------|
| 匿名不被 401 挡 | `GET :8201/mall-search/esProduct/search?keyword=小米手机&pageSize=1` ×5 | `code` 全 `200` |
| 去重生效 | `redis-cli -p 6379 zscore mall-dev:search:hotwords 小米手机` | **`1`**（5 次只加 1 分） |
| 读接口 | `GET :8201/mall-search/esProduct/search/hotwords?size=10` | `code:200 data:[{"keyword":"小米手机","score":1.0}]` |
| redis 健康 | `GET :8081/actuator/health` | `status=UP`，`components.redis=UP` |
| 按热度降序 + Top N 裁剪 | 以 `--search.hotword.dedup-seconds=2 --search.hotword.top-n=3` 重启，词 A×3 / B×2 / C,D,E×1（每次间隔 3s）后 `zrevrange … 0 -1 withscores` | `小米手机 3 / 华为手机 2 / 苹果手机 1`，`zcard=3`（三星、OPPO 被裁） |
| score 是计数不是时间戳 | 同上 | 分值 3/2/1，个位数 |
| 归一化 | `mvn -o test`（`SearchHotwordPolicyTest` 4 条） | 全绿；全仓基线 16 → **20** |

### 6.5 待办与未验项

- **前端已接通（Q4）**：搜索页「猜你想搜」调 `GET /mall-search/esProduct/search/hotwords?size=10`，点击词即按该词跳转检索。UI 侧实测证据（真实网络请求 + 计算样式断言）见 `docs/frontend/app.md`。
- ~~⚠️ **每客户端粒度未做**，卡在网关 `trusted-proxies`，见 6.3。~~ ⇒ 🔴 **2026-10-13 批332 已做**（每客户端粒度已恢复，活体读数见 §6.6；原文划掉留痕）。
- ⚠️ **热搜无过期/无时间窗**：ZSET 只按 Top N 裁剪，不减分，所以老词会长期挂着。要做「近 7 天热榜」得换成按日分桶，本项未涉及。
- **受控测试前有一次杂散写入**（`小米` score=2）。**已定案**：写入者是一个 16:40 起的自动化会话，它被**自身 `mvn spring-boot:run` 后台任务失败的通知**唤醒（那个 JVM 被另一会话当作残留进程停掉了），醒来后对同一词做了**经网关 + 直连 `:8081`** 两次探测 → 两个来源地址各占一个 60s 去重桶 = 2 分。机制已复现（同一词一次经网关一次直连 → `score=2`，键分别落 `192.168.100.1` 与 `127.0.0.1`）。全过程见 `logs/2026-09-20-frontend-search-es.md` §7.3。40 秒空载对照确认无持续外部写入，受控数据不受影响。

### 6.6 🔴 客户端标识翻面（2026-10-13 批332 · D27 的推翻条件已兑现）

**现在的口径**：`EsProductController` 不再自己取 IP，改为委托新增的 `config/SearchClientIpResolver`（调用点 `EsProductController.java:72`）：

| 条件 | 取值 |
|------|------|
| 对端 ∈ `mall.security.trusted-proxies`（逗号分隔、精确匹配）且 XFF 末跳是 IP 字面量 | **XFF 末跳** = 真实客户端 |
| 对端 ∉ 可信集 / 无 XFF / 末跳不是 IP 字面量 | **退回对端地址**（伪造头进不了桶键） |
| 键未配或空串（仓库缺省） | **恒取对端地址** ⇒ 与翻面前逐字相同 |

三处实现细节都是实测逼出来的，不是风格选择：① 枚举**全部** XFF 头行再拼链 —— servlet `getHeader()` 只回第一行（批325 C2 现证），取首行等于把伪造值当末跳；② 末跳要过 IP 字面量落字校验（字符集 + 长度 ≤45）—— 返回值直接拼进 Redis 键，校验目的是「别把任意字符串做成键」；③ 缺省空集 ⇒ 未迁移部署零行为变化。

**前置从哪来**：批329 起网关有 `ForwardedHeadersSanitizer`（丢弃客户端携带的 XFF、改写为**本跳真实对端**，`order=1` 压在内置 `XForwardedHeadersFilter` 之后 ⇒ 改写是最终值）⇒ 经网关到达本服务时 `peer` = 网关地址、`XFF` = 网关眼中的真实客户端（单一值）。**这正是 D27 当年那条「推翻条件」缺的东西**（批325 已实测 SCG 自己不会洗）。

**配置**：键 = `mall.security.trusted-proxies`（与 `mall-admin` 同名同形）。仓库缺省恒空（`application.yml:86` = `${MALL_SEARCH_TRUSTED_PROXIES:}`）；本机 dev 的真值 `192.168.100.1`（= 网关经 Nacos 连入时 search 侧的对端，**本批活体量出来的**、不是抄 admin 那份）只发进 Nacos `mall-search-dev.yaml`（577 → 743 B，读回同尺寸，原有两行 `ENC(...)` 逐字保留），⛔ 不进仓库。⚠️ 该值**与本机网络相关**（DHCP 变网会漂）；且 `spring.config.import` 带 `refreshEnabled=false` ⇒ 改 Nacos 后**必须重启** search JVM 才生效。

**活体读数**（2026-10-13 00:5x；起 cm-mysql/redis/nacos/es + search & gateway 两 JVM。工件先预检：search jar 含 `SearchClientIpResolver.class`、gateway jar 含批329 的 `ForwardedHeadersSanitizer.class`；ES 索引 `pms` docs.count=**110** ⇒ 搜索真有结果、`record()` 会被调到；起始 dedup 键 **0** 枚）：

| 臂 | 请求 | Redis 桶键 | `search-client-ip` 留痕 |
|----|------|-----------|------------------------|
| **A = 翻面前对照**（可信集空） | `.2`/`.3` 绑源经网关 `:8201` 各搜一个不同的词 | `dedup:192.168.100.1:b332a1` + `…:b332a2` + **一枚** `quota:192.168.100.1` | `peer=192.168.100.1 xff=127.0.0.2 ⇒ 192.168.100.1`（看见了真值但按口径丢弃） |
| **B = 翻面后**（可信集 = 网关地址） | 同形状：`.2` 搜两词、`.3` 搜一词 | `dedup:127.0.0.2:b332b1`、`dedup:127.0.0.2:b332b3`、`dedup:127.0.0.3:b332b2` + **两枚** `quota:127.0.0.2` / `quota:127.0.0.3` | `peer=192.168.100.1 xff=127.0.0.2 ⇒ 127.0.0.2` |
| **负面·直连** | `.2`/`.3` 直连 `:8081` 带伪造 `8.8.8.8` / `9.9.9.9` | 落 `dedup:127.0.0.2:…` / `dedup:127.0.0.3:…`；**伪造值进桶键命中 = 0** | `peer=127.0.0.2 xff=8.8.8.8 ⇒ 127.0.0.2`（对端 ∉ 可信集 ⇒ XFF 一概不采信） |
| **负面·经网关伪造** | `.2` 经网关带伪造 `8.8.8.8` | 落 `dedup:127.0.0.2:b332g1`，**不含 8.8.8.8** | `peer=192.168.100.1 xff=127.0.0.2 ⇒ 127.0.0.2`（伪造值被批329 净化器洗掉，到不了本服务） |

⇒ 去重口径从 §6.3 记的**「全局每词 60s 一次」恢复为「每客户端每词 60s 一次」**，且 §6.3 那条「攻击者自选去重桶」的洞**没有**因此重开（两条负面臂）。

**判据面**：单测 `SearchClientIpResolverTest` **11 条**（形制照 `AdminRequestOriginParserTest`；多出的两条分别钉「净化器后单值 XFF」的真实拓扑与「多行头必须枚举」）。变异两发各有牙 —— M1 摘「对端 ∈ 可信集」⇒ 红 **2**（正是两条负面判据）、M2 末跳改首跳 ⇒ 红 **3**（三条末跳判据）；两次复原 sha256 `096c8198…ebe1a86` 逐字相等。门禁 **474 → 485**（+11 全属本件；`mall-search` 37 → 48）。

**共享状态复原**：热搜 60s 窗 + 20 词配额 + 热词 ZSET 都是共享的 ⇒ 本批八个测试词全带 `b332` 前缀，跑完逐词 `ZREM`（8 次各返回 1）：`mall-dev:search:hotwords` 的 `ZCARD` **20 → 12**、残留 `b332` 词 **0**、原有 12 词与分值逐字未动；dedup 键自带 60s TTL 已老化。

⛔ **本批没动的**：`/search/simple` 仍**不记**热搜（`EsProductController.java:71` 那句口径不变）；~~日志面旋钮 `mall.log.trust-forwarded-for` 仍是 `false`（`application.yml:92`，属另一格，⛔ 别顺手打开）~~ ⇒ 🔴 **2026-10-13 批334 已翻**（那一格已做：`WebLogAspect` 改成与三轴同口径 —— 对端 ∈ `mall.security.trusted-proxies` 才取 XFF **末跳**、否则退回对端；`application.yml:92` 现为 `true`，见 D101 批334 块）；其他服务的 XFF 行为一律未动。

## 7. BUG-B5 带来的变更（2026-09-21 18:3x~18:5x 改码 → **23:30~23:46 统一步验已实测**）—— ✅ 行为判据已跑出真实读数（下表是代码事实，读数在 §7.3）

本批**零 JVM、零容器**，所以本节只有代码事实；判据在 `plan/automation-queue.md` 的「统一步验清单 · B5」。取证全文见 `logs/2026-09-21-BUG-B5-搜索与热搜-静态修复.md`。

| 变更 | 改前 | 改后 | 新键 |
|---|---|---|---|
| `importAll` 内存形状 | 一条 `SELECT` 全表（且 `left join` 属性表 ⇒ 行数是「商品×属性」）+ 一次 `saveAll` | 按主键游标滚动分批：`getPublishProductIdsAfter(afterId,limit)` 只取 id → `getEsProductListByIds(ids)` 整批取文档 → `saveAll`，每批打进度日志。**故意不对 join 结果加 LIMIT**：那会把同一商品的 `attrValueList` 劈开，后写的一批把前一批覆盖成残缺文档 | `search.import.batch-size`（200） |
| 高亮片段输出 | ES 的 `<em>` 片段（内含后台录入的 `pms_product.name` 原文）**原样**放进 `highlightName` | `sanitizeHighlight()`：先 `HtmlUtils.htmlEscape` 整体转义，再只还原 `<em>`/`</em>` ⇒ 除我们自己的标签外没有任何标记能到前端（C 端 `toRichTextNodes()` 只做字符串替换后交给 `<rich-text :nodes>`） | — |
| 热搜词准入 | 只有「非空 + 长度 ≤32 + per-(ip,word) 去重」 | 加①**形态过滤**（`JUNK_KEYWORD`：`< > " ' \ \|`、控制字符、`http(s)://`、`www.`、`.com/`、`.cn/`、`javascript:`）；②**每来源词数配额**（换词刷曾可绕开按词去重）；③**黑名单钩子**（词表内容待业务给） | `search.hotword.max-words-per-window`（20）、`search.hotword.blocklist`（空） |
| `/delete/{id}` 动词 | `GET`（变更类操作挂 GET：预取、代理缓存、`<img src>` 引用都能把它当读接口触发） | `POST`。**全仓前端零调用点**（`grep -rn "esProduct" mall-admin-web/src mall-app-web/src` 只有两条**读**接口）⇒ 不破坏现有页面 | — |
| 入参上下界覆盖 | mall-search 不在 `RequestParamGuardInterceptor` 生效范围内（只扫自己的包） | `MallSearchApplication` 加 `@Import(RequestParamGuardConfig.class)` ⇒ `/search/simple?pageSize=`、`/delete/batch?ids=` 现在有上界 | `mall.web.max-page-size`、`mall.web.max-batch-ids` |

### 7.1 三条「没改」和它们的理由

1. **`OssServiceImpl.policy()` 回显 `AccessKeyId` 不改** —— 任务单把它写成「回显 AK」的缺陷，但 PostObject 签名协议本来就要求前端带 `AccessKeyId` + `policy` + `signature`，`SecretKey` 不出服务端（`OssServiceImpl.java:76`）。照任务单动手会改坏上传协议。真缺的是 policy 条件里没有 content-type / key 后缀约束，那属上传策略设计，登记未做。
2. **ES 与 DB 的同步链路** —— 🔴 **09-24 批21 已改口：这条不再成立**（乙档「商品写成功后异步刷单条」落地，见 [decisions.md D53](../decisions.md)）。**改前事实留档**：当时 `grep` 证明 mall-admin 完全不通知 mall-search，**2026-09-21 23:4x 已复现**：`UPDATE pms_product SET price=3789.00 WHERE id=26` 之后 ES 文档与 `search/simple` 仍返回 `3788.0`（缺口是行为事实，不是推断）。补它是功能开发（要定被调方鉴权形态：Feign 走直连、不经网关，等于把敞口从"直连端口"扩到"服务间调用"），不是缺陷修复。口径已递给用户，见 `error/…B5后…` §4。**改后现证（09-24 08:2x E 档真起，admin:8080 + search:8081 + ES:9200）**：直连 SQL 把 26 号改成 `3789.00` ⇒ ES 仍是 `3788.0`（漂移对照，说明"跟着变"不是恒真）；经 `POST /product/update/26` 改 `3790.00` ⇒ ES 1s 内变 `3790.0`；`/product/update/publishStatus?ids=26&publishStatus=0` ⇒ **文档从 ES 消失**（下架这一支必须 admin 侧判，`create(id)` 对下架商品只回 `data:null` 且不删旧文档）；再上架 ⇒ 文档回来。停掉 mall-search 再改价 ⇒ 业务写仍 `code:200`、DB 落了 `3791.00`、ES 保持旧值、admin 日志 4 条重试 + 1 条「ES 同步放弃」= **失败只告警不回滚**。
3. **热搜的「按会员限频」做不了** —— mall-search 没有 sa-token 依赖，`record()` 拿到的只有 IP；而经网关的匿名流量共用网关那一个地址（D27）。任何"按客户端"的配额在这个前提下都是假粒度，真正的修法前置是网关配 `trusted-proxies`。

### 7.2 鉴权面的准确表述（别把两件事混成一件）

### 7.3 统一步验实测读数与三条「调用方必须知道」的事实（2026-09-21 23:30~23:46，环境 es+minio+gateway+search+admin）

| 判据 | 读数 |
|---|---|
| `T-32` 分批 | `POST /esProduct/importAll` → `code:200 data=20`；`search.import.batch-size` **默认 200 ⇒ 20 条商品只会打 1 条进度日志**，本轮用 `-Dsearch.import.batch-size=5` 强制切批拿到 **4 条** `5/id=30 → 10/35 → 15/40 → 20/45`（`afterId` 单调）；`-Xmx256m` 下 0 OOM、0 条 `ERROR`；ES 父文档 `count=20` = DB 已发布商品数 20 |
| 属性完整性 | `attrValueList` 长度 vs `pms_product_attribute_value` 行数：**26=5/5、30=6/6（第一批最后一个）、31=6/6（第二批第一个）、45=5/5** ⇒ 「按商品切批、不对 join 结果加 LIMIT」成立 |
| `T-34` 高亮 | 商品名改 `XSSPROBE<script>alert(1)</script>TAIL` 重建后：`highlightName` = `<em>XSSPROBE</em>&lt;script&gt;alert(1)&lt;/script&gt;TAIL`。🔴 **同一响应体里 `name` 字段仍是原文裸 `<script>`** ⇒ **前端只渲染 `highlightName`**（`mall-app-web/src/pages/product/list.vue:52-54` + `utils/highlight.ts` 已是这么做的，但真机 DOM 未实测）|
| `T-35` 动词 | `GET /esProduct/delete/26` → **HTTP 405**（Boot 原生 error body，不是 `CommonResult` —— mall-search 不扫 `com.dev.mall`，与 §87 的「刻意不扩扫描面」一致）；`POST` 同路径 → `code:200` 且 `found:false`；文档已恢复 |
| `T-36` 上传 | 带后台 token：真 PNG → `code:200` 且对象键是 `20260921/<服务端 UUID>.png`（客户端名只回显在 `name`）；`evil.html` → `code:404 只允许上传图片（jpg/png/gif/bmp/webp）`；multipart filename `../../evil.png`+合法 PNG 内容 → 键仍带日期前缀、URL 无 `..`、容器内 `find / -name 'evil*'` **0 命中**；`delete objectName=../x/y` → `code:404 objectName 不合法`；**匿名经网关 → `code:401`** |
| `B4覆盖` 守卫 | `pageSize=100000/101` → `code:404 pageSize 必须在 1~100 之间`、`pageNum=0` → `code:404 pageNum 必须从 1 开始`、`pageSize=20` → `code:200 list=20`；`POST /delete/batch?ids=`（逗号 201 个）→ `code:404 单次批量操作最多 200 条`；**3 个不存在的 id** 穿过守卫（`code:200`）且 ES 仍 20 篇。🔴 **批115 补**：`pageNum` 本身无上界 ⇒ `pageNum×pageSize`（即 ES 的 `from+size`）超 `max_result_window=10000` 时改前是 ES 侧 `search_phase_execution_exception` 一路裸成 HTTP 500；现在三个入口（3 参/8 参 search、recommend）共用 `guardedPageable`，前置转 `code:500 翻页过深：最多只能取前 10000 条`（HTTP 200），**边界 `from+size==10000` 仍放行**（真 ES 实测） |

四条给调用方的硬事实：

1. **`/minio/delete` 对不存在的对象也返回 `code:200`**（S3 语义）⇒ 「删掉了」不能看响应，只能列桶回读。
2. **`importAll` 的批大小是配置项 `search.import.batch-size`（默认 200），不是常量** ⇒ 目录上万时才会出现多条进度日志；用它做判据要么调小配置，要么承认「一批到底」也是正确形态。
3. **热搜配额是 per-(clientIp) 一个窗口 20 个「不同的词」**（`max-words-per-window`），跑防刷判据时**先清 `mall-dev:search:hotword:dedup:quota:<ip>` 再测形态过滤**，否则「词被拒」是配额假阴性（本轮第一次就踩了这个）。
4. 🔴 **配额键的 TTL 是「首设 + 补偿」**（批115）：`incr` 后若发现键没有 TTL（`ttl<0`，即「incr 成功但 expire 前失败/进程挂掉」的残留）会补设 `dedup-seconds`；TTL 正常时**不**续期 —— 别把固定窗口读成"每来一次就续期的滑动窗口"。

- **走网关**：`/mall-search/**` 除 `search/**`、`recommend/**` 外都要求**后台登录态**（`SaTokenConfig.java:66`），会员 token 也不行 ⇒ 任务单的「接口无鉴权」**不成立**。
- **绕过网关**：mall-search 自身不做任何鉴权。2026-09-20 那次杂散写入已经实测过**直连 `127.0.0.1:8081` 可读**（`score=2` 的成因，见 §6.5），写侧则已在 2026-09-21 统一步验实测出**当时确实敞着**（匿名 `POST /esProduct/delete/26` → `code:200` 且 `_doc/26` 回 `found:false`，真删）。🔴 **2026-09-22 第②步收掉了这个敞口**（口径由用户选定：挪前缀，不给守卫加第二条 pattern），五条读数见本节末。入站规则仍按端口逐个配（B2 的 Q-04：admin `0.0.0.0:8080` 在听、portal 被防火墙挡住）⇒ **"外部连不上"不是结论**，本步收的是"就算连上了也要凭据"。

### 写侧覆盖面（2026-09-22 第②步收口，直连 `:8081` 真实读数）

| 判据 | 读数 |
|---|---|
| 正向：带凭据 `POST :8081/internal/esProduct/create/26` | `HTTP 200` + `code:200` 且回整篇文档（`productSn":"6946605"`）⇒ **进到业务层**，守卫没误伤 |
| 反向①：同一条不带凭据 | **真 HTTP 401** `{"code":401,"message":"缺少内部凭据"}` |
| 反向②：同一条带错凭据 | **真 HTTP 401** `{"code":401,"message":"内部凭据无效"}`（响应不回显凭据值） |
| 🔴 阳性对照（读侧不该被护） | `GET :8081/esProduct/search/simple?keyword=小米` → `HTTP 200 + code:200 total=6` ⇒ 上面的 401/404 不是「服务连不上」 |
| 老路径已消失 | `POST :8081/esProduct/{importAll,delete/26,delete/batch,create/26}` 四条全 **真 HTTP 404**（Boot 原生 error body，非 `CommonResult` —— 该服务不扫 `com.dev.mall`） |
| 同形状正向对照（新前缀确实存在） | `POST :8081/internal/esProduct/delete/batch?ids=990001`（不存在的 id）→ `code:200`，`GET /pms/_count` 前后都是 **20** ⇒ 没顺手删掉真数据 |
| 纵深：经网关 `:8201/mall-search/internal/esProduct/create/26` | 不带用户 token 与**带对内部凭据**两种都是 `code:401 暂未登录或token已经过期` ⇒ 内部凭据不能替代登录态；这两次没让服务侧计数上涨（下一条），两条互印 |
| 指标 | `GET :8081/actuator/metrics/internal.auth.fail` → `COUNT=2.0`，`availableTags` 只有 `reason: [missing-header, token-mismatch]`（凭据值不进 tag） |
| 🔴 fail-loud（逐服务必验） | 不给 `MALL_INTERNAL_TOKEN` 起 mall-search → `Application run failed` + `Could not resolve placeholder 'MALL_INTERNAL_TOKEN'`，`mvn exit=1` ⇒ 与 admin/portal 同形，不会悄悄变成「凭据等于空串」 |

⚠️ **一处与 admin/portal 的运维差异**：那两个服务的凭据真值由 `mall-{admin,portal}-dev.yaml` 下发（零 env 起得来），而 `mall-search-dev.yaml` 不在已授权的 Nacos 写入范围内 ⇒ **起 mall-search 必须显式给 `MALL_INTERNAL_TOKEN`**（见 `docs/operations/runbook.md` §1 与 `decisions.md` D41）。

取证：`logs/2026-09-22-Q10后第2步-search写侧内部凭据守卫.md`；路径契约回归网见 `docs/testing.md` §22。

### ES 链路断言进回归网（2026-09-23 11:0x~11:2x，真 ES + 真 MySQL，零共享库接触）

B5 那批只有 curl 黑盒读数的两条，本批固化成 `SearchEsChainIT`（`mall-search/src/test/java/com/dev/mall/search/it/`）——
中间件由 Testcontainers 自起（独立 `mysql:8.0` 灌 `document/sql/` 四份 SQL + `mall-es-ik:8.12.0`），
**不打任何 SQL 到共享 mall 库，也不起共享 `mall-es`**。ES 必须用带 IK 插件的镜像：`EsProduct.java:31` 的
`analyzer = ik_max_word` 在无插件的官方镜像上建索引即 400。

| 断言 | 断什么 | 本批读数 |
|---|---|---|
| `batchedImportCoversEveryPublishedProductAndKeepsAttrValuesWhole`（`T-32`） | `batch-size=5` 下 `importAll()` 的返回条数 = 库里 `delete_status=0 AND publish_status=1` 的条数、`repository.count()` 同值；再取「属性值最多」的那个商品，断 ES 文档的 `attrValueList` 条数 = 库里 `COUNT(DISTINCT pav.id)` | 首批 `getPublishProductIdsAfter(0,5)` 恰 5 个 id 且升序；进度日志 `已写入 5/10/15/20 条`（四批），末批 `Total: 0` 正常收敛 |
| `serverSideHighlightEscapesNameTagsAndKeepsOnlyEmMarkers`（`T-34` 服务端半边） | 容器库里把商品名写成带 `<script>alert(1)</script>` 的串 → `create(id)` → `search("耳机",…)`，断这条**真被命中**（阳性对照，防「没搜到所以没标签」的假绿）、`highlightName` 含 `<em>`、不含裸 `<script>`、含 `&lt;script&gt;` | 单跑 `Tests run: 2, Failures: 0, Errors: 0`（45.89s，`.qoder-tmp/it-b9-search.log`） |

🔴 **变异证明做过**：把 `sanitizeHighlight` 的 `HtmlUtils.htmlEscape` 摘掉 ⇒ 第二条当场 `Failures: 1`（`.qoder-tmp/it-b9-mutation2.log`），
字节级还原后 `git diff --stat -- mall-search/src/main/` 为空 ⇒ 生产代码一行未改，本批只加测试与依赖。

复跑命令（IT 带 `@Tag("integration")`，默认门禁不跑它）：

```
mvn -o -pl mall-search test "-Dtest=SearchEsChainIT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false"
```

现行真数（2026-09-23 11:19~11:21 实跑）：`-pl mall-portal,mall-search -Dtest=*IT` 合跑 **58/58**、默认门禁 **84** 不回退。


## 8. `GET /aiSearch` —— AI 混合检索口（M4 A2.1 · 2026-09-29 落码并实测）

> 代码：`controller/AiSearchController.java`（类级根路径，**不在** `/esProduct` 下）+ `service/AiSearchService.java`。
> 网关白名单：`/mall-search/aiSearch`（`mall-gateway/src/main/resources/application.yml`）—— **匿名可达是刻意的**。

- **契约**：`GET /aiSearch?query=<非空>&corpus=product|faq|comment&pageNum=1&pageSize=10`，
  可选请求头 `X-AI-Ticket`（会员从 `POST /mall-portal/member/ai/ticket` 换，**D114 剔对话链后该票的 scope 是 `["search"]`**，见 `docs/api/ai.md` §1）。
- **返回**：`CommonResult<AiSearchResult>`，`data{fallback, reason, traceId, corpus, hits[], list[], total, pageNum, pageSize}`。
  降级时**另带响应头** `X-AI-Fallback: true`（头与字段同义、同时给）。
  **谁调它**：H5 搜索页只在「有关键词 + 默认排序 + 有票」时用它（其余情况走 `/esProduct/search`，理由见 `docs/api/ai.md` §9 的「调用方与路由」）。
  🔴 **本口不含 `insight`**（2026-09-29 FA3 收口时把上一版那个恒 null 的字段删了）：AI 洞察走**独立端点**
  `POST /mall-ai/retrieval/insight`（见 `docs/api/ai.md` §1 与 §6）—— 检索链路必须零 generation（判据⑤-1），
  洞察带自己的超时与降级，坏了不影响结果列表。⛔ 留一个永远为 null 的字段，只会让人误读成「这里支持洞察」。
- 🔴 **`list[]` 的元素现在带 `highlightName`**（批72-补 · 2026-10-01）—— 与 `/esProduct/search` **同构**。
  改之前 AI 路径只用 `findById` 取裸文档 ⇒ **同一个搜索页：匿名走 BM25 有高亮、登录带票走 AI 路径没高亮**，
  差别取决于走了哪条路。现在展开商品走 `EsProductService#highlightByIds`：
  **同一段** ES 高亮构造（与搜索口共用 `withNameHighlight`，⛔ 不在 Java 侧拿 `query` 去 `name` 里做替换 ——
  高亮是 IK 分析器的产物，Java 侧拼必然与真实搜索不一致）。
  🔴 **没有多一跳**：仍是一次 ES 查询（把 `findAllById` 换成 `terms + highlight` 的 `NativeQuery`），
  顺序仍以**命中顺序**为准（ES 不保证按入参顺序回）。词不在文档里 ⇒ `highlightName` 为 `null`，前端回退用 `name`。
  🔴 **契约层的两条判据（必须一起读）**：`list` 声明的是 `List<EsProduct>` 而高亮在子类 `EsProductVO` 上 ⇒
  **只有 Jackson 按运行期类型序列化，前端才拿得到**（前端是 `v-if="item.highlightName"`，拿不到就静默回退成 `name`、
  页面照常但高亮没了）。所以另有两条**真序列化**判据钉住：AI 路径与**回落路径**的 `list[]` 在 JSON 里都真的带 `highlightName`
  （🔴 回落那条一直是 VO ⇒ `mall-app-web/src/pages/product/list.vue:233` 那句「回落不带高亮」是**过期注释**，
  ⛔ 本仓未改前端仓那个文件，只记事实）。
  取证：`logs/2026-10-01-批72补2-AI检索展开带高亮.md`（真 ES 的 `SearchEsChainIT` 4/4，含"换查不到的词就无高亮"的阳性对照；
  §6 追记 = 契约层补验与变异）。
  🔴 **像素层已实测（批72-补8 · 2026-10-01 20:5x，真浏览器）**：H5 `dev:h5` + gateway/portal/search 三 JVM + `mall-ai` + `ollama` 全起，
  `b1probea` 登录后搜「小米」⇒ 走 `/aiSearch`（网络读数 `GET /mall-search/aiSearch?query=小米&…` **200**；页面出现「AI 洞察」条 = `useAiSearch` 为真）。
  **DOM 读数**：5 张卡片标题全是 `UNI-RICH-TEXT`，内含 `<span style="font-style:italic; color: rgb(246,60,65)">小米</span>`
  （`utils/highlight.ts` 的 `<em>`→`<span>` 产物）；**阳性对照**：分类浏览（`?sid=19` → portal MySQL 那条腿，无 `highlightName`）
  同一位置渲染成 `UNI-TEXT`、**红色 span 数 = 0** ⇒ 两分支确实按 `v-if="item.highlightName"` 分流、不恒真。
  🔴 **回落路也量了（批72-补9 · 2026-10-01 21:1x）**：同样起 gateway/portal/search + `dev:h5` 但**不起 `mall-ai`** ⇒ `/aiSearch` 必回落。
  DOM 仍是 6 卡全 `UNI-RICH-TEXT` + 红 span「小米」；**归属证据** = 提示条文本「**AI 检索暂不可用，已按普通搜索展示**」
  （它只在 `aiFallback=true` 时出现，而 `aiFallback` 只由 `/aiSearch` 响应的 `fallback` 赋值、ES 那支恒 `false`）⇒ 走的确是该口且 `fallback=true`。
  两条路卡序不同（本批 vs 补8 的 34/33/28/39/27）⇒ 不同源。截图 `.qoder-tmp/b88/h5-aisearch-fallback-pixel.png`。
  ⛔ 第三条腿（`/esProduct/search`，匿名或显式排序）没单独量像素 —— 服务端高亮有 `T-34`、渲染组件与前两路同一个，**故意不重复**。
  截图 `.qoder-tmp/b88/h5-aisearch-pixel.png`；⇒ §159 那句「真机 DOM 未实测」**在 `/aiSearch` 这条上已闭环**。
- 🔴 **永不 5xx**（D72 同形口径）：票没带 / mall-ai 连不上 / mall-ai 自己降级 / 上游 4xx·5xx / 响应形状不认识
  —— 五种都回落本机 BM25 并回 **HTTP 200**。`reason` 取值（前端据此分辨要不要重新换票）：

| reason | 含义 | 谁产生的 |
|---|---|---|
| `not-configured` | 未配 `mall.ai.base-url` ⇒ AI 检索能力未开 | 本服务 |
| `ticket-missing` | 调用方没带票（**不发上游请求**，省一次必然 401 的 RTT） | 本服务 |
| `upstream-unreachable` | 连不上 / 超时 / 响应不是 JSON | 本服务 |
| `upstream-http-401` / `-403` / `-4xx`·`-5xx` | 上游回了错误状态（401=票坏了、403=scope 不足） | 本服务 |
| `upstream-bad-shape` | 上游 200 但既无 `fallback` 位也无 `hits` 数组 | 本服务 |
| `upstream:<原话>` | mall-ai 自己降级，理由**原样透传**（实测取值 `search-unavailable`） | mall-ai |
| `;no-local-fallback-for-corpus` | 后缀：`corpus≠product` 时本机没有可回落的索引 ⇒ 空 list（⛔ 不拿商品顶 FAQ） | 本服务 |

### 8.1 🔴 两条与既有接口**不同**的语义（都有一手读数）

1. **pageNum 是 1 基**，本口在服务层做 `pageNum-1`。
   起因是实测出来的坑：`EsProductServiceImpl#search` 把 pageNum 直接喂 `PageRequest.of(pageNum,…)`（**0 基**），
   而 `RequestParamGuardInterceptor` 又拒显式传 0 ⇒ 在 `/esProduct/search` 上「0 基首页」**只能靠不传该参数表达**
   （2026-09-29 实测：不带 pageNum → `pageNum=0, ids=[28,33,40]`；`pageNum=0` → `code:404 pageNum 必须从 1 开始`；
   `pageNum=1` → `pageNum=1, ids=[27,34,39]`，即**第二页**）。`/aiSearch` 不再复制这个坑。
   ⚠️ 由此暴露一条**跨仓待办**：`mall-app-web/src/apis/product.ts:47` 的 `pageNum: Math.max((pageNum||1)-1, 0)`
   会让**首页发 `pageNum=0`**，而 :8081 实测该值被守卫拒（`code:404`）⇒ H5 的 ES 搜索首页很可能拿不到结果。
   本批**没跑 H5 页面确认**（前端未起）⇒ 只登记，未修，不声称。
2. 🔴 **【2026-09-29 21:4x 更正：本条原结论是错的，原文附后】** 原文：「**回落路径的排序不稳定**：同一 query 两次调用、
   同一页，BM25 给回的 id 顺序会变（实测 `[28,33,40]` vs `[33,27,28]`……）」——**这条是假发现**：
   那两个数来自**两条不同的查询构造器**（`[28,33,40]` 是 `/esProduct/search` 的 8 参重载、
   `[33,27,28]` 是我当时那版回落调的 3 参重载），不是同一请求的两次调用。
   逐条重测（2026-09-29 21:3x~21:4x，`:8081` 同 keyword 同页各连打 5 次）：
   `/esProduct/search` → `[28,33,40]` **5/5 稳定**；当时那版 `/aiSearch` → `[33,27,28]` **5/5 稳定**；
   ES 侧直查 `_score` 也**无同分**（`3.5499 / 2.3645 / 2.3574 / 2.2479 / 1.7277 / 0.9758`，全互异）。
   ⇒ 真实结论是 **③**（见下），不是「不稳定」。
3. 🔴 **真实的那条：两条路用的查询构造器不同**（本次已修）。
   `EsProductServiceImpl#search(keyword,pageNum,pageSize)`（3 参）走派生查询 `findByNameOrSubTitleOrKeywords`（朴素 bool/should）；
   而 C 端搜索页走的 `/esProduct/search` 是 8 参重载的 **function_score**（`name×10 / subTitle×5 / keywords×2`、`scoreMode=Sum`、`minScore=2.0`）
   ⇒ 算分不同 ⇒ **降级时列表顺序会与正常搜索不一致**（用户视角：AI 一降级，结果就重排一遍）。
   已把回落改成调 8 参重载（`sort=0`、无 filter）⇒ 实测两条路现在**同为 `[28,33,40]`（各 3/3 稳定）**。
   判据⑤-2 的「排序逐位相同」仍只覆盖 **AI 路径**（那里的同分由 `fusion.py` 按 doc_id 升序裁定）——
   ⛔ 别把它写成覆盖 BM25 回落；回落这一半钉的是「**与正常搜索同序**」，不是「跨调用同序」。

### 8.2 一手读数（2026-09-29 21:0x~21:2x，本机 mall-search:8081 + mall-ai:8000 + 云机 ES:9200）

| # | 输入 | HTTP | `X-AI-Fallback` | `fallback` / `reason` | 列表 |
|---|---|---|---|---|---|
| P1 | 无票，`query=小米` | 200 | `true` | true / `ticket-missing` | BM25 `total=6` |
| P2 | 票签名错（三段 JWT 形状） | 200 | `true` | true / `upstream-http-401` | BM25 `total=6` |
| P3 | 合法 `search` 票，`query=500 以内的耳机` | 200 | **无** | false / null | AI 路径 `hits=5`、`list=[44,28,41,37,42]` |
| P4 | 只有 `chat` 票 | 200 | `true` | true / `upstream-http-403` | BM25 `total=6` ⇒ **scope 门在本跳是真拦** |
| P5 | `corpus=faq` + 合法票 | 200 | `true` | true / `upstream:search-unavailable;no-local-fallback-for-corpus` | 空（诚实结果） |
| P6/P7 | `pageNum=1` / `=2`，`pageSize=3` | 200 | `true` | true / `ticket-missing` | `[33,27,28]` / `[40,34,39]` ⇒ 1 基换算对 |
| P8 | **mall-ai 进程不在** + 任意票 | 200 | `true` | true / `upstream-unreachable` | BM25 `total=6` |
| P9 | 起回 mall-ai 后同一请求 | 200 | **无** | false / null | AI 路径，top-5 与 P3 **逐位相同**（第二次读数） |

- 探针 `.qoder-tmp/b75-e2e.py`（票用 mall-ai 自己的 config 从 Nacos 取密钥后自签，**不打印密钥/票本体**）。
- 🔴 **P3/P9 的前置**：ES 里必须有 `ai_product_vector`（由 `jobs/embedding_job.py --once` 建，20 条向量 / 8.71 s）。
  该索引在批71 第三段与 ⑤-4 轮的"清场"里被删过 ⇒ 删掉它 `/aiSearch` 的 AI 路径**恒回落**。
  本批**把它留在位**（它是 A2 的真实索引、不是探针残留；删了它 AI 路径就死）——
  要清掉用 `DELETE http://127.0.0.1:9200/ai_product_vector`。⚠️ 谁负责常驻对齐（`--interval`）**仍未定**，见 `plan/08` 批71 状态块。
- ⛔ **未跑**：断本地 Ollama 那一格（Ollama 是别人的进程，AGENTS §2 不许停它；它与 P5 收敛到同一个
  `SearchUnavailable` ⇒ 同一形状已有读数）；**「断云端 + 真 429」这一格在现行架构里没有承载体** ——
  检索热路径零 generation（§6.5 ④ 的 LLM 改写已移出、rerank 的 L2 云端只服务 A4/A5），
  `/retrieval/search` 根本不发云端请求 ⇒ 该格应改归 `aiInsight`（⑤-6/FA3）或批72 的 L2。


## 9. 向量索引的三张面：对齐链实测（2026-09-29 22:0x / 22:2x / 22:35）

三段，各管一段，**同步是"尽力"的**（下游坏了不回滚业务写，失败落 `pms_es_sync_fail_log`，见 D53/D54）：

1. **admin 写**：`POST /mall-admin/product/update/publishStatus?ids=&publishStatus=`（`PmsProductController.java:94`）
2. **刷 `pms`**：事务**提交之后**才动手（`ProductIndexSyncService` 的 afterCommit）——它自己判"该建还是该删"
   （search 侧 `create(id)` 对下架/软删商品查不出行、会把旧文档留在 ES 里），发 Feign `POST /mall-search/internal/esProduct/{create|delete}/{id}`。
3. **刷向量**：`mall-ai/jobs/embedding_job.py` 按 tick 比 `pms` ↔ `ai_product_vector`（触发源 A，见 D73）。

**一手上游读数**（目标商品 id=27，作业 `--interval 30` 在跑；改前 `pms` 有文档、向量有文档）：

| 动作 | `pms` 反映 | 向量索引反映 | 合计 |
|---|---|---|---|
| 下架（`publishStatus=0`，admin 回 `code:200 count=1`） | **0.31 s** 后文档消失 | **26.19 s** 后向量删除（一个 tick） | **26.8 s** ⇒ 判据⑤-4「增量 ≤1 分钟」**成立** |
| 还原（`publishStatus=1`） | 0.32 s 后文档回来 | 32.76 s 后向量回来 | — |

**数据安全（同批读数）**：改动只经 admin 接口、只动 `pms_product.publish_status` 一行；
改后回读 `id=27 → publish_status=1, delete_status=0`、在架商品数 **20**（回到基线）、
🔴 保护行 `pms_sku_stock` 98/102 的 `stock/lock_stock` = **85/-24** 与 **99/-8**（脏值完好、未触碰）、
失败账里 id=27 的两行是 **2026-09-24 的旧记录且 `status=RESOLVED`**（本次两次写都没造新行）。

✅ **faq 面与 comment 面都已覆盖（见 §9.1 / §9.2）** ⇒ 判据⑤-4 的「三条写路径各测一次」**三条都有真读数**。


### 9.2 comment 面：`pms_comment` → `ai_comment_vector`（2026-09-29 22:35 实测）

| 段 | 是什么 |
|---|---|
| 写口（触发） | `POST /mall-portal/comment/create`（会员登录态；只认**自己的、订单状态 ∈ {1,2,3} 且未删除**的订单项） |
| 源 | 🔴 `GET /mall-portal/internal/comment/for-index`（`InternalCommentController`，要 `X-Mall-Internal-Token`）⇒ 全部 `show_status=1` 的评价（含正文） |
| 为什么不用 C 端那个口 | `GET /comment/list/{productId}` 是**按商品**分的、且面向匿名用户，当全量源既慢又语义不对 |
| 切块 | **一条评价一块**（正文是短文本，拆段反而把一句话切碎）；文档 id = `{评价 id}-0`，指纹 = `sha1(product_name ＋ content)` |
| 索引 | `ai_comment_vector`（单一定义在 `mall-ai/app/retrieval/comment_face.py`；`FACES['comment']` 也读它） |

**一手读数**（作业 `--interval 30 --face all`；源是**活库**）

| 动作 | 读数 |
|---|---|
| 首趟建索引 | `rows=4 chunks=4 vector=0 embedded=4` / **4.26 s** |
| 第二趟（增量） | `embedded=0 unchanged=4` / **0.24 s** |
| **真发一条评价**（会员 `b1probea` 在 order_item 133 上，`code:200`；`pms_comment` 4→5） | 它的那一块出现于 **24.7 s** 后的下一趟 ⇒ 判据⑤-4「增量 ≤1 分钟」**在 comment 面成立** |
| **检索面第三张面** | `POST /retrieval/search` `corpus=comment` ⇒ HTTP 200、`hits=5`（`bm25=[6]`、`knn=[6,5,1,3,10]`）⇒ 判据⑤-3「三张面各召得回」**三张齐**；顺带现证**两路真的不同路**（⑦-② 的那条形状） |
| 还原（按 id 删掉那条探针评价） | `pms_comment` 5→**4**；它的块在 **18.3 s / 31.4 s**（两次）后从索引消失 |

🔴 **现场抓到的一个真缺陷（已修）**：三张面原先**串行且不各自兜错** ⇒ `faq` 面连不上源（例如 admin 没起）时它每趟都抛，
排在它**后面**的 `comment` 面**永远轮不到** —— 一张面坏掉把另一张面静默拖停，日志上只留一句「某面失败」，很难归因。
修法：`run_faces` 逐面兜错（常驻循环 `tolerate_failures=True`；一次性测量档 False ⇒ 失败要看得见、CLI 非零退出）。

## 10. B-MT2 商家字段的索引迁移（mapping 更新与全量重建）

`EsProduct` 新增 `merchantId`（long）与 `merchantName`（keyword）；`EsProductDao.xml` 查询左连接 `ums_merchant`，
`merchant_id=0` 展示「平台自营」，非 0 但商家行缺失/店名为空展示「未知商家」。已有 ES 索引不会因代码合并自动获得新字段，
上线/重建时按下面任一路径处理，并在执行后把读数记进 `方案/02-已完成项证据归档.md`：

1. **在线补 mapping（不删数据）**：向现有 `pms` 索引提交 `PUT /pms/_mapping`：
   ```json
   {"properties":{"merchantId":{"type":"long"},"merchantName":{"type":"keyword"}}}
   ```
   然后调用全量重导：`POST http://<mall-search>:8081/internal/esProduct/importAll`，请求头带 `X-Mall-Internal-Token`
   （值只在 Nacos/环境变量，⛔ 不进仓库）；重导天然覆盖旧文档并补齐两个字段。
2. **删索引重建**：停写窗口内删除 `pms` 索引，再重启 `mall-search` 让 Spring Data Elasticsearch 按实体注解重新建
   mapping，随后同样调用上面的 `importAll`（全量重建属于 B-MT8 的交付项；本批容器内 ES 已实测导入与字段返回）。

校验：`GET /pms/_mapping` 能看到 `merchantId`/`merchantName`；搜索响应每条命中含两字段；`GET /internal/esProduct/exists?ids=...`
抽查重导前缺字段的文档已存在；文档数与数据库已发布商品数一致。
