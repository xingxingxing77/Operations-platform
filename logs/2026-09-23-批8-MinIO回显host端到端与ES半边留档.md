# 批8 · MinIO 回显 host 的端到端半边已实测；ES 半边核过成本后留断点

- 会话：自动化 `auto-session-20260923-1000`（作业 `0c184a29` 的 10:00 槽）· 分支 `dev`
- 工作单位：**§2.5 批8 = E 档、独占一批** —— 装 M-REG 网外④「ES 与 MinIO 两条链路固化成断言」+ `minio.endpoint` 指向 localhost 那条的端到端半边
- 时间（`date` 实测）：10:00:22 读规则与状态头 → 10:03:56 落锁（前一把锁已被批7 删除）→ 10:11~10:12 起四容器 → 10:13:16 起 admin JVM → **10:13~10:15 三条端到端读数** → 10:16~10:18 清探针并停净 → 收口六件套
- 时间盒用量：动手约 25 分钟（10:03~10:28），距 50 分钟硬盒（10:53）在收口前始终 ≥15 分钟；**本批未跨档**（E 档 = D 的 4 容器 + 1 枚 JVM + minio，全程没起 ES/search/gateway）

## 1 现象（要办什么、开局磁盘上写着什么）

批7 交接（`plan/2026-09-23-会话交接-批8先清批7账再开D4.md` §3）与队列 `cursor` 都把本批钉成：把 B5 那批只有黑盒读数的 **ES / MinIO 两条链路固化成断言**，并补 `minio.endpoint` 的**端到端半边**（`docs/operations/runbook.md` §8 当时挂着「⚠️ 未验：本轮没有起 MinIO 也没有真上传」）。

开局先做批7 要求的两件事：
1. **核对批7 的数是不是真的**（那一轮我自己臆造过两处读数）：`.qoder-tmp/gate-b7.log` 与 `it-b7-first~sixth.log` **全部存在**，`grep 'Tests run:'` 逐模块 = 27/0/4/13/34/6 ⇒ **门禁 84 是真的**（`BUILD SUCCESS`、`Total time: 16.323 s`）。
2. `date` 与锁：`cat plan/.automation.lock` → 无锁（批7 已删）⇒ 认领。

## 2 排查过程（实际命令与证据）

### 2.1 起环境（runbook §1/§4 口径，E 档最小集）

```bash
docker start mall-nacos mall-mysql mall-redis mall-minio
# 10s→80s 每 10 秒读一次 health：nacos starting→healthy(20s)、mysql healthy、redis healthy；minio 无 healthcheck（字段为空）
docker ps --format '{{.Names}}\t{{.Status}}' | grep mall-   # 四台全部 Up
nohup mvn -o -pl mall-admin spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8" > .qoder-tmp/b8-admin.log 2>&1 &
# 45 秒后：grep -c 'Started MallAdminApplication' → 1
```
内存起前读数：**没有用 WMI**（本机 `Get-CimInstance` 有整体卡死前科），改用 `kernel32.GlobalMemoryStatusEx` ⇒ `total 15.8 GB / avail 6.4 GB / load 59%`，高于 §「换批次」那条 3GB 线，直接加不加停。

### 2.2 三条端到端读数（判据 = runbook §8 的「绝对但指向本机」）

```bash
# 登录必须 JSON body（form 会得到 HTTP 415，见 runbook §2.1）
curl -X POST localhost:8080/admin/login -H 'Content-Type: application/json' --data-binary @.qoder-tmp/b8-login.json   # token_len=183
curl -X POST localhost:8080/minio/upload -H "Authorization: Bearer $TOKEN" -F 'file=@.qoder-tmp/b8-probe.png;type=image/png'
# → http=200  {"code":200,"data":{"url":"http://localhost:9000/mall/20260923/e61a9f9de3d249728a68c9b3a868c577.png","name":"b8-probe.png"}}
curl -o .qoder-tmp/b8-get-local.bin http://localhost:9000/mall/20260923/e61a…png   # http=200 bytes=75 type=image/png
cmp .qoder-tmp/b8-probe.png .qoder-tmp/b8-get-local.bin                             # 退出码 0 ⇒ 逐字节相同
curl -o .qoder-tmp/b8-get-lan.bin http://192.168.100.1:9000/mall/20260923/e61a…png   # http=200 bytes=75 type=image/png
```
夹具是自己现写的 75 字节 PNG（`python -c` 拼 IHDR/IDAT/IEND + `zlib.compress`），不是仓库里的二进制。局域网地址用 UDP `getsockname` 取（`192.168.100.1`，与 portal IT 记过的那台同网段）。

### 2.3 ES 半边：先核成本，再决定做不做（结论 = 本批不做，但把账算清）

要断言的链路是 `DB → EsProductDao → ES 索引 → 搜索/高亮`。三条实测事实决定它进不了本批：

1. `grep -n -A3 'testcontainers' mall-search/pom.xml` → **零输出**：search 模块从来没有 Testcontainers 依赖，而它的 13 条（门禁 `search 13`）是纯单测。
2. 上下文启动期双强依赖：`mall-search/src/main/resources/application.yml:11 datasource`（Druid `initial-size=5`）与 `:34-35 spring.elasticsearch.uris` ⇒ 只起 ES 起不来上下文，**一条断言 = ES + MySQL（+ 热搜那条还要 Redis）三台夹具**。
3. `mall-search` 还要 `mall.internal.token`（`:44` 无默认值，D41 的 fail-loud），得用 `@DynamicPropertySource` 覆盖 + 关 Nacos 发现与配置导入（照 portal 的先例）。

⇒ 这三件是「新写一套夹具」，不是「批8 剩下的 20 分钟能试一把」的量级；按铁律「时间盒到就留断点、半截项不打勾」处置，把配方写进交接文件而不是硬跑一遍红。MinIO 那半边的断言同理（`MinioController` 在 mall-admin，要 admin 上下文 + MinIO 夹具），一并留档。

### 2.4 清账与停净（runbook §3.1）

```bash
docker exec mall-minio sh -c "mc alias set localb8 http://localhost:9000 <AK> <SK> && mc rm 'localb8/mall/20260923/e61a…png'"
# → Removed `localb8/mall/20260923/e61a9f9de3d249728a68c9b3a868c577.png`.   桶内 20260923 前缀剩 2 个（批7/M1② 的探针，未动）
curl -o /dev/null -w '%{http_code}' http://localhost:9000/mall/20260923/e61a…png   # 404 ⇒ 真删掉了（不只看响应）
docker exec mall-minio sh -c "mc alias remove localb8"    # 凭据不落容器配置（`alias unset` 在这个 mc 版本不存在，报 <ERROR> 后改用 remove）
netstat -ano | grep ':8080.*LISTENING'   → 9448 ;  tasklist //FI "PID eq 9448" → java.exe   # 先认身份再杀
powershell -NoProfile -Command 'Stop-Process -Id 9448 -Force' ;  docker stop mall-minio mall-nacos mall-mysql mall-redis
docker ps --format '{{.Names}}' | grep -c mall-  → 0        # 收口读数
```

**收口时留了什么**：只有 Docker 引擎在跑（按 04:4x 明令**绝不停引擎**）；四台 mall 容器与 admin JVM 全部由本批起、由本批停，`mall-es`/`mall-search`/`mall-gateway`/`mall-portal` 一把没起。重启方式 = 本节 2.1 那三条命令原样。

## 3 根因（这条缺陷为什么存在、为什么旧文档判错了）

`MinioController.java:95` 用 `ENDPOINT + "/" + BUCKET + "/" + objectName` 拼回显 URL，而 `ENDPOINT` 取自 `mall-admin/src/main/resources/application.yml:72` 的 `http://localhost:9000`。批8 的新事实是：**同一对象换成 LAN host 也 `200/75B`** ⇒ MinIO 的监听与端口映射都没问题，坏的只是**回显串里那个 host**。所以 runbook §8 旧稿把修法第 1 条判成「属运维口径、与 `T-13` 同一片地」是**判重了** —— 加一枚只用于回显的 `minio.public-endpoint` 是配置层的**回显口径**，不必动部署、不必碰端口暴露面。第 2 条（历史 URL 批量改写 = 业务数据 `UPDATE`）不变，仍在用户手上。

## 4 解决方案（本批真正改了什么）

- `docs/operations/runbook.md` §8：把「⚠️ 未验（没起 MinIO 也没真上传）」翻成批8 的四行真读数表，并**当场降级自己上一轮的归因**（public-endpoint 不属运维口径）；末尾新写一段「为什么 ES/MinIO 断言还没进网」的成本事实（pom 零 testcontainers + 上下文双强依赖 + 内部凭据），指到交接文件的夹具配方。
- `docs/frontend/admin.md` §2：翻面一条陈旧口径 —— 「MinIO 上传端点在后台白名单里、走不到权限层」自 `T-36` 起不成立（现证 `mall-gateway/src/main/resources/application.yml:90-95` 只剩注释；匿名经网关上传 `code:401`）⇒ 改成「必须带后台态」并顺带指向 §8 的 host 事实。
- `docs/testing.md` 网外④ 行：把「10 条纯单测」更正为 13 条、把「未固化成断言」拆成两侧（ES 仍只有 B5 黑盒读数 / MinIO 端到端已补全但同样未进网），读数带时间与字节。**这份文件挂着别的会话的未提交 hunk，本批只改不提交**（见 §5）。

## 5 解决后效果与账

- 三条端到端读数进文档（runbook §8 + testing 网外④ + admin §2），`minio.endpoint` 那条**判据的端到端半边结案**：绝对地址形状、对象键形状、可达性、host 定性四件事都有真数字。
- **未做**：网外④ 的「固化成断言」—— ES 与 MinIO 两侧都还没进回归网。⇒ 队列 `last_result: in-progress-批8-es-minio断言未进网`，`cursor` 仍指批8 的剩余半边（不前进到批9），配方与三条命令写进 `plan/2026-09-23-会话交接-批8已收口-下批取ES断言.md`。
- **门禁**：本批**零生产代码改动、零测试代码改动** ⇒ 没重跑 `mvn -o test`。基线仍是批7 的 **84**（common 27 / admin 4 / search 13 / portal 34 / gateway 6，`.qoder-tmp/gate-b7.log` 本批已 `grep` 复核存在且数字对得上）；IT 合跑现行真数**仍是批4 06:11 的 53/53**（批5~批8 都没重跑）。⚠️ 这两句都别读成「本批跑过」。
- **三分法**：
  - ✅ 已修并实测 = MinIO 端到端半边（三条读数）。
  - 🟡 已改文档但未复跑 = runbook §8 的归因降级、admin §2 的白名单翻面（都是静态事实 + 既有实测引用，无新代码）。
  - ⬜ 未做（不是"未验"）= ES/MinIO 断言进网，原因 = 夹具成本超本批时间盒（§2.3 三条实测）。
  - ⚪ 不是代码问题 = 桶里那 2 个 09-2x 探针对象是**前几轮留下的测试数据**，按「别顺手清数据」保留未动。

## 6 本批自造的假动作与踩坑（照实记）

1. `mc alias unset` 在这个 mc 版本里**不存在**（`mc: <ERROR> \`unset\` is not a recognized command`），子命令是 `alias remove`；第一次跑完 `mc rm` 时同条命令尾部因此退出码 23，**别把它读成"没删掉"** —— 删除本身成功（回读 GET = 404 已证）。
2. `mall-minio` 的 `docker inspect Health.Status` 是**空串**（镜像没写 HEALTHCHECK）⇒ 健康判据只能靠一次真请求，不能看 health 字段。
3. 上一轮的旧账（批7 臆造）本批按纪律先 `ls`/`grep` 复核了文件与数字，没有引用未回收的读数。

3. 🔴 **自造的第二类自伤（长行前缀编辑）**：用 Edit 往队列顶部插批8 漂移行时，`old_string` 截在批7 那行的**句中**，把批7 漂移行的开头约 60 字**吞掉了**；靠「插入后回读结构」的自查发现（该行变成以 `：「第四轮` 开头）并已按行级脚本补回。⇒ 固化：**长行前缀类编辑不用句中锚点**（同一类事故见记忆「长 markdown 台账插入后要验结构」）。<br>4. 🔴 **自造的第三类自伤（把记过的规则又踩了一遍）**：回填提交号时用 `python -c "…"`，**正文里的反引号被 Git Bash 当命令替换真执行了**（这条我记忆里有，仍在场）：`` `docs/operations/runbook.md` `` 变成「把这个 markdown 文件当脚本跑」，其中带 `>` 的行**在仓库根造出 6 个零字节垃圾文件**（`mall-admin-web@3.0.0`、`vue-tsc`、`仓库在`、`底稿来自`、`本文的每条命令读数出自`、`状态：**全部命令于`），同条命令里的 `git commit` 因前一步退出码 1 而**没跑**（⇒ 没有产生空提交），队列那处替换反倒成功。垃圾文件已按「零字节 + 未跟踪 + mtime 在本轮窗口内」三条同时成立才删（`Plan-humun.md` 等别人的文件未动）。⇒ 固化：**要改文件就写脚本文件或用 heredoc（`python - <<'PYEOF'`），绝不把带反引号的正文塞进 `-c "…"`。**

## 相关提交号

mall-dev 第一枚 = **`b7cc6ec`**（`docs(批8): MinIO 回显 host 的端到端半边结案——三条真读数 + 一处自我降级`，含 `docs/operations/runbook.md` + `docs/frontend/admin.md` + 本日志）；第二枚只补这一行真实提交号（先例：批6 的 `3e6ee22` 补 `99c71d8`）。🔴 **未 push**（禁令）。
