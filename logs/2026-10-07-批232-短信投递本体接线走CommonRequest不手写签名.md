# 批232 · 自助找回/注册的短信**投递本体**接上（走 `CommonRequest`，⛔ 不手写签名）—— 10-07 20:4x~21:0x

> 承接：`E:\java-agent\mall-agent-web\plan\06-账号安全-改密与找回链路方案.md` §10 第 4 步。
> 前端仓的对应记录：`logs/2026-10-07-第八十九批…`（G5 双向普查）与本仓这份是一对，功能面记在两边、口径以本文为准。

## 一、现象

`AliyunSmsChannel` 的类注释原话是「本批只到凭据门 + 重试/降级形状，**投递本身还没接**」，`invokeSend()` 里是一句
`throw new IllegalStateException("aliyun 短信通道尚未接入 SDK（dysmsapi）…")`。

前端仓交接时把它写成「缺的只是凭据」——🔴 **那句是错的**：即使把四样凭据填上，链路也会是
`ensureUsable()` 放行 → `invokeSend` 连抛三次 → 计数降级 → 用户看到「短信发送失败，请稍后重试」。
所以这一格不是纯填值件，是**代码 + 值两件事**，本次先做代码那半。

当年没接的理由（原注释）：① 本机 `~/.m2` 没有 `aliyun-java-sdk-dysmsapi`；② 手写签名没有可信测试向量
（自己给自己出一个「期望值」＝恒真断言）。⇒ 本批的解法是**绕开这两条**而不是违背第二条。

## 二、排查过程

1. **专用包根本不需要**：`aliyun-java-sdk-dysmsapi` 只是 `SendSmsRequest/Response` 两组 POJO；
   通用包 `aliyun-java-sdk-core` 的 `CommonRequest` 可以显式指定 `domain/version/action` 打任意 POP 接口。
   现读 `~/.m2/repository/com/aliyun/aliyun-java-sdk-core/` = `3.4.0 / 4.1.1 / 4.5.10 / 4.7.8`（**dysmsapi 零命中**）。
   ⇒ 用 4.7.8，**签名整件事交给 SDK**，本类一行密码学代码都没有 ⇒ 第二条理由（恒真断言）不被违反。
2. **离线能不能解析这一票要现跑，不能推**：`mvn -o -pl mall-portal dependency:tree` 真数 =
   `com.aliyun:aliyun-java-sdk-core:jar:4.7.8:compile`，其传递依赖被 **spring-boot-dependencies 3.5.14 顶到本地已有的版本**
   （core 自己声明 gson 2.11.0 / commons-lang3 3.18.0 / jaxb-runtime 2.3.2，本机各缺这三个版本，
   实际解析成 `gson 2.13.2 / commons-lang3 3.20.0 / jaxb-api 2.3.1 / jaxb-runtime 4.0.6`）⇒ BUILD SUCCESS，**没有联网也装得进来**。
   ⚠️ 先量过网络：`curl https://repo1.maven.org/maven2/com/aliyun/aliyun-java-sdk-dysmsapi/` 直接失败（无网）⇒ 这一步不是"顺便有网"。
3. **API 面逐个用 `javap` 核对，不凭记忆写**：`CommonRequest` 有 `setSysMethod/setSysDomain/setSysVersion/setSysAction/putQueryParameter/getSysQueryParameters/setSysRegionId`；
   `IAcsClient.getCommonResponse(CommonRequest)` 抛 `ServerException/ClientException`；
   `DefaultAcsClient` 只有 `shutdown()`、**不是** `AutoCloseable` ⇒ 用 try/finally，不写 try-with-resources。
4. **接缝怎么留**（这条决定判据能不能测）：`invokeSend` 拆成 `buildRequest`（纯）+ `execute`（唯一发网络的一段）+ `readCode`（纯）。
   判据覆盖 `execute`、逐字段验 `buildRequest`，⛔ 不在 `execute` 上断任何"期望响应"。
5. 🔴 **`template-param-key` 这一格本仓无法自证**：它是阿里云控制台建模板时定的变量名（默认写 `code`）。
   做成配置项 + 在注释与 yml 里点名"拿到模板必须核对"，⛔ 不许当"一般都用 code"就当真值用。
6. 编译期两处翻车（都是"凭记忆写 API"那一族的现证）：`invokeSend` 上加了 `@Override`（它不是覆盖，是自查找的接缝）；
   `JsonNode.isNullNode()` 在本仓这个 Jackson 上不存在 ⇒ 改 `isNull()`。两处都是编译器抓的，不是我看出来的。

## 三、交付物

| 件 | 内容 |
| --- | --- |
| 依赖 | `mall-portal/pom.xml`：`com.aliyun:aliyun-java-sdk-core:4.7.8`（版本写在本模块，理由与 ⛔ 不引专用包那条写在同一段注释里） |
| 代码 | `AliyunSmsChannel`：`invokeSend` 真调 `SendSms`；新增 `buildRequest` / `execute` / `readCode` / `templateParam` 四支；常量 `API_VERSION=2017-05-25`、`ACTION_SEND_SMS=SendSms`、`SUCCESS_CODE=OK` 与四个入参名；新配置 `region` / `endpoint` / `template-param-key`（🔴 都不是密钥，所以给默认值；四样凭据仍**无默认值**，留空即 `ensureUsable` 拒） |
| 判据 | 🆕 `AliyunSmsRequestShapeTest` **6 条**：请求形状逐字（POST + domain + 版本 + 动作 + 四个参数名 + `TemplateParam` 是 JSON）／`template-param-key` 真读配置／恶意凭据仍编成合法 JSON（钉"不许手拼"）／`Code=OK` 安静通过 + 非 OK 走满三趟／`readCode` 的四种读不出（HTML、空、null、无 Code）一律按失败／SDK 异常那一族走满重试并统一失败 |
| 配置 | `application.yml` `mall.sms.aliyun` 补三格 + 注释；四样凭据照旧留空 |
| 未动 | `plan/automation-queue.md` 的 `cursor`（驱动器与并发会话在读，本批不碰）；`docs/`（这条不是接口形状，前端契约在前端仓 `plan/06`） |

## 四、一手读数

```
离线可解析性
  mvn -o -pl mall-portal dependency:tree ⇒ BUILD SUCCESS
  com.aliyun:aliyun-java-sdk-core:jar:4.7.8:compile
    +- com.google.code.gson:gson:jar:2.13.2 / org.apache.commons:commons-lang3:jar:3.20.0
    +- javax.xml.bind:jaxb-api:jar:2.3.1 / org.glassfish.jaxb:jaxb-runtime:jar:4.0.6
    \- io.opentracing:opentracing-api|util|noop:0.33.0
  curl https://repo1.maven.org/maven2/com/aliyun/aliyun-java-sdk-dysmsapi/ ⇒ 失败（无网，这一票是纯离线跑的）

测试
  mvn -o -pl mall-portal -Dtest='AliyunSmsRequestShapeTest,SmsChannelSelectionTest' ⇒ Tests run: 13, F0 E0（新 6 + 原 7）
  mvn -o -pl mall-portal test ⇒ Tests run: 218, Failures: 0, Errors: 0, Skipped: 0 ｜ BUILD SUCCESS
  原有那 7 条（通道选择 / fail-loud / 重试 / 降级 / disabled）一条没改就过了 ⇒ 这次的接线没顶掉外壳

变异证明（三处各改各的）
  ① API_VERSION "2017-05-25"→"2017-05-24" ⇒ expected: "2017-05-25" 红
  ② readCode 读不出时回 "OK"（冒充成功）⇒ expected: null 红
  ③ P_PHONE "PhoneNumbers"→"PhoneNumber" ⇒ 🔴 **和前两条混在一起跑时没现形**（同一条测试先在第①条上红了，
     后面的断言根本没执行）⇒ 拆出来单独变异才红：
       to contain only following keys: ["PhoneNumbers","SignName","TemplateCode","TemplateParam"]
       实际 ["PhoneNumber", …]  ⇒ 6 条里 1 红
     ⇒ 口径补一条：**一次变异只改一处**，混着改会互相吃掉，剩下的那条就成了没验过的断言。
  三处全部还原后重跑 ⇒ 13 条绿（文件从备份逐字拷回，`git diff` 只剩本批正常改动：+113/-11）

配置
  python yaml.safe_load ⇒ mall.sms.aliyun = {access-key-id: None, access-key-secret: None, sign-name: None,
    template-code: None, region: cn-hangzhou, endpoint: dysmsapi.aliyuncs.com, template-param-key: code}
  ⇒ 四样凭据照旧为空（fail-loud 的形状没被这次接线破坏），新增三格都不是密钥

环境（第一次整模块跑崩的原因）
  mvn -o -pl mall-portal test 首跑 ⇒ BUILD FAILURE，Tests run: **0**
  崩因：OpenJDK `os::commit_memory(0x703200000, 266338304, 0) failed; error='页面文件太小' (DOS error/errno=1455)`
       + 「forked VM terminated without properly saying goodbye」
  现读 GlobalMemoryStatusEx：used 88% / avail 1.82GB / **commit avail 1.47GB**（本机 16GB 硬天花板）
  处置：停掉**本会话自己 19:53:07 起的网关 PID 23556**（`netstat -ano` 反查 :8201，先核 StartTime 在本轮内）
       ⇒ commit avail 1.47GB → 2.41GB，同一条命令重跑 = 218 条全绿。⛔ 没动不属于本批的进程。
```

## 五、三分法

- ✅ **已实测（带读数）**：请求形状、`Code` 分流、`readCode` 的四种失败形状、重试/降级外壳没被接线顶掉
  —— 13 条判据 + 整模块 218 条 + 三处各现形的变异。**离线能钉的都在这里了。**
- 🟡 **已接线未实测（真投递）**：`execute` 这一段没有一次真读数（无凭据 + 无网），且**"提交成功"本身不等于送达**。
  恢复后第一条命令（凭据到位、`mall.sms.channel=aliyun`、portal 起起来之后）：
  ```bash
  curl -i "http://localhost:8201/mall-portal/sso/getAuthCode?telephone=<已报备的测试号>&scene=pwd-reset"
  ```
  期望 HTTP 200 + `code:200`，且 portal 日志出现「短信已提交给 dysmsapi 场景:pwd-reset」；
  若日志是「【通道】dysmsapi 回非 OK 场景:pwd-reset Code:isv.xxx」⇒ 就是 `template-param-key` / `sign-name` / `template-code`
  三格之一与控制台模板不一致（🔴 按 Code 定位，⛔ 别先怀疑代码）。
- ⚪ **非代码问题**：整模块首跑那个 `commit_memory` 崩溃（提交内存不足），停掉本会话自己的网关即恢复。
- 🔴 **给下一个会话的一句话**：本仓凡是"占位 + 注释说等外部件"的方法，都该先问一句**填上值之后它真的会做事吗**。
      这条链在交接里被写成"缺的只是凭据"，而代码里是一句 `throw` —— 差的就是这一问。
