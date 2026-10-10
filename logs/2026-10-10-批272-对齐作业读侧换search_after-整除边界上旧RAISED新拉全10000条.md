# 批272 · Wave B / B5：对齐作业读侧 `from/size` → `search_after` —— 整除边界上旧实现 RAISED、新实现拉全 10000 条

日期：2026-10-10
批次：272（队列 `next_run_hint` 指到的下一槽；B4 三格已于批271 交完）

## 1. 现象 / 目标

- `plan/04` §7.2 结构约束 2 = **「1 万条硬天花板」**：`jobs/embedding_job.py` 读侧 `_search_all` 用
  `from/size` 翻页，`offset + page_size > _MAX_RESULT_WINDOW(10000)` 时 **raise**（批116 立的 fail-loud：
  静默截断比报错危险得多——少拉的那批会被 `gone` 支当"已下架"**真删**）。要上十万条必须先换 `search_after`。
- 队列里的那一句警告：**"分页游标错位会静默改变 `gone` 集合，动手前先量「游标是否逐条覆盖」"** —— 本批的
  第一条动作就是量。

## 2. 排查 / 过程（时间顺序）

1. **前置只读量测（先量再改）**：
   - `pms` 的 sort 键唯一性：`cardinality(id) == _count == 20` ✓（并列键会让 `search_after` 跳条/重条）；
   - 四面 `_count` 基准：`pms 20 / ai_product_vector 20 / ai_faq_vector 48 / ai_comment_vector 4`；
   - 真 ES 的游标形状：`sort:[id asc], size 2` → hit 带 `sort: [26]/[27]`，第二页 `search_after:[27]` 回 `28/29` ✓。
2. **改码前先跑 before 存档**（`.qoder-tmp/b272-live.py before`，`_SEARCH_PAGE` 压到 7 逼真翻页）：
   四面拉取 == `_count`（20/20/48/4）⇒ **旧实现的游标覆盖基线**。
3. **改造 `jobs/embedding_job.py`（7 处编辑）**：
   - `_search_all` → `search_after` 循环（删 `_MAX_RESULT_WINDOW`），带三条 fail-loud 不变量：
     ① **sort 必传**（`if not body.get('sort')` 请求前拒收）；② 满页但末条没有 `sort` 值 ⇒ 报错；
     ③ **游标不许停滞**（新页末条 sort == 上一页末条 ⇒ 报错，防死循环）；
   - 四处读路径补 sort：`fetch_pms`（`id`，原有）、`fetch_vector_state` / `fetch_vector_payload`（`product_id`）、
     `fetch_chunk_state`（**新增 `sort` 形参**，由调用方按面给——`FAQ_SORT=[{faq_id},{chunk_no}]`、
     `COMMENT_SORT=[{comment_id},{chunk_no}]`；⛔ 不拿 `doc_id` 字符串当 sort：字典序 ≠ 数值序）；
   - `align_chunks` 加 `sort` 形参透传；faq/comment 两个 tick 的主路径与 dry-run 分支共四个调用点同步。
4. **live after 对账**：第一次跑**报错** —— `TypeError: fetch_chunk_state() missing 1 required keyword-only
   argument: 'sort'`（脚本还在用旧调用）⇒ **恰是签名变更 fail-loud 的现证**（改了签名而调用点没跟，当场炸，
   ⛔ 不是静默漂移）；修脚本传 `FAQ_SORT/COMMENT_SORT` 后：四面 id 集合 **before == after 逐条相同**（20/20/48/4）。
5. **A/B 真现证（本批最硬的一发）**：`ai_bench_product_vector` **恰好 10 000 条** —— 整除边界正是旧实现的炸点
   （20 满页后第 21 次循环 `offset=10000`）：
   - 旧实现（`git show 59117da:mall-ai/jobs/embedding_job.py` 导出跑）：`RAISED: … 超过 10000 条 ⇒ from/size 窗口上限`；
   - 新实现：`pulled=10000 count=10000 ok=True unique=10000`（20 满页 + 1 空页收工）。
6. **假 ES 升级 + 判据**：`tests/test_embedding_job.py` 的 `_page` 从 `from/size` 语义换成 `search_after`
   语义（每条 hit 带 `sort` 值、实例方法录请求体）；块级面 hits 改由新 helper `_chunk_hits` 生成
   （**(行id, 块号) 数值序**，⛔ 不用 `sorted(index.items())` 的字符串序充数）。新增 5 条判据（见 §3）。
7. **变异**：5 发，逐发 sha256 复原（见 §4）。⚠️ 一处刻意选择：**不**变异"停滞守卫"本身 —— 摘掉它，
   停滞测试的假后端每页同内容、`len(page)==page_size` 恒真 ⇒ `while True` 真死循环（只有外层
   subprocess timeout 才收）⇒ 用同区域的 M2「满页无 sort 值」覆盖。

## 3. 交付物

| 件 | 说明 |
|---|---|
| `mall-ai/jobs/embedding_job.py` | `_search_all` → search_after（三不变量）+ 四处 sort + `fetch_chunk_state/align_chunks` 的 `sort` 形参 + `FAQ_SORT/COMMENT_SORT` |
| `mall-ai/tests/test_embedding_job.py` | 假 ES 升级（search_after 语义 + `_chunk_hits`）+ 新增判据 5 条 |
| `docs/testing.md` §91 | 口径、A/B 真现证、三条不变量、判据与变异、复现命令 |
| `docs/operations/runbook.md` ④.6 | 运维行为面：读侧已是 search_after；游标键；旧边界炸点 |
| `plan/04` §7.5 | 批272 条（字节写，diff 1/0） |

## 4. 一手读数

**A. A/B 真现证（真 ES，`ai_bench_product_vector` = 10 000 条，只读）**：
- 旧实现：`RAISED: ai_bench_product_vector 超过 10000 条 ⇒ from/size 窗口上限，需改 search_after`
- 新实现：`pulled=10000 count=10000 ok=True unique=10000`

**B. live 对账（压页 7 逼真翻页；`.qoder-tmp/b272-live-{before,after}.json`）**：
`pms 20==20 / ai_product_vector 20==20 / ai_faq_vector 48==48 / ai_comment_vector 4==4`，
before vs after 集合 **identical ×4**。

**C. 前置量测**：`pms` `cardinality(id)=20 == _count=20`（sort 键唯一）；真 ES 游标形状 `sort:[26]→search_after:[27]→28,29`。

**D. 门禁/变异**：pytest **734 → 739**（+5，全在 `tests/test_embedding_job.py`；`739 passed`）；
变异 **5/5 逐发有牙**（M1 摘 sort 必传检查⇒1 红｜M2 摘"满页无 sort 值"守卫⇒1 红（症状换形成"游标停滞"，
`match` 对不上）｜M3/M4/M5 摘三个面各自的 sort⇒11/6/11 红），零等价假绿、逐发复原 sha256 全等。
Java 侧零改动 ⇒ 门禁 434 / IT 279 照引（IT 档已跨 12 批没现证）。

**E. 判据 5 条（新增）**：① 10500 条假语料全量拉到且无重复、页数 = 21 满页 + 1 空页（**整除时多翻一次空页**，
第一版断言写成 21 当场被自家读数的 22 纠偏）；② 第 2/3 页请求体 `search_after` == 上页末条 sort（第 1 页不带）；
③ 缺 sort 请求前 raise（**一条请求都不发**，`calls == []`）；④ 停滞游标 raise；⑤ 满页无 sort 值 raise。

## 5. 三分法

- ✅ **已实测**：A/B/C/D/E 全部（各带命令与落盘文件）。**「游标逐条覆盖」这条前置**由
  B（同集合对账）+ A（10000 条拉全）+ E①⑤（假件覆盖/形状守卫）三面合围。
- 🟡 **未跑 / 残留**：
  1. 十万条量级的**真语料真跑**没做（B5 只解掉天花板这个"前置"；十万条整链还差 **B3b `_bulk` 写入档**，
     那一格归用户拍——批268 登记的 ⚪ 未动）；
  2. 常驻形态（`--interval` 循环）下的长跑没测（批268 起的 🟡 同款；恢复后第一条命令：
     `cd mall-ai && ./.venv/Scripts/python.exe -m jobs.embedding_job --interval 30 --once --face all`，
     预期三面 `embedded=0/deleted=0`（幂等）且日志无异常）；
  3. `fetch_vector_payload` 的 payload 就地补齐路径只在假件与既有判据里跑过（live 上 20 条全带 payload ⇒ 0 补）。
- ⚪ **非代码问题**：无新增归用户项（B3b 是老账，本批只在 §7.5 里指了它一下）。
