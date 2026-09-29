# 现象 · 侧车起得来但走不到模型：票校验的选路缺口，以及为它补的 in-situ 判据

**时间**：2026-09-29 **18:3x~18:4x**（🔴 原文写 19:4x~20:0x 是按推算写的，快约 60~70 分钟；以 `.qoder-tmp/sidecar-closeout.py` mtime 18:37 与上表 usage 日志行内时间戳 18:35:25/18:35:26 为准改正）（手工会话 · **只起一枚 Python 侧车**，零 JVM）
**起因**：上一轮我说「那行带 usage 的日志还没在真跑着的服务里打印过」。要把这条 🟡 转成 ✅，就得起 mall-ai 打一发 —— 结果**第一发就撞出一个真缺口**。

## 1. 排查过程

1. 底账先量：`GlobalMemoryStatusEx` = `ret=1 load=76% avail=**3.74 GiB**`（19:0x 那一次是 1.43 GiB，别的会话收了）；`ES=200`、`Nacos=200`；本机 java=0。⇒ 起一枚 Python 侧车绰绰有余，仍然不碰 JVM。
2. `app/ticket.py` 只有 `verify_ticket()`（回源问 portal 的 `/internal/ai/ticket/verify`），`main.py:142` 也只调它。但 **`config.py` 的注释早就写了另一条**：「没 `ticket-secret` ⇒ 票仍走批66 的回源校验那条路」⇒ 反面就是**配了 secret 该走本地验签**，而那条分支从来没接上。
   - 后果：没起 portal 时，任何 `/chat/stream` 都会落进 `PortalUnreachable ⇒ 降级`（200 + fallback），**模型那一格永远测不到**；而批70 交的自签四件（`sign_ticket`/`verify_signed_ticket`/`looks_like_jwt`）在主干上其实是**死代码**。
3. 补 `resolve_ticket(secret, client, ...)`：`secret 配了` **且** `票长得像 JWT` ⇒ 本地验签；否则回源。🔴 **两个条件缺一不可** —— 只按"有没有密钥"选路，会把 Java 换发的**不透明票**送去 HMAC 验签 ⇒ 全量 401，等于把批66 那条通路弄断（这条就是新判据 `test_opaque_ticket_still_goes_to_portal_even_when_secret_is_set` 存在的理由）。
4. 返回值带 `via`（`signed` / `portal`），进 `开始流式` 那行日志 ⇒ 「这单权限是哪条通道给的」在运维面可查。
5. 起进程用 `.qoder-tmp/run-mall-ai.py`（runner 侧 `logging.basicConfig(INFO)`）—— **不动生产代码**；理由就是批66 那条现证：生产码没配 handler 时真服务上只剩 WARNING，当时被 pytest 的 `caplog` 掩了一整轮。

## 2. 交付物

| 文件 | 内容 |
|---|---|
| `mall-ai/app/ticket.py` | 新增 `resolve_ticket()`（选路 + 空票先挡 + 验签失败翻成 `TicketRejected('signed-…')`）；🔴 没改 `verify_ticket` 的签名 |
| `mall-ai/app/main.py` | 调用点换成 `resolve_ticket`；`开始流式` 日志加 `ticket_via=` |
| `mall-ai/tests/test_ticket_routing.py` | **10 条**新判据（见下） |
| `.qoder-tmp/run-mall-ai.py`、`.qoder-tmp/in-situ-chat.py` | 起/停侧车的 runner 与四发 in-situ 客户端（都在 gitignored 目录） |

## 3. 一手读数

**套件**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` ⇒ **97 passed / 2.53 s**（上一档 87 ⇒ +10）。新判据里三条是反向对照：`篡改签名 ⇒ TicketRejected('signed-…')` 且**一条 portal 请求都不该发**、`错密钥 ⇒ 拒`、`Java 回 code≠200 ⇒ PortalUnreachable（不许翻成 401 让前端无限重换票）`；两条是选路的正例：`JWT+secret ⇒ 本地`、`不透明票+secret ⇒ 仍回源`。

**真进程 in-situ 四发**（`.qoder-tmp/in-situ-chat.py`，只有第①发掉 token）：

| 发 | 形状 | 读数 |
|---|---|---|
| ① 正确签名票 | **HTTP 200**，`content-type=text/event-stream` | 帧序列 `['delta','done']`；`delta.text='知道了'`、`done.finishReason='stop'`、`aiFallback=false`、`traceId` 有值 |
| ② 篡改签名（末 4 字符改掉） | **HTTP 401** | `{"code":40101,...}` ⇒ 证**真在验签**，不是只 decode |
| ③ 无票 | **HTTP 401** | 同上 `40101` |
| ④ 只有非 chat scope 的票 | **HTTP 403** | `{"code":40301,"message":"当前票不含该能力"}` ⇒ 批70 判据②「scope 不足是 403 不是 401」在真进程里成立 |
| 汇总 | `200 / 401 / 401 / 403` | 期望成立 = **True** |

**侧车自己的日志**（`.qoder-tmp/mall-ai-live.log`，两行成对）：
```
INFO mall-ai trace_id=d698cf77… request_id=14e1a6c2… thread=900101:probe-in-situ scope=('chat',) ticket_via=signed resume=N content='只回三个字' 开始流式
INFO mall-ai trace_id=d698cf77… frames=1 first_token_ms=1155 total_ms=1156 disconnect=False prompt_tokens=58 completion_tokens=35 total_tokens=93
```
⇒ 上一轮那条 🟡「usage 日志只在假客户端里见过」**转 ✅**：真进程、真模型、真 token 数（`58/35/93`）。同一条 trace_id 把"权限来源"与"这单花了多少"串起来了 —— M7 分账要的就是这一对。

**停与验停**：按端口反查 PID=14924 → 断言映像名是 `python.exe` 才 `Stop-Process` → 2 s 后 `netstat` 无 `:8000 LISTENING`。全程没碰别人的 5 枚 node/ollama 进程。

## 4. 归属

- 这条缺口归 **批70 的 A1 安全四件**：卡上判据①（自签票验签）当时是**单测 + 变异**过的，但主干没接线 ⇒ 四件里有两件是"写好了没人调"。现在接上了，且有了真进程读数。
- ⚠️ 它同时说明一件事：**"测试全绿"不等于"这条码在跑"** —— 97 条判据里没有任何一条能发现 `verify_signed_ticket` 是死代码（假客户端只测被调到的函数）。⇒ 下一轮起我要给"主干可达性"补一类判据（从 `main.py` 出发的引用扫描，或对 `/health` 指纹断言能力位）。

## 5. 三分法

- ✅ **已实测**：97 条套件；in-situ 四发读数（200/401/401/403 与帧形状）；侧车日志两行（`ticket_via=signed` + `prompt_tokens=58 completion_tokens=35 total_tokens=93`、`first_token_ms=1155`）；停进程并证端口已闭。
- 🟡 **已改未实测**：`resolve_ticket` 的 `portal` 那一路**没有在真进程里跑过**（本轮没起 portal）⇒ 它与 Java `/member/ai/ticket` 换票口的对接仍只有单测（假传输）证据；H5 侧真票换票链（W4）照旧挂着。
- ⚪ **非代码问题**：`frames=1` 是因为回答只有三个字（"知道了"）+ done，不是丢帧；`X-AI-Fallback` 头在没有降级时不打，属设计。
- **环境**：侧车已停（PID 14924 已杀、端口闭）；`ssh -fN mallcloud` 隧道留跑；本机 java=0；Ollama 仍是 17:5x 那一次拉起的。
- **恢复后第一条命令**：`cd mall-ai && PYTHONPATH=. .venv/Scripts/python.exe -m pytest -q`（期望 **97**）；要再现 in-situ 就读这份日志 §3 的两条命令（runner + 四发客户端），⚠️ 别忘了**用完按 PID 停**。
