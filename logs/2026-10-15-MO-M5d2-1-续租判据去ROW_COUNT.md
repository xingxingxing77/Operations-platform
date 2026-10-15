# 2026-10-15 · MO-M5d2-1 — `ops_run_lifecycle(op=2)` 续租判据去 `ROW_COUNT`（D92 第六轮）

> 时段：2026-10-15 21:5x ~ 22:3x（+08:00）。**MallOps 线（非主链批次）**，D92 四步硬序批。会话 `qoder-m5d2-1`。
> 一句话：`op=2` 续租原先用 `ROW_COUNT` 判"改了几行"，而 **MySQL 的 affected-rows 语义是"实际变了几行的值"** ——
> **同一秒内再续租**时 `lease_until`/`heartbeat_at` 的新值恰等于旧值 ⇒ 报 **0** ⇒ **误判 `LEASE_NOT_HELD`**（三件套明明成立）。
> 已改为「**更新后复读三件套**」定判；现库重灌 + 两栏验证 + 三发制（首绿/**变异红**/还原绿）/IT 全绿。

## 一、现象

`ops_run_lifecycle(op=2)`（续租）用 `SET v_rc = ROW_COUNT(); SET v_code = IF(v_rc = 1, 'RENEWED', 'LEASE_NOT_HELD')` 判成败。
🔴 **陷阱**：`ROW_COUNT()` 数的是**值真正发生变化的行数**，不是"匹配到的行数"。
同秒续租时 `lease_until = DATE_ADD(NOW(), INTERVAL p_lease_seconds SECOND)` 与 `heartbeat_at = NOW()` 的新值**与旧值逐字节相同**
⇒ 报 **0** ⇒ 明明是合法续租，却被判 `LEASE_NOT_HELD`（**契约面被破坏**：三件套成立却失权；默认 60s 心跳撞不上，故长期潜伏）。

## 二、排查过程（D92 四步硬序 + 三发制）

1. **步① 备份**：先起 `cm-nacos`/`cm-mongo`/`cm-es`（备份脚本「跳过段也算不合格 ⇒ exit 2」⇒ 必须五件齐）⇒
   `bash document/sh/local-backup.sh` **exit 0**（成功 5 / 失败 0 / **跳过 0**）。
   ⚠️ 首跑失败：重定向目标目录 `.qoder-tmp/m5d2b/` **不存在** ⇒ shell 重定向失败（备份根本没跑）⇒ 补 `mkdir -p` 后重跑。
2. **干跑**（先于动现库）：在一次性容器 `mo-m5d2-db` 上灌**改后**整份脚本 ⇒ `RC=0` / `ERROR` 0 / `| FAIL` 0 / `PASS` 75 / 对象计数 7 ✓。
3. **步② 登记**：`docs/database/schema-changes.md` 新增 `## MO-M5d2-1` 节（执行件 sha256 + 变化面 + 回滚句），**登记后发**。
4. **步③ 重灌现库**：**精确替换**四条 `SET @ops_*_pwd`（行锚 `^SET @ops_[a-z_]*_pwd`，⛔ **不全局 sed** —— 这正是 MO-M1i-1② 修好的那条）⇒
   `docker exec -i cm-mysql … mysql -uroot -t mall <` ⇒ `RC=0` / `ERROR` 0 / `| FAIL` 0 / 四道自带闸全中。
5. **步④ 两栏 + 基线 + 三发制**：见 §四。
6. 🔴 **本轮自抓两处自己的错**（都留在读数里，不掩盖）：
   - **内容栏首跑"假绿"**：`docker exec` 漏了 `-i` ⇒ stdin 没接上 ⇒ 比对语句清单为空 ⇒ 「两侧全等」是**空对空**。
     修法 = 补 `-i` + 加「清单过短（≤100 条）即中止」护栏；重跑得 **184 条两侧全等**。
   - **IT 首跑 3 失败**：本修复改了 `op=2` 的**返回列**（不再走 `ROW_COUNT` ⇒ `affected_rows` 变 0）与**对 fence 变动的敏感度** ⇒
     ①存量断言 `affected_rows == "1"` 失败 ⇒ **回填 `v_rc`（1/0）保持列语义兼容**（判据仍不看它）；
     ②**刀四**（`knifeBumpingFenceOnRenewTakesTeeth`）原期望「续租偷涨 fence 后仍返回 RENEWED」—— 新判据下该行为被**当场拒**（`LEASE_NOT_HELD`）
     ⇒ 同步刀四口径（并保留「fence 确实被涨」的断言，证明「续租不动 fence」那条断言仍有牙）。改后 IT **41/0/0/0**。

## 三、交付物

| 文件 | 改动 |
|---|---|
| `document/sql/upgrade-ops-user.sql` | `ops_run_lifecycle` 的 `op=2` 分支：判据 `ROW_COUNT` → **更新后复读三件套**（同事务，行已被开头 `FOR UPDATE` 锁住）+ `v_found` 复读前重置 + 「run 已不存在」分支 + 回填 `v_rc`（1/0）保持 `affected_rows` 列兼容 |
| `mall-portal/.../it/OpsRoutineBehaviorIT.java` | 刀四口径更新（偷涨 fence ⇒ 现在被拒；fence 仍被涨 ⇒ 承重断言仍有牙） |
| `mall-ai/tests/test_ops_diagnosis.py` | 删掉 `time.sleep(1.2)` 的**同秒窗避让**（缺陷已修，不必再绕）+ 注释改口径 —— 该格现在**在同秒窗内承重** |
| `docs/database/schema-changes.md` | 新增 `## MO-M5d2-1` 节（含步①~④ 全读数与回滚句） |
| `.qoder-tmp/m5d2b/` | 备份日志 / 干跑与重灌 stdout / 同秒续租探针 / 内容栏比对（含 184 条清单两侧输出与 diff） |

## 四、一手读数

1. **步① 备份**：`21:53:28 exit 0`；mysql `mall-2026-10-15.sql.gz` **93,899 B**（对象数 **94 = 94**）、nacos dataId **7**、mongo **2,607 B**、minio **20,063,065 B**（对象 239）、es 六索引。
2. **干跑**（`mo-m5d2-db`）：`RC=0` / `ERROR` **0** / `| FAIL` **0** / `PASS` **75** / `6 过程 + 1 函数 = 7`。
3. **重灌现库**：`RC=0` / `ERROR` **0** / `| FAIL` **0**；现库过程取证 —— `op=2` 段含 `SET v_found = 1;`（复读前重置）与 `SET v_rc = 1;`（成功路径），**本段已无 `ROW_COUNT`**（全文剩 **5** 处，全属未动的 `op=1/3/4` 与事件计数）。
4. **行为栏（现库，探针 `.qoder-tmp/m5d2b/probe_renew_fixed.py`）**：
   - ① **陷阱本体**：同值 `UPDATE` 两次的 `ROW_COUNT` = **0 / 0**；
   - ② **同一秒内连发三次 `op=2` ⇒ 三次全 `RENEWED`**（`lease_until` 三次同为 `2026-10-15 22:00:55` ⇒ 确证同秒），`fence` **未变**、`status` **未动**；
   - ③ **负向**：错 `owner` / 错 `fence` ⇒ 仍 `LEASE_NOT_HELD`（`fence`/`status` 不变）；
   - ④ 删净回读：`incident/run = 0/0`（全表亦 0）。
5. **内容栏**：一次性容器 `mo-m5d2b-verify`(33309) 还原步① dump ⇒ 与现库 **184 条比对语句（92 基表 ×{COUNT, CHECKSUM}）两侧全等、差异 0**；红线 `pms_sku_stock 98=-24/85`、`102=-8/99` 两侧逐字节一致；对象计数 **94 / `ops_%` 9**。
6. **基线栏**：`OpsRoutineBehaviorIT`（含 `integration` 标签）**41 / 0 / 0 / 0** / BUILD SUCCESS；门禁 `mvn -o test` = **598**（45+203+48+286+16）不回退；mall-ai 默认档 **969 passed + 18 skipped**；真库档 **978 passed + 9 errors** —— 后者全属 `test_ops_detect.py:178` 的**既有安全联锁**（`assert "test" in db or db.endswith("_it")` ⇒ 库名 `mall` 被拒），**与本次改动无关**。
7. **三发制（牙）**：去掉 `time.sleep(1.2)` 的 `test_real_lifecycle_claim_conflict_renew_and_terminal_guard`
   **首绿** → 回灌 `git HEAD` 版过程 ⇒ **恰红**（`- RENEWED / + LEASE_NOT_HELD`，`test_ops_diagnosis.py:1463`）→ 还原 ⇒ **绿**。

## 五、三分法

- ✅ **已实测**：四步硬序全过（备份 exit 0 / 登记后发 / 重灌 RC=0 / 两栏 + 基线）；同秒续租三次全 `RENEWED` 且 `fence`/`status` 不动；负向仍拒；内容栏 184 条两侧全等；IT 41/0/0/0；门禁 598；三发制首绿/变异红/还原绿。
- 🟡 **未实测**：**跨秒**续租（lease 真的前移）未单独读数（本批三次同秒覆盖的是缺陷面；跨秒路径由 ②的 `leaseBefore→leaseAfter` 断言在 IT 里承重）；真实 60s 心跳下的长跑未做（属运行期观测，非本批判据）。
- ⚪ **非代码问题**：备份脚本「跳过段 ⇒ exit 2」要求五件全起（内存紧时需权衡，但**不许拿它当"跳过也算成功"的借口**）；`ROW_COUNT` 在 `op=1/3/4` 仍合法（那三路的 UPDATE 必然改值：fence+1 / status 变化 ⇒ 不受本陷阱影响），**本次刻意不动**。
- **偏离记账**：改动面 = 1 个 SQL 脚本（M1 白名单件）+ 1 个 IT（M1 白名单件）+ 1 个 Python 判据格（M5 白名单件）+ 台账；`Plan1/03` §5.1 只描述对象清单与四路职责、未描述 `op=2` 的判据实现 ⇒ **无文档同步点**（已在 §二-3 登记节说明）。
