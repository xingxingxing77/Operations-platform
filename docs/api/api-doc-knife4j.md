# 接口文档面（Knife4j / springdoc）现状与已知缺口

> 取证轮：2026-10-08 16:5x（纯只读审查，零代码改动）。计数工装 `.qoder-tmp/doc-coverage-probe{,2,3,4}.py` 与 `.qoder-tmp/probe5-pojo.py`，输出 `.qoder-tmp/doc-coverage-4.txt`、`.qoder-tmp/probe5-out.txt`。
> 本轮全部读数属**源码级**（文件:行号 + 脚本计数），凡标 🟡 的格**没有运行时读数** —— 要实锤得起 JVM 打 `/v3/api-docs`。

## 1. 装配形状（✅ 源码级现证）

| 层 | 位置 | 内容 |
|---|---|---|
| 版本 | `pom.xml:55-56` | knife4j **4.5.0** + springdoc-openapi **2.8.17** |
| 依赖治理 | `pom.xml:152-174` | `knife4j-gateway-spring-boot-starter`；`knife4j-openapi3-jakarta-spring-boot-starter` **排除内置 springdoc** 再手动指定 `springdoc-openapi-starter-webmvc-ui`（版本漂移是刻意的，别去掉这层排除） |
| 传递面 | `mall-common/pom.xml:39-43` | 文档栈挂在 common ⇒ admin/portal/search 三舱各自 inherit，新增服务不需要重复引 |
| 每模块配置类 | `mall-admin/…/config/SpringDocConfig.java:25-64`（portal/search/auth/demo 同名各一份） | `OpenAPI` info + bearer JWT `SecurityScheme`；`GlobalOpenApiCustomizer` 给**每条 operation** 补 `Authorization`（注释写明动机：Knife4j 配认证后不会自动加头） |
| 每模块 yml | admin `application.yml:87-103` / portal `:115-130` / search `:89-104` / auth `:25-42` / demo `:33-48` | `swagger-ui.path=/swagger-ui.html`、`api-docs.path=/v3/api-docs`、两者 `enabled: true`、`group-configs` 单组按包扫描 |
| 网关聚合 | `mall-gateway/…/application.yml:149-158`、`mall-gateway/pom.xml:63` | `strategy=discover` + `version=openapi3`、`excluded-services: mall-monitor`、tag/operation 按 `order` 排 |
| 访问入口 | `docs/architecture.md:44` | `/doc.html`（网关聚合页）、`/{service}/swagger-ui.html`、`/{service}/v3/api-docs[/{group}]` |

## 2. 注解覆盖率（16:5x 脚本实测，口径 = `@Operation` 数 与「方法级映射」数逐文件比对）

| 模块 | 控制器 | 方法级接口 | `@Operation` | 差 |
|---|---|---|---|---|
| mall-admin | 41 | 190 | 190 | 0 |
| mall-portal | 26 | 102 | 102 | 0 |
| mall-search | 3 | 10 | 10 | 0 |
| mall-auth | 1 | 1 | 1 | 0 |
| mall-demo | 4 | 11 | 11 | 0 |
| **合计** | **75** | **314** | **314** | **0** |

- 口径细节：本仓方法级映射绝大多数写成 `@RequestMapping(value=…, method=RequestMethod.X)`（上游 mall 的形状），**不是** `@GetMapping`；计数脚本第一版因此数出 0，是工装错不是代码错（已更正为「`method = RequestMethod` 与 `@Get/Post/...Mapping` 两类相加」）。
- `@Tag` 75/75；**空 summary 0 条**；springfox 老注解（`@ApiOperation`/`@ApiModelProperty`/`io.swagger.annotations`）**全仓 0 命中** ⇒ 没有"半迁移"状态。
- `@Schema` 落点：mall-mbg 实体 383、admin DTO 141、portal 119、search 23。
- 判据文件（`mall-*/src/test`）里 **0 条**断言碰过 `/v3/api-docs` 或 `doc.html` ⇒ 文档面一直在回归网之外，第 3 节那三格就是这么漂着的。

## 3. 三处已知缺口（2026-10-08 审查立，归属批见 §4）

**缺口 1（缺陷，本仓可自推）：portal 有 3 枚控制器写了文档但不会出现在文档里。**
`mall-portal/src/main/resources/application.yml:128-130` 只扫 `com.dev.mall.portal.controller` 这一个包，而在外的三枚是：
`com/dev/mall/portal/seckill/SeckillController.java`（5 条 `@Operation`）、`com/dev/mall/portal/ai/AiTicketController.java`（1）、`com/dev/mall/portal/ai/AiTicketInternalController.java`（2）⇒ **8 个接口对文档不可见**。
🟡 后果按 springdoc `packages-to-scan` 的包前缀语义推定，未起服务读数。

**缺口 2（缺陷，本仓可自推）：5 处查询参数 POJO 没摊平成 query 参数。**
`OmsOrderController.java:28`(`OmsOrderQueryParam`)、`OmsOrderReturnApplyController.java:37`(`OmsReturnApplyQueryParam`)、`PmsProductController.java:64`(`PmsProductQueryParam`)、`AlipayController.java:37,46`(`AliPayParam`)。
全仓 `@ParameterObject` **0 命中**；`default-flat-param-object` 只有 admin `:103` 与 auth `:42` 显式写了 `false`（portal/search/demo 没写，springdoc 默认同为 false）⇒ 这三张列表口最值钱的筛选字段在文档里不成参数。
注解全限定名**已在真仓 jar 现证**：`org.springdoc.core.annotations.ParameterObject`（`springdoc-openapi-starter-common-2.8.17.jar` 内的 `org/springdoc/core/annotations/ParameterObject.class`）——1.x 那个 `org.springdoc.api.annotations` 路径在 2.8.17 里**不存在**，照上游旧文档写会编译不过。

**缺口 3（暴露面，等拍 `T-59`）：文档口在所有 profile 匿名可达，且内部口没藏。**
三条源码级事实叠出来的：
1. `mall-gateway/…/application.yml:78-85` 白名单含 `/doc.html`、`/*/v3/api-docs`、`/*/v3/api-docs/default`、`/*/swagger-ui/**`、`/webjars/**`；
2. `mall-gateway/…/config/SaTokenConfig.java:50-55` 是 `addInclude("/**") + setExcludeList(白名单)` ⇒ 白名单路径**根本不进 `:61-66` 那段登录校验**；
3. `springdoc.*.enabled: true` 只写在基础 `application.yml`，**五个模块的 `application-prod.yml` 里零 springdoc/knife4j 覆盖**（grep 现证）⇒ prod profile 同样开着。
叠加面：14 枚 `Internal*` / `*DevOps*` / `RiskEvent*` / `StockReconcile*` 控制器都带 `@Operation`，而 `@Hidden` **全仓 0 命中**；也没有任何 knife4j 口令配置。
⚠️ 服务端口对外与否属**部署面**（`T-13` 剩的那半），本文件不作判断。

**另一条小的（归 243）：** `mall-ai/app/main.py:227` 的 `FastAPI(title="mall-ai", …)` 没关 docs ⇒ `/docs` 与 `/openapi.json` 默认在；网关 `application.yml:55-60` 有 mall-ai 路由（`StripPrefix=1`）但 knife4j `discover` 只按 `/v3/api-docs` 取 ⇒ 聚合清单里 mall-ai 那一栏取不到（🟡 未实测）。

## 4. 归属批与顺序

| 批 | 装什么 | 卡在哪 |
|---|---|---|
| **批241**（文档线-甲） | 缺口 1 + 缺口 2 落码，并新建两枚结构判据 IT（`ApiDocGroupIT` / `ApiDocCoverageIT`）把「新增控制器不在扫描包里」这类漂移钉住 | 不卡任何人；需要 IT 档（本机 Docker 引擎 + `mall-minio` 在位） |
| **批242**（文档线-乙） | 缺口 3：prod 关文档 / 文档口令 / `Internal*` 加 `@Hidden` | 🔴 等 `T-59` 拍档（`plan/05` 档 A） |
| **批243**（文档线-丙） | mall-ai 的 OpenAPI 进聚合，或明文裁定"AI 面不进 knife4j" | 要拍要不要做；成本要起网关 + mall-ai |

卡正文在 `plan/08-任务卡.md`；立线记 `docs/decisions.md` **D84**。
