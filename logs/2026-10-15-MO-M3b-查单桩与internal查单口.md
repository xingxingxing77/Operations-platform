# 2026-10-15 · MO-M3b — local 查单桩 + internal 主动查单口（判据先行 → 首绿 → 四刀验牙）

> 时段：2026-10-15 16:3x ~ 17:0x（+08:00）。**MallOps 线（非主链批次）**，卡 = `Plan1/cards/M3`（B2 第一件），MO-M3a 之后。
> 会话 `qoder-100e72ec`。本批动 mall-portal：两件主码新建 + 一件 IT 新建（8 格）。

## 一、现象

卡 M3 步骤 4：portal 查单桩与 internal 查单口要可用。MO-M3a 的接缝结论钉死了形状——查单侧**没有通道抽象层**且 `AlipayServiceImpl.query` 带落地副作用 ⇒ 桩只服务新 internal 口；本批把它落成两件主码，并用「MO-M2b 的语义边界」收口：**「通道已扣款」是台账标注不是事实**，所以桩的事实源就是 `ops_fault_injection` 活动台账。

## 二、排查过程

1. **桩的事实源定案**：读 `ops-seed-faults.sql` 的 10 个场景名逐字进 switch（精确匹配，⛔ 前缀猜测）：`A_CALLBACK_LOST_*`/`A_TX_ROLLBACK_*` ⇒ TRADE_SUCCESS + 金额=本地 `pay_amount`；`PAY_AMOUNT_MISMATCH_SHORT_1CENT/_OVER_1YUAN/_ZERO` ⇒ 金额 `-0.01`/`+1.00`/`0.00`；`NORMAL_DELAY_*` ⇒ WAIT_BUYER_PAY。**无活动行且订单已关（status 4/5）⇒ TRADE_CLOSED**（唯一能确定答的非夹具事实）；**其余一律 `null` ⇒ 调用方 409**（未标注场景、金额取不到、台账不可读都走 fail-closed）。
2. **门控形制**：桩 bean = `@ConditionalOnProperty(mall.ops.pay-query.channel=local)`（yml 不在白名单 ⇒ 演示/IT 用显式属性；缺省不带 ⇒ 桩缺席、端点对任何单都 409——B1 的「通道未配/桩未启」）；控制器整类 = `@ConditionalOnProperty(mall.ops.enabled=true)`（缺省不注册 = 404 语义）。`/internal/**` 的 `X-Mall-Internal-Token` 由 `InternalAuthConfig` 自动加，本批零登记。
3. **错误码形制**：house `CommonResult` 只有 200/500/404(validate)/401/403，**没有 409** ⇒ 用匿名 `IErrorCode`(409) + `failed(IErrorCode)` + `setMessage` 前缀：body `code=409`、`message="ORDER_IDENTITY_MISMATCH：…"`；404 同理（`code=404`）。契约 §B1 的语义码保留在 message 里（检测器的 fail-closed 只看 code≠200）。
4. **首轮红咬到自己两条（判据先行的价值）**：①「零金额」变体 `BigDecimal.ZERO.toPlainString()` 出 `"0"` 而不是契约要的 `"0.00"` ⇒ 真缺陷，改桩的 ZERO 常量为 `new BigDecimal("0.00")`；② 失败信封里 `data` 键被 Jackson 省略 ⇒ `jsonPath("$.data").isEmpty()` 报 `No value at JSON path`（工装假设错）⇒ 断言改为查 message 且加断「失败关闭」字样（语义更强）。
5. **路径偏离照实记**：卡面白名单写 `mall-portal/src/main/java/com/dev/mall/channel/LocalStubPayQuery.java`，现仓包形是 `com.dev.mall.portal.*`（同 MO-M2 先例）⇒ 实落 `com.dev.mall.portal.service.pay.LocalStubPayQuery`（新包，与 `service.refund` 三件同域形制）。

## 三、交付物

| 文件 | 改动 |
|---|---|
| `mall-portal/src/main/java/com/dev/mall/portal/service/pay/LocalStubPayQuery.java` | 新建：5 态映射（10 场景逐名精确匹配）+ 关单 TRADE_CLOSED + 其余 fail-closed（null）；裸 JDBC 读台账（`active=1` 按 `order_id` 取最新） |
| `mall-portal/src/main/java/com/dev/mall/portal/controller/InternalOpsPayQueryController.java` | 新建：`GET /internal/ops/payments/active-query`（B1 逐字；orderSn 必填/orderId 推荐同传校验；`order_sn` 无唯一键 ⇒ 取最新；响应 `order_id` 首字段 + `amount` 十进制字符串 + `channel=local_stub`） |
| `mall-portal/src/test/java/com/dev/mall/portal/it/OpsPayQueryIT.java` | 新建 8 格：契约形状（含 orderId 可省）/ 金额三变体 / WAIT 两变体 / 关闭态 / 通道不可用 409 / 未标注 409 / 身份不一致 409 / 404；夹具号段 996_9xx + 段级自纠 |

## 四、一手读数

1. **判据先行首红**：`Tests run: 8, Failures: 8`（全 404 —— 映射不存在；`.qoder-tmp/m3/it-m3b-red.log`）。
2. **首绿**：`Tests run: 8, Failures: 0, Errors: 0, Skipped: 0` / BUILD SUCCESS / **49.83 s**；XML `TEST-com.dev.mall.portal.it.OpsPayQueryIT.xml` **130,439 B** 在盘。
3. **四把刀（每刀 `try/finally` 按字节还原 + sha256 回读；`.qoder-tmp/m3/mutations_m3b.py` + `mutations_m3b.log`）**：
   - 刀① 无夹具匹配分支不再回 null（改回成功）⇒ `channelUnavailableWhenNoFixtureMatch` **红**（1 failed / 48.16 s）；
   - 刀② `default -> null` 改回成功 ⇒ `unknownScenarioFailsClosed` **红**（48.91 s）；
   - 刀③ 摘控制器身份校验 ⇒ `identityMismatchIsRefused` **红**（48.70 s）；
   - 刀④ 金额变体不生效 ⇒ `amountMismatchVariantsShiftTheChannelFact` **红**（57.90 s）；
   - **还原**：stub sha256 `67a7487bd8c2a6c4…` / ctrl `6dd3b90a7e190abd…` 全等；**还原绿 8/0/0/0**（58.21 s）。
4. **门禁不回退**：`mvn -o test` = **598**（45+203+48+286+16）/ BUILD SUCCESS / 38.566 s（两个新类都带 `@ConditionalOnProperty`，缺省不注册 ⇒ 对既有环境零影响）。
5. **8 格断到的具体事**：①契约形状（`order_id` 数字 = 夹具单、`amount="198.00"` 逐分、`currency=CNY`、`channel=local_stub`、`queried_at` 非空；orderId 可省）；②金额三变体逐变体换台账 scenario 逐发断言 `197.99/199.00/0.00`；③WAIT 两变体都出 `WAIT_BUYER_PAY`；④关单（status=4 无活动行）出 `TRADE_CLOSED`；⑤无夹具匹配 `code=409` + message 带「失败关闭」；⑥未标注场景 `code=409`（⛔ 不猜成功/等待）；⑦orderSn 与 orderId 指向不一致 `code=409` + `ORDER_IDENTITY_MISMATCH`；⑧查无此单 `code=404` + `ORDER_NOT_FOUND`。

## 五、三分法

- ✅ **已实测**：首红 8/8 → 首绿 8/0/0/0；四刀各着牙 + sha256 还原全等 + 还原绿；门禁 598 持平；XML 在盘。
- 🟡 **已修未实测（承重面在 M3d）**：① **门控关闭 ⇒ 路由 404** 的负向不在本类断（装配期条件，同一 context 改不了属性）⇒ M3d 真起 portal 时 curl 反证（与 MO-M2b 同口径）；② **桩缺席 ⇒ 409**（不带 `mall.ops.pay-query.channel` 起实例）也留 M3d 演示一并发读数。
- ⚪ **非代码问题（偏离已记账）**：路径按现仓包形（卡面写 `com/dev/mall/channel/`）；错误码走匿名 `IErrorCode`（house 无 409 常量）——两项均照 M2 先例、不影响契约语义（body code 与 message 语义码齐备）。
