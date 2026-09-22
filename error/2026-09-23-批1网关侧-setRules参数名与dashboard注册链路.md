# 批1 收口时仍未解决的两条（2026-09-23 03:2x）

阶段：总纲 §2.5 批1（D 档）· M1① 真 429 端到端 + M-REG 网外③ 网关侧
本轮主成果在 `logs/2026-09-23-批1真429端到端与网关侧三条-data参数名.md`：判据全部拿到读数，且把上批「卡在 dashboard↔客户端注册链路，属环境问题」的归因**推翻**成「`setRules` 的参数名是 `data` 不是 `rule`」。下面两条是**推翻之后仍然没解决**的。

## 1. dashboard↔客户端注册链路：`machines.json` 为什么是空的（未解释）

**现象**
- `POST :8858/auth/login` 用 JSON 体（`-H 'Content-Type: application/json' -d '{"username":"sentinel","password":"sentinel"}'`）→ `http=200` + body `{"success":false,"code":-1,"msg":"Invalid username or password"}`；带那枚失败响应的 cookie 再打 `/app/mall-portal/machines.json` → **`http=401`**（⇒ 这题我这次的答案是「登录压根没成」）。
- 但上一批（09-23 02:1x）说的是「`/auth/login` 成功，`machines.json` **返回空**」，用的是 `docs/backend/observability.md` §3.2 那条 **form** 形态命令。**两种形态我没在同一轮里都跑过**，所以现在无法判断上批那次到底是"注册链路真断了"还是"响应被 jq-less 的解析吃掉了"。
- 同时 09-20 那次 spike 的记录（`observability.md` §3 表格第 2 行）是**成功**的：`machines.json` → `ip 192.168.100.1, port 8719, healthy true, version 1.8.9`。⇒ 这条链路历史上通过过，09-23 02:1x 读空是**退化或误读**，不是"从来不通"。

**已排除的原因（含实测命令与输出）**
- ❌「dashboard 容器端口没映射」：`docker inspect sentinel-dashboard --format '{{json .HostConfig.PortBindings}}'` → `{"8858/tcp":[{"HostIp":"","HostPort":"8858"}]}`。⚠️ 注意 `NetworkSettings.Ports` 在容器停止时是 `{}`，**不能**拿它判"没映射"（本轮差点据此下结论）。
- ❌「客户端没初始化、心跳没发」：`GET :8719/version` → `1.8.9`；`netstat` 见 `0.0.0.0:8719 LISTENING`；`GET :8719/tree?type=root` 里挂着 `sentinel_spring_web_context` → `/seckill/sessions`。命令口与资源树都在。
- ❌「规则下发链路坏了」（上批的结论）：**已被本轮证伪** —— `curl -X POST :8719/setRules --data-urlencode type=flow --data-urlencode "data@rule.json"` 之后 `getRules?type=flow` 读回完整规则、并发打立刻出真 429。上批用的是 `rule=`，被 handler 读成 null（取证：`~/logs/csp/sentinel-record.log.2026-09-23.0` 三行 `Receiving rule change (type: flow): null`；原文注解 `@CommandMapping(name = "setRules", desc = "… accept param: type={ruleType}&data={ruleJson}")` 在 `sentinel-transport-common-1.8.9-sources.jar`）。
- ❌「判据依赖 dashboard」：**不依赖**。客户端命令口这条路径已经跑完整条判据链（见上面那条），所以本项**不再阻塞 M1①**。

**当前最可能的怀疑**
1. **登录形态**： bladex 镜像的 `/auth/login` 只吃 form（`observability.md` §3.2 早写了），上批若真按 form 登录成功、`machines.json` 还是空，那剩下的怀疑就是**心跳目的地**：portal 的 `spring.cloud.sentinel.transport.dashboard: localhost:8858` 是从**宿主**发往宿主端口，正常该进容器；但若 dashboard 容器内 `HeartbeatApiController` 把机器记成了容器自己看到的对端地址（Docker NAT 后的 `172.17.x.x` 或网关 IP），dashboard 的 `machines.json` 按 `app` 过滤时可能查不到——这需要看容器内 dashboard 日志才能定。
2. 或 dashboard 的内存仓库被它的定期清理任务（`IdentityHashMap`+`MachineGroupHolder` 的过期驱逐）清了——那与"portal 起来后 dashboard 才启动/重启"的顺序有关。本轮顺序是 **dashboard 03:04 先起、portal 03:04:52 后起**，理论上应该收得到心跳。

**需要谁做什么**
- 下一轮（或任何要动 dashboard 的会话）按这个顺序取证，两条命令就够：
  1. `curl -s -c ck.txt -X POST localhost:8858/auth/login -d "username=sentinel&password=sentinel"`（**form，别发 JSON**）
  2. `curl -s -b ck.txt localhost:8858/app/mall-portal/machines.json` + `docker logs --tail 80 sentinel-dashboard`
- 判据价值评估：**低**。仪表盘只是观测面，限流判据已有客户端命令口这条权威路径。除非要演示 dashboard 界面，否则不必为它单开一批。⇒ **不建议占用批次**，留在本文件即可。

## 2. `uni.showToast` 的淡出：未验（环境造成的验不了）

**现象**：判据 4 采到 toast 文本已在 DOM（`<p class="uni-simple-toast__text">人太多了，稍后再试</p>`，父链 `UNI-TOAST.uni-fade-leave-active`），但过了 10s 以上再采仍在（`{"now":true,"toastPresent":true}`）。

**已排除的原因**
- ❌「代码少了 hide」：`mall-app-web/src/utils/http.ts:120-123` 走的是 `uni.showToast({icon:'none',title:…})`，淡出由 uni 的 H5 实现自己按 duration 收（不是本仓代码）。
- ❌「文本来自别处」：`grep -rn "人太多了" src/` 只有三处（`apis/ai.ts:114`、`pages/seckill/index.vue:273`、`utils/http.ts:122`），前两处都不是 toast 组件。
- ✅ **面板没开导致定时器节流**：同一时刻采到 `document.visibilityState = 'hidden'`、`document.hidden = true`、`performance.now()` = 68828ms。本机已有先例（`logs/2026-09-22-AI前端FA0-契约与传输探针.md`：hidden 时 15s 被量成 34.6s；以及 rAF 根本不跑）。定时器被节流 ⇒ hide 计时器不触发 ⇒ toast 常驻。

**当前最可能的怀疑**：无怀疑，就是环境。若要把这格补成已验，两条路：① 用户把内置浏览器面板打开（可见态下 toast 会正常淡出，肉眼即判）；② 自起无头 Chrome 走 CDP，在**可见**的 viewport 里采样（`reference-perf-measurement-constraints` 那条记忆里记的绕法）。

**需要谁做什么**：要么用户开一次面板顺手看一眼，要么这条按「故意不补验」结案 —— 因为它验的是 **uni-app 框架自己的淡出动画**，不是本仓 429 分支的正确性（后者已经有 DOM 一手读数）。**倾向后者**：不占批次。
