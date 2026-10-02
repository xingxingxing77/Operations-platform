# 批126 · IT 合跑归真（`baseline_it_combined` 195 真数）+ `OwnershipGuardIT` 时序竞态修复（C 档）

- 时间：2026-10-02 23:23 ~ 2026-10-03 00:4x（合跑 `mvn` 日志自带 finished 2026-10-02T23:54:40；复现/修复/复跑在 10-03 00:0x~00:4x）
- 环境档位：**C 档**（Docker 引擎 27.5.1 + Testcontainers 自起 mysql/redis/rabbit/mongo 四容器；未起业务 JVM/node）
- 环境停净：Testcontainers 容器已由 ryuk 自收（收口 `docker ps -a` 仅 `mall-minio` Up —— ⛔ 未动）；lock `plan/.automation.lock`（owner `trae-2026-10-02-批126`）收口删除
- 队列项：`next_run_hint` 候选①「`baseline_it_combined` 195 推算 → 三模块合跑校准」

## 现象
1) 合跑命令照 AGENTS §5 模板（带限内存 argLine）⇒ **墙钟 30:35 min / 34 类**；计数 **admin 38 + search 5 + portal 152 = 195** —— 与「批124 推算 195」恰合。
2) 但 BUILD FAILURE：`OwnershipGuardIT.delayCancelMessageIsNotPublishedForForeignOrder` 红 1 条，红在**正向对照**断言：`ttlQueueDepth() == before + 1`。合跑时 `expected: 15L but was: 14L`（队列已有 14 条）；单类复跑时 `expected: 1L but was: 0L`（全新队列）。

## 排查过程
- 失败点语义（`OwnershipGuardIT:236-252`）：foreign 投递被拒后断「深度不变」（两跑都过），own 投递 200 后断「深度 +1」（红）。
- 三处取证：① 发布日志真在（`CancelOrderSender: send orderId:997101` @23:53:40.819，同毫秒 `WebLogAspect` 记录 HTTP 200）；② 单类复跑两发：一发绿（51.92 s）、一发红（00:09:59.986 发布、紧贴读数仍 0）⇒ **3 跑 2 红 = 可复现**，不是一次性偶发；③ 配置侧排除「到期/被消费/队列参数」三类：`RabbitMqConfig:48-54` 队列仅 DLX 两参（无 `x-message-ttl`）、消息 TTL = `normal_order_overtime(120) × 60 × 1000` = **120 min**（窗口 0.4 s 内无过期）、TTL 队列无消费者（`listener.auto-startup=false`）。
- 定因（表述强度=候选：有「发布帧写出 ≠ broker 入队对下一次 depth 读数可见」的毫秒级时序竞态之充分条件，无源码级对照）：发布走一个 channel，`AmqpAdmin.getQueueInfo`（`queue.declare` passive 取 count）走另一个，两帧的处理次序无保证。**非产品缺陷** —— 产品语义是「消息最终入队」，不是「下一毫秒可读」。
- 修复（**仅测试码**，`OwnershipGuardIT`）：正向断言改**有界轮询** `awaitTtlQueueDepth(before + 1)`（5 s / 100 ms，等不到才红 —— 消息真丢/真发重仍红）；反证侧加 300 ms 沉降再断「不变」（同源问题的另一面：紧贴即读可能把恰在时延窗口里的非法消息读成假绿）。
- 修复验证：单类连跑 **3/3 绿**（49.79 / 56.69 / 51.82 s）。
- 两法交叉（法A = 合跑日志 reactor 模块汇总行；法B = surefire `TEST-*IT.xml`，cutoff 先落盘后取集合）：**195 == 195，34 类**（脚本 `.qoder-tmp/b126-cross.py`，输出 `.qoder-tmp/b126-cross.out.txt`；🔴 脚本首版正则只认 `[INFO]` 会漏掉带红的 `[ERROR]` 汇总行，已修）。

## 交付物
- 改 `mall-portal/src/test/java/com/dev/mall/portal/it/OwnershipGuardIT.java`（新增 `awaitTtlQueueDepth` 私有方法 + 两处断言时序语义；**零生产代码改动**）
- 队列状态头五键回写（cursor/last_run/last_result/next_run_hint/baseline_it_combined）+ 归档链七行（`plan/queue-archive-状态头.md`）
- 本日志 + `logs/README.md` 索引行
- （未动）`docs/testing.md` / `AGENTS.md` 里「合跑成本 ~27 分钟」的口径：新读数 30:35 已记队列 hint，共享纪律/台账文件不顺手改

## 一手读数
| 项 | 读数 | 取证 |
|---|---|---|
| 合跑 | **195 / 34 类**（38+5+152），墙钟 **30:35 min**，finished 2026-10-02T23:54:40，F=1 | `.qoder-tmp/b126-it-all.log:10669-10670` |
| 首发红 | `OwnershipGuardIT:251` `expected: 15L but was: 14L` | `.qoder-tmp/b126-it-all.log:6366-6375` |
| 复现 | 第 2 发红 `expected: 1L but was: 0L`（发布在 @00:09:59.986） | `.qoder-tmp/b126-rerun2.log:246,397-401` |
| 修复后 | 单类 3/3 绿（49.79 / 56.69 / 51.82 s） | `.qoder-tmp/b126-rerun3.log` / `-rerun4.log` / `-rerun5.log` |
| 交叉 | 法A 195 == 法B 195（34 类） | `.qoder-tmp/b126-cross.out.txt` |
| 环境 | 收口容器仅 `mall-minio` Up；无 testcontainers/ryuk 残留 | `docker ps -a` |

## 三分法
- ✅ 已实测：合跑计数 195/34 类（两法交叉）；时序红可复现（3 跑 2 红）；修复后单类 3/3 绿；环境回收（ryuk）。
- 🟡 已修未实测：无。**待复核项**：下次三模块合跑确认 F=0（单类已 3/3，合跑环境未复跑；本批未再花 ~30 分钟复跑全量）。
- ⚪ 非代码问题：**同类面登记** —— `grep getQueueInfo` 全 IT 树，另有 `SeckillScheduledAndMqIT:305-325` 若干处读队列信息；该轮全绿、断言形态不同，**未顺手改**（如后续该类出现同型红，按本批同法处置）。成本口径差异（~27 分钟 vs 本枪 30:35）留档于队列 hint，未改共享文件。