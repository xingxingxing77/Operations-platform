# 批302 · 链上第 10 行 = E6 + E3 —— zipkin 补进 CommerceMind + 12 处发布口加 `127.0.0.1:`（零 DDL · 零 Java 改动 · 花费 0）

时间：2026-10-11 15:27 ~ 15:3x（落锁 15:27：`plan/.automation.lock` = `session: manual-qoder-b302`）
真值来源：`plan/09` §5 表第 10 行 + 队列状态头 `next_run_hint`（两处口径一致）。

---

## 一、现象 / 目标

`plan/09` 表第 10 行要求 compose 两件：

1. **E6** —— 把 **zipkin 补进 CommerceMind**（用户 10-11 03:0x 原话「补上这个」）。`mall-gateway`（`pom.xml:24-25`）与 `mall-portal`（`pom.xml:27-28`）都引了 `zipkin-reporter-brave`，两处 `application.yml` 都写了 `management.zipkin.tracing.endpoint: http://localhost:9411/api/v2/spans` + `sampling.probability: 1.0`（gateway:126-130 / portal:64-69）⇒ 没有这一件，这两个服务声明了的 span 一直在静默丢弃。
2. **E3** —— **12 处发布口加 `127.0.0.1:`**（只改宿主绑定地址，⛔ 不改端口号）。

⚠️ 前置约束：那份 compose **由用户持有、未提交**（`git status` 常年 ` M document/docker/docker-compose-commerce-mind.yml`，改动里含用户自己加的 7 处 `restart: "no"`）⇒ 本批**不代提交**、**不覆盖用户的改动**，以 patch 形式交付。

---

## 二、排查过程

- **开工体检**：`docker ps` 现证只有 `cm-mysql` 在跑（用户的，health）。`git log -5` 确认 HEAD = 批301。
- **compose 现状**：7 件服务、**11 处**发布口**全部**是 `0.0.0.0`（`"9200:9200"` 这种写法隐式绑全网卡）。11 + zipkin 的 9411 = **12**，与简报口径吻合。
- **字节备份**：先 `cp` 现状到 `.qoder-tmp/b302/compose-before.yml`，`sha256sum` 两边**逐字相等**（`4c602366…d9be5`）⇒ 改坏了可整文件回退。
- **旧 `zipkin` 容器的归属取证**（简报要求「先证是补进 compose 还是纳入管理」）：`docker inspect zipkin` 现读 —— 镜像 `openzipkin/zipkin:3`、容器名 **`zipkin`（不是 `mall-zipkin`）**、`9411:9411` 绑 `0.0.0.0`、网络 `bridge`（**不在 `commercemind`**）、`restart: unless-stopped`、`Created 2026-09-20`、**无任何 `com.docker.compose.*` 标签**。仓内检索命中：它是 09-20 那份旧计划里 `docker run -d --name zipkin -p 9411:9411 openzipkin/zipkin` 的产物（`.qoder-tmp/plan-full-backup-*/…`、`plan-archive/_archive/2026-09-20-*.md`）⇒ **属本项目的手搓容器，但不是 CommerceMind 成员、compose 管不了它**。
  ⇒ 结论：**补进 compose**（建 `cm-zipkin`），而不是"纳入管理"（无标签根本纳不进来）。随之暴露一个**撞口隐患**：旧 `zipkin` 的 `unless-stopped` 会让引擎一重启就自起、抢 `0.0.0.0:9411`，把 `restart:"no"` 的 `cm-zipkin` 挤掉 ⇒ **置 `restart=no`**（见交付物 ③）。
- **9411 占用**：`netstat` 空 ⇒ 端口空闲，`cm-zipkin` 可绑。
- **内存**：`GlobalMemoryStatusEx` 现读 availPhys **4.69 GiB** / load 70%（起 zipkin 前）⇒ 够起 zipkin + 网关 JVM。

---

## 三、交付物

① **compose 发布口回环化（E3）**：11 处既有发布口逐行加 `127.0.0.1:` 前缀（**端口号一位没改**）：`3307:3306`→`127.0.0.1:3307:3306`、`6380:6379`、`5673:5672`、`15673:15672`、`8848:8848`、`9848:9848`、`8850:8080`、`9200:9200`、`27017:27017`、`9000:9000`、`9001:9001`。

② **compose 追加 `zipkin` 服务（E6）**：`container_name: cm-zipkin`、`image: openzipkin/zipkin:3`、`mem_limit: 640m`、**`restart: "no"`**（照手动档，⛔ 不写回 `unless-stopped`）、`networks: [commercemind]`、`ports: ["127.0.0.1:9411:9411"]`、`JAVA_OPTS: -Xms192m -Xmx320m -XX:MaxMetaspaceSize=112m -XX:+UseSerialGC`（沿用云机那套限堆口径）、healthcheck 打 `/api/v2/services`。存储用镜像默认 `memory`（不落盘，dev 可接受）。

③ **旧 `zipkin` 容器去隐患**：`docker update --restart=no zipkin` ⇒ 现读 `restart=no` / `status=exited`（**没有删除、没有启动**，可 `docker update --restart=unless-stopped zipkin` 一步还原）。彻底清理（`docker rm zipkin`）**留给用户**。

④ **patch 交付**：我的改动 = 相对 `.qoder-tmp/b302/compose-before.yml` 的差量（**49 行：11 处改 22 行 + zipkin 段 27 行新增**），⛔ 未 `git add`、⛔ 未提交 —— 与用户自己的 `restart:"no"` 改动**共存于同一工作树**（`git diff --numstat` = `49 18 document/docker/docker-compose-commerce-mind.yml` = 用户的 11 插 7 删 + 我的 38 插 11 删）。

⑤ 台账：本文件 + `logs/README.md` 索引行 + `docs/operations/cloud-middleware.md` 新增 §18 + `plan/09` 第 10 行勾 ✅ + 队列状态头回写 + 归档。

---

## 四、一手读数

**A. 静态面（`docker compose config`，exit 0）**
- `host_ip: 127.0.0.1` 计数 = **12**（期望 12）⇒ 12 处发布口全收进回环。
- 发布口枚举：9200 / 9000 / 9001 / 27017 / 3307 / 8848 / 9848 / 8850 / 5673 / 15673 / 6380 / 9411（端口号与改前逐一相同）。

**B. 运行态发布面（`docker inspect … .HostConfig.PortBindings`，逐件现读）**

| 容器 | HostIp | HostPort→容器口 | 备注 |
|---|---|---|---|
| cm-redis | `127.0.0.1` | 6380→6379 | 本批 `up -d` 按新规格**重建**生效 |
| cm-nacos | `127.0.0.1` | 8848→8848 / 9848→9848 / 8850→8080 | 同上 |
| cm-zipkin | `127.0.0.1` | 9411→9411 | **新建件**，`docker ps` 现读 `127.0.0.1:9411->9411/tcp` |
| cm-rabbitmq | `127.0.0.1` | 5673→5672 / 15673→15672 | 按新规格**重建**（`--no-start`，未起） |
| cm-es | `127.0.0.1` | 9200→9200 | 同上 |
| cm-mongo | `127.0.0.1` | 27017→27017 | 同上 |
| cm-minio | `127.0.0.1` | 9000→9000 / 9001→9001 | 同上 |
| cm-mysql | **`""`（=0.0.0.0）** | 3307→3306 | 🔴 **用户那枚，本批未重建**（筒径：「用户起的不代停/不代动」）⇒ 这 1 处**未生效，待用户重建** |

⇒ 12 处里 **11 处运行态已是 `127.0.0.1`**（5 处随 `up -d` 重建现证 + 6 处 `--force-recreate --no-start` 后 `inspect` 现证），**剩 1 处 = cm-mysql 的 3307**（用户持有，重建归用户）。

**C. 「外网/非回环不可达」证法（阳性对照 + 反证）** —— 本机 LAN IP = `192.168.1.13`：

```
127.0.0.1:9411 -> open      |  192.168.1.13:9411 -> ConnectionRefusedError
127.0.0.1:8848 -> open      |  192.168.1.13:8848 -> ConnectionRefusedError
127.0.0.1:6380 -> open      |  192.168.1.13:6380 -> ConnectionRefusedError
对照（未回环化的 cm-mysql）：192.168.1.13:3307 -> open   ← 0.0.0.0 绑定的实测后果
```
⇒ 只绑回环的口从**非回环地址连不上**（阳性对照：同口从回环地址**连得上**）；而仍未回环的 3307 从 LAN 可连 ⇒ 这条对照正是 E3 要消掉的面。

**D. 真 trace 落数（E6 门槛）** —— 起 `cm-nacos` + `cm-redis` + `mall-gateway` JVM（`-Xmx512m`，带 `JASYPT_ENCRYPTOR_PASSWORD`，`Started … in 10.818 seconds`，PID 25492），打两条网关路由（下游未起 ⇒ 503）：

```
GET http://127.0.0.1:8201/mall-portal/home/index  -> http=503
GET http://127.0.0.1:8201/mall-admin/admin/login   -> http=503

curl http://127.0.0.1:9411/api/v2/services        -> ["mall-gateway"]
curl "http://127.0.0.1:9411/api/v2/traces?limit=3" -> 两条 trace：
  traceId 6acb3b07ba4d105d99f758f507e99a58  (mall-admin/admin/login, status 503, duration 16835 µs)
  traceId 6acb3b07aaa291c3ffa72d26c5c3d351  (mall-portal/home/index,  status 503, duration 84141 µs)
```
⇒ **真 trace（来自本栈 `mall-gateway` 的进程内 span）已入库、`/api/v2/traces` 查得回**，非合成 span。健康面：`/health` = `UP`（`InMemoryStorage UP`）。

**E. 覆盖面（按实际报，⛔ 不沿用云机那句「2/4」当现值）** —— 逐仓现读 `grep -c zipkin-reporter-brave */pom.xml`：`mall-gateway 1` / `mall-portal 1` / **`mall-admin 0` / `mall-search 0`** ⇒ **reporter 只在 2/4 个模块声明**；本批**实跑覆盖面 = 1/2**（只起了 gateway；portal 声明了 reporter 但本批未起）。云机那句「2/4」在**声明口径**上仍成立，本批以**声明 + 实跑**两个数分别记。

**F. 环境（收口停净）** —— 现读 `docker ps -a`：只有 **`cm-mysql` Up（用户的，未动）**；`cm-redis`/`cm-nacos`/`cm-zipkin` 已 `docker compose stop`（`Exited`）；`cm-rabbitmq/es/mongo/minio` 按新规格重建后保持 **`Created`**（本就在停）；旧 `zipkin` 仍 `Exited`（`restart` 已置 `no`）。网关 JVM 已 `taskkill /PID 25492 /F`（`netstat :8201` 只剩 TIME_WAIT，无 LISTENING）。重启方式：`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d zipkin`（网关另按 §3.9 起 JVM 那条）。

---

## 五、三分法

- ✅ **已实测（一手读数）**：`docker compose config` 12×`host_ip:127.0.0.1`（exit 0）；`docker inspect` 逐件 `PortBindings` 11/12 为 `127.0.0.1`；非回环不可达（3 口 + 阳性对照 + 未回环 3307 可连的对照）；`/api/v2/services` = `["mall-gateway"]` 与两条真 trace 的 traceId/duration/tags；healthcheck `UP`；收口 `docker ps -a` 只剩用户那枚；`netstat :8201` 无 LISTENING。
- 🟡 **已改未实测**：compose 里 `cm-mysql` 的 `3307:3306`→`127.0.0.1:3307:3306` **已在文件里**，但**用户那枚容器未重建 ⇒ 运行态仍 `0.0.0.0`**。恢复后第一条命令（由用户执行）：`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d --force-recreate mysql`（⚠️ 会重建用户的 cm-mysql，卷不退，须用户点头），随后 `netstat -ano | findstr :3307` 期望源地址为 `127.0.0.1`。
- ⚪ **非代码问题 / 口径边界**：① `mall-portal` 声明了 reporter 但未起 ⇒ 本批实跑覆盖面 1/2，不是"全栈 4/4"；② 网关 JVM 自身监听 `0.0.0.0:8201`（Spring Boot 默认）——那是**应用端口**、不属 E3 的中间件发布面，本批未处理（若要收,属 `T-13` 一族）；③ zipkin 存储 `memory`，容器重建即清空（dev 可接受）。
- 🟠 **工装/环境入册**：`docker compose up -d <svc>` 会因 compose **文件变更**而**重建**该 svc（本批 nacos/redis 即如此）⇒ 正好把 E3 的运行态带出来了；旧 `zipkin` 容器**无 compose 标签**，compose 无法接管它 —— 只能新建 + 去隐患。
- ⛔ **未做且不该做**：`git add`/提交那份 compose（用户持有）；`docker rm zipkin`（删除不可逆，留用户）；为用户那枚 mysql 代做重建；顺带清 `pms_sku_stock` 脏值 / ES↔DB 同步 / `T-13/T-15/T-18`。
