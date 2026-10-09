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
✅ **批241（2026-10-08）已修并起服务实测**（原 🟡「按包前缀语义推定、未起服务读数」就此翻面）：`packages-to-scan: com.dev.mall.portal`（`mall-portal/src/main/resources/application.yml:130`）；判据 `ApiDocGroupIT` 2/2（40.69 s）——`paths_total=99`，`/seckill/sessions`、`/seckill/mine`、`/member/ai/ticket` 全在，阳性对照 `/cart/list`、`/comment/list/{productId}` 仍在；变异 M1（改回单包）⇒ 子包断言红、对照仍绿（还原 md5 逐字对）。❗ 连带读数（242 的输入）：加宽扫描把 **9 条 `/internal/**` 路径**一并带进 portal 文档 —— `/internal/ai/preference`、`/internal/ai/ticket/operator`、`/internal/ai/ticket/verify`、`/internal/comment-ai/fail-log`、`/internal/comment-ai/replay`、`/internal/comment/for-index`、`/internal/comment/{id}/reanalyze`、`/internal/order/query`、`/internal/returnApply/{id}/refund`。

**缺口 2（缺陷，本仓可自推）：5 处查询参数 POJO 没摊平成 query 参数。**
`OmsOrderController.java:28`(`OmsOrderQueryParam`)、`OmsOrderReturnApplyController.java:37`(`OmsReturnApplyQueryParam`)、`PmsProductController.java:64`(`PmsProductQueryParam`)、`AlipayController.java:37,46`(`AliPayParam`)。
全仓 `@ParameterObject` **0 命中**；`default-flat-param-object` 只有 admin `:103` 与 auth `:42` 显式写了 `false`（portal/search/demo 没写，springdoc 默认同为 false）⇒ 这三张列表口最值钱的筛选字段在文档里不成参数。
注解全限定名**已在真仓 jar 现证**：`org.springdoc.core.annotations.ParameterObject`（`springdoc-openapi-starter-common-2.8.17.jar` 内的 `org/springdoc/core/annotations/ParameterObject.class`）——1.x 那个 `org.springdoc.api.annotations` 路径在 2.8.17 里**不存在**，照上游旧文档写会编译不过。

✅ **批241（2026-10-08）已修并实测**：5 处形参全部加 `@ParameterObject`；`ApiDocCoverageIT` 2/2（38.43 s，admin `paths_total=190`）——`/product/list` 的 `parameters[].name` 含 `publishStatus/keyword/productSn`、`/order/list` 含 `orderSn/receiverKeyword/orderType`；落盘 JSON 另读出另三处：`/alipay/pay` 与 `/alipay/webPay` 摊出 `outTradeNo/subject/totalAmount`、`/returnApply/list` 摊出 `id/receiverKeyword/status/createTime/handleMan/handleTime`（⇒ 五处全有读数）。变异 M2（摘 `/product/list` 那枚注解）⇒ 该断言红、**变异态读数 `parameters=[productQueryParam, pageSize, pageNum]`**（即改前形状）、`/order/list` 绿（还原 md5 逐字对）。

**缺口 3（暴露面，等拍 `T-59`）：文档口在所有 profile 匿名可达，且内部口没藏。**
三条源码级事实叠出来的：
1. `mall-gateway/…/application.yml:78-85` 白名单含 `/doc.html`、`/*/v3/api-docs`、`/*/v3/api-docs/default`、`/*/swagger-ui/**`、`/webjars/**`；
2. `mall-gateway/…/config/SaTokenConfig.java:50-55` 是 `addInclude("/**") + setExcludeList(白名单)` ⇒ 白名单路径**根本不进 `:61-66` 那段登录校验**；
3. `springdoc.*.enabled: true` 只写在基础 `application.yml`，**五个模块的 `application-prod.yml` 里零 springdoc/knife4j 覆盖**（grep 现证）⇒ prod profile 同样开着。
叠加面：14 枚 `Internal*` / `*DevOps*` / `RiskEvent*` / `StockReconcile*` 控制器都带 `@Operation`，而 `@Hidden` **全仓 0 命中**；也没有任何 knife4j 口令配置。
⚠️ 服务端口对外与否属**部署面**（`T-13` 剩的那半），本文件不作判断。

✅ **批242（2026-10-08）已实施（`T-59` 乙档）并实测**：14 枚控制器全部加类级 `@Hidden`（admin 6 + portal 7 + search 1）；五份 `application-prod.yml`（admin/portal/search/auth/demo）各加 `springdoc.api-docs.enabled=false` + `swagger-ui.enabled=false`（gateway 那份不在内经）。
🔴 **对上面「文档口在所有 profile 匿名可达」的一手修正**：经网关匿名打 admin 文档口实测 = **HTTP 401 `{"code":401,"message":"缺少后台登录态"}`** —— 拦住它的是 **admin 自身的登录守卫**（`AdminAuthWebConfig` 拦 `/**`、文档口不在白名单；批28/批231 起在位），上面那段只追到网关层 ⇒ 该句**对 admin 不成立**；对 portal/search 那半仍成立（portal 档 IT 内匿名读 200、两舱均无登录守卫；live 档 portal 未取读数——8085 被并发会话占且跑的是旧代码）。
判据读数：K1 匿名经网关 = 401（上）；K2 `POST /mall-admin/admin/login` = `code:200 / token 183 字符 / tokenHead 'Bearer '`（与批236 同形）+ 错口令 `code:500 密码不正确！`；K3 被藏实测 —— **portal 99→90（−9 = 9 条 `/internal/**`）、admin 190→183（−7 = 6 条 `/internal/**` + `RiskEventController` 的 `/risk/event/list`）、search 10→6（−4）**，三档 `/internal/**` 全 0、路径集 only-in-after 全空（admin live 与 IT 两档同为 183）；K4 批241 两枚 IT 复跑 2/2 不回退。
⚠️ prod 那半（双关真拦住）**无 prod 环境可起**（T-46 定档）⇒ 静态 + 同形机制论证记账；`@Hidden` 那半全程实测。

🔴 **第六处（2026-10-08 18:2x 审查轮补）**：上面 §3 缺口 3 只列了五份服务侧 yml，**网关自己那页不在内经** —— `knife4j.gateway.enabled: true` 写在基座 `mall-gateway/…/application.yml:149-158`（profile 无关），而网关的 `application-prod.yml` 此前**从未覆盖**它 ⇒ prod 下 `/doc.html` 仍可匿名打开（内容已空：各服务 `/v3/api-docs` 全 404，但页面本身可达）。本轮按同族口径补上：`mall-gateway/src/main/resources/application-prod.yml` 加 `knife4j.gateway.enabled: false`（**dev 面照留**——开发禁区明文且有人真在用，只关 prod）。🟡 **无 prod 实例可起 ⇒ 机制性论证记账**（同批242 那半）；恢复后第一条命令：`SPRING_PROFILES_ACTIVE=prod` 起网关后 `curl -i :8201/doc.html` 应为 404，dev 档对照应 200。

**另一条小的（归 243）：** `mall-ai/app/main.py:227` 的 `FastAPI(title="mall-ai", …)` 没关 docs ⇒ `/docs` 与 `/openapi.json` 默认在；网关 `application.yml:55-60` 有 mall-ai 路由（`StripPrefix=1`）但 knife4j `discover` 只按 `/v3/api-docs` 取 ⇒ 聚合清单里 mall-ai 那一栏取不到（已由批243 实测：`urls` 非空对照 `[mall-admin]`、不含 mall-ai、+0/+60/+120s 三读稳定）。✅ **批243（2026-10-08）已处置**：不并聚合（归属句在 `docs/api/ai.md` §16）；FastAPI 自带 `/docs`、`/redoc`、`/openapi.json` 按 T-59 同源口径**关闭**（改前 200/200/200 + 12,226 B → 改后 404/404/404，`/health` 200 不变）；pytest **491** 不回退。

## 4. 归属批与顺序

| 批 | 装什么 | 卡在哪 |
|---|---|---|
| **批241**（文档线-甲） | 缺口 1 + 缺口 2 落码，并新建两枚结构判据 IT（`ApiDocGroupIT` / `ApiDocCoverageIT`）把「新增控制器不在扫描包里」这类漂移钉住 | ✅ **已交（2026-10-08）**：两枪 2/2、M1/M2 两刀各咬（J1 红/J2 绿、J3 红/J4 绿）、还原逐字节、门禁 **424** 不回退（41.824 s）；取证 `logs/2026-10-08-批241-*.md` |
| **批242**（文档线-乙） | 缺口 3：prod 关文档 / 文档口令 / `Internal*` 加 `@Hidden` | ✅ **已交（2026-10-08，乙档）**：14 枚 `@Hidden` + 五份 prod yml 双关；K1 匿名=401、K2 登录 183 字符同形、K3 三档 delta −9/−7/−4 == 被藏数、K4 两枚 IT 2/2；取证 `logs/2026-10-08-批242-*.md` |
| **批243**（文档线-丙） | mall-ai 的 OpenAPI 进聚合，或明文裁定"AI 面不进 knife4j" | ✅ **已交（2026-10-08，推荐乙）**：不并聚合（`docs/api/ai.md` §16）；FastAPI 三只文档口关闭（404×3 读数）；聚合 urls 非空对照 + 不含 mall-ai；pytest 491 不回退 |

卡正文在 `plan/08-任务卡.md`；立线记 `docs/decisions.md` **D84**。
