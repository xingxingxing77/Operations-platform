# 变更单 · 后台「AI 营销助手」页的菜单入口（纸面件 · ⛔ 本仓不执行 DML）

**立单**：2026-09-30（A6.2 片3 的前置）
**执行权**：用户 / DBA（种子/台账数据的写口不在本仓）
**依据的用户裁决**：2026-09-30「片3 入口 =**独立对话页（需新增菜单行）**」

---

## 1. 为什么要这一行

A6.2 片3 要在后台加一页**运营用的 AI 营销助手**（换票 → 对话出建议卡 → 运营点确认 → 落库）。
mall-admin-web 的菜单**不是写死的**，而是登录后从后端菜单表渲染，且**菜单行靠「前端名称」与路由名对齐**：

- `mall-admin-web/src/stores/permission.ts:42` —— `menus.find(menu => name === menu.name)`；
- `src/stores/permission.ts:9-10` —— 用 `route.name` 去菜单里找，找不到就没有这页（页在、入口不在）。

⇒ **不插这一行，页面即使写好了也没有入口**（这正是本单要交出去的那一步）。

## 2. 变更（DML · 单行 INSERT）

表 `ums_menu`（`document/sql/mall.sql:2940`）列序 = `(id, parent_id, create_time, title, level, sort, name, icon, hidden)`。
**照已有兄弟行建模**（营销模块那一支的券页是 `INSERT INTO ums_menu VALUES (14, 12, '2020-02-04 16:20:16', '优惠券列表', 1, 0, 'coupon', 'sms-coupon', 0)`）：

```sql
INSERT INTO `ums_menu` (`parent_id`, `create_time`, `title`, `level`, `sort`, `name`, `icon`, `hidden`)
VALUES (12, NOW(), 'AI 营销助手', 1, 5, 'aiMarketing', 'ai-marketing', 0);
--                  ↑ 父级 12 = 「营销」root（document/sql/mall.sql:2967）
--                                        ↑ name 必须**逐字等于**前端路由名（见 §1）
--                                                                   ↑ icon 见下 §3
```

- `level = 1`：与兄弟页（券/秒杀/首页推荐…）同档；`hidden = 0`：显示。
- `name = 'aiMarketing'`：**契约点** —— 前端那条路由必须是 `name: 'aiMarketing'`，两边**逐字一致**（大小写敏感）。

## 3. 图标（⚠️ 需要前端先备料，否则渲染空图标）

`icon` 是前端 svg 名（兄弟页用的是 `sms-coupon` / `sms-flash` 这类）。本页要么**复用已有一个图标名**
（零前端资产改动，推荐先用现成名字占位），要么由前端仓新增 `ai-marketing` 图标资产后再把这一列改成它。
⇒ **两件事的顺序**：先定图标名（前端就绪）→ 再跑这条 INSERT（否则菜单上是空白图标）。

## 4. 回滚

```sql
DELETE FROM `ums_menu` WHERE `name` = 'aiMarketing';
-- ⚠️ 回滚后前端那条路由会变成"无入口"，属预期；⛔ 不要顺手去删角色-菜单绑定以外的行
```

⚠️ 若同一批还给某个角色绑了这页（`ums_role_menu_relation`），回滚要**连绑定一起删**，本单不替用户定
「哪些角色能看这页」——那是权限裁决。

## 5. 验收（DBA 执行后由前端那批点）

1. 超管登录后台 → 「营销」下出现「AI 营销助手」且图标非空；
2. 点进去能打开路由（`name === 'aiMarketing'` 命中 ⇒ 不再被 permission store 拦下）；
3. 权限面：**不给某角色**挂这行时，该角色看不到（属 `ums_role_menu_relation` 的事，不在本单）。

---

## 6. 执行记录（✅ §2 的 INSERT 已于 2026-10-04 19:15 执行）

- **授权**：用户 2026-10-04 19:1x 明确授权（原话见 `docs/database/schema-changes.md` 第 15 行前的授权引文）。
- **执行**：云机 dev 库 `mall` 执行 §2 的 `INSERT INTO ums_menu (...)`；执行前备份 `~/backups/mall.pre-b147.sql.gz`。
- **回读**：`id=28 / parent_id=12 / title=AI 营销助手 / level=1 / sort=5 / name=aiMarketing / icon=product-list / hidden=0`。
- 🔴 **§3 的图标两处偏离**：纸面写的 `icon='ai-marketing'` 在 `mall-admin-web/src/icons/svg/` **不存在**（现读 42 枚零命中）⇒ 照 §3 自己的建议改用**已存在的 `product-list`**（该仓三个 AI 页路由用的就是它）；要换成专属图标，须前端仓先新增 `ai-marketing.svg` 再改这一列。
- ⚠️ **§2 的另一个偏差**：现库同层兄弟（id 13~20）`sort` **全为 0**，而本单给 `sort=5` ⇒ 本行排最后（可接受，未改）。
- **仍未做**：角色绑定（`ums_role_menu_relation` —— 哪些角色能看这页，属权限裁决，§4 明写不在本单）。
- 执行台账：`docs/database/schema-changes.md`「第 15~16 行」段末的 DML 记录。取证 `logs/2026-10-04-批147-三件DB变更执行.md`。
