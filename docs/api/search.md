# 搜索域接口（mall-search）

> 状态：**检索与高亮已实测（2026-09-20 17:0x，队列 Q3）**；热搜词与防刷未做（队列 Q3b）。
> 包路径 `com.dev.mall.search`；服务端口 **8081**，网关前缀 `/mall-search/**`（`mall-gateway/src/main/resources/application.yml:38-43`，`StripPrefix=1`）。

## 1. 接口清单（实况，`controller/EsProductController.java` 类级映射 `/esProduct` 见 `:25`）

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/mall-search/esProduct/importAll` | 需登录 | MySQL → ES 全量重导，返回导入条数（`:31`） |
| GET | `/mall-search/esProduct/delete/{id}` | 需登录 | 按 id 删文档（`:39`） |
| POST | `/mall-search/esProduct/delete/batch` | 需登录 | 批量删（`:47`） |
| POST | `/mall-search/esProduct/create/{id}` | 需登录 | 单商品重建索引（`:55`） |
| GET | `/mall-search/esProduct/search/simple` | 匿名 | `keyword` + 分页（`:67`），走 repository 派生查询，**无高亮** |
| GET | `/mall-search/esProduct/search` | 匿名 | 综合搜索/筛选/排序（`:78`），**带 `highlightName`** |
| GET | `/mall-search/esProduct/recommend/{id}` | 匿名 | 按商品 id 推荐（`:91`） |
| GET | `/mall-search/esProduct/search/relate` | 匿名 | 聚合品牌/分类/属性（`:101`） |

匿名边界以配置为准：白名单只有 `/mall-search/esProduct/search/**` 与 `/mall-search/esProduct/recommend/**`（`application.yml:69-70`），其余 `/mall-search/**` 由兜底登录校验拦住（`SaTokenConfig.java:54`）。

> ⚠️ **给 Q3b 的硬约束**：新增 `/esProduct/hotwords` **不匹配** `search/**` 这条白名单 → 免登录的前端调它会拿到 `code:401`。两条出路：把热搜接口命名成 `/esProduct/search/hotwords`（复用既有白名单形状，零配置改动），或显式加白名单项（属路由/白名单变更，须同步 `docs/architecture.md`）。

## 2. `GET /esProduct/search` 契约

入参：`keyword`、`brandId`、`productCategoryId`、`pageNum`（默认 0）、`pageSize`（默认 5）、`sort`（0 相关度 / 1 新品 / 2 销量 / 3 价升 / 4 价降）。

返回 `CommonResult<CommonPage<EsProduct>>`，`data.list[]` 的元素运行时是 **`EsProductVO`**（`domain/EsProductVO.java`，继承 `EsProduct` 只多一个字段）：

| 字段 | 类型 | 说明 |
|------|------|------|
| `highlightName` | string，**可缺省** | `name` 的高亮片段，形如 `<em>小米</em>8 全面屏…`。**含 HTML 标签，前端必须用 `<rich-text>` 渲染**，用 `<text>` 会把标签当字面量 |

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
- **`search_analyzer` 只在重建索引时才落地**：mapping 属性不会因改注解而更新到已存在的索引上，必须先 `DELETE /pms` 再 `POST /esProduct/importAll`（代价与判据见 `docs/decisions.md` **D26**）。
- 索引数据口径：`importAll` 走 `EsProductDao.xml:41` 的 `where delete_status = 0 and publish_status = 1` → MySQL 实测 `total=38 / published=20` → 索引里是 **20 个商品**（`GET /pms/_count` 与 `match_all` 都得 20）。⚠️ 别看 `GET /_cat/indices` 的 `docs.count=110` 就以为有 110 个商品 —— 那是 **Lucene 文档数**，`attrValueList` 是 `nested`，实测 = 20 父 + **90 个 nested 子文档**（nested 聚合 `value_count` = 90）。重导前后 `docs.count` 与 `store.size` 完全一致 → 索引内容未变（细节见 `docs/decisions.md` **D26**）。

## 4. 高亮实现约束（非显而易见）

主查询是 `function_score` 且只有 `functions[].filter`、**顶层没有 query** → ES 高亮器拿不到检索词，整块 `highlight` 会**静默丢失**（不报错、命中数正常、就是没有片段）。修法：给字段单独指定 `highlight_query`。Java 侧落点是 `EsProductServiceImpl.search(...)` 里的 `HighlightFieldParameters.builder().withHighlightQuery(new NativeQuery(QueryBuilders.multiMatch(...)))`。取舍与被否方案见 `docs/decisions.md` **D25**。

spike 三件套（五步跑绿才动业务代码，命令与断言在 `logs/2026-09-20-search-highlight.md`）：`document/es/pms-spike-mapping.json`、`document/es/pms-spike-bulk.ndjson`、`document/es/pms-spike-query.json`。

## 5. 依赖版本事实

`elasticsearch-java` 在**全仓 pom 里没有任何显式声明**（`grep -rn "elasticsearch-java|co.elastic.clients" --include=pom.xml .` → 0 命中），版本由 BOM/`spring-boot-starter-data-elasticsearch` 传递决定；本地仓库只有 `~/.m2/repository/co/elastic/clients/elasticsearch-java/8.18.8` 这一个版本，故生效版本 **8.18.8**，与 8.12.0 服务端构成同 major 的版本倒挂，已在真实链路上跑通（第 2、3 节判据即证据）。
