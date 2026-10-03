# 2026-10-03 · 三模块 IT 合跑校准 197（推算→真数）+ OwnershipGuardIT F=0 复核

> 性质：**验证轮，非批次**（零生产代码改动）。承接队列 `next_run_hint` 下一步候选 ①。
> 时间：2026-10-03 13:3x~14:1x（`date` 读数见下）。档位：**C 档（只起 Docker 引擎）**。

---

## 现象

队列 `baseline_it_combined` 停在 **197 🟡 推算**（批128 加 `AuthCodeSceneIT` 2 条后算出），批126 的真数是 195；
另 `OwnershipGuardIT` 在批126 做过「发布可见性时序」修复，其 F=0 需要下一枪复核。两条都挂在一句「等下次三模块合跑」。

## 排查过程

1. 内存门（`GlobalMemoryStatusEx`，`.qoder-tmp/mem.py`）：物理可用 **5.85 G** / 提交可用 **8.54 G** ⇒ 够跑标准 argLine（不用低内存档）。
2. `tasklist | grep -i java` = **0 行**（无别的会话的 JVM；⛔ 未用带 `/fi` 的过滤器，按 AGENTS §8 那是假返回空的老坑）。
3. Docker 引擎**没起**（`docker version` 报 pipe 不存在）⇒ 起 `E:\Docker\Docker Desktop.exe`，约 16 s 后 `Server.Version = 27.5.1`。
4. `docker ps` 见 **`mall-minio` 随引擎自起**（Up）⇒ 满足 `MemberFileUploadIT` 对「本机 MinIO 在位」的依赖（AGENTS §3 C 档现证那条）。其余 `mall-*` 旧容器保持 Exited，**一个没动**（IT 的中间件由 Testcontainers 自起自收）。

## 交付物

- **无生产代码改动、无测试代码改动**。
- 队列 `plan/automation-queue.md`：`baseline_it_combined: 197` 由 🟡推算 改为 🔴实测（旧行原文搬 `plan/queue-archive-状态头.md`）；`next_run_hint` 标记候选 ① 已完成。
- 本日志。

## 一手读数

命令（§5 模板，标准 argLine）：

```
mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"
```

- **`BUILD SUCCESS` / `Total time: 30:40 min`**（`.qoder-tmp/it-combined.log`，exit 0）。
- reactor 汇总三行 = admin **38** + search **5** + portal **154** ⇒ **Σ197**；F=E=skip=**0**。
- **两法交叉相等**：逐类 `Time elapsed: … -- in …` 求和 = **197**，**类数 34**（与 reactor 汇总逐字相等）。
- **`OwnershipGuardIT` 5/5，Failures 0** ⇒ 批126 时序修复后的 **F=0 复核通过**。
- 门户侧最重的仍是 `SeckillConcurrencyIT` 24 条 / 12.52 s；`MemberFileUploadIT` 3/3（MinIO 在位，未复现批60 的环境红）。
- 环境：Docker `27.5.1` + `mall-minio` Up；未起任何 JVM/node（收口复扫 java/node 进程 **0**）。

## 三分法

- ✅ **已实测**：上列 IT 合跑读数（`baseline_it_combined` 197 真数 + `OwnershipGuardIT` F=0）。
- ⚪ **非代码问题 / 不在本枪范围**：门禁 **311** 与 `mall-ai` pytest **407** 本轮**未跑**（本枪只校 IT 合跑这一条基线；那两条各自有实测出处，不受本枪影响）。
- 环境停净：Docker 引擎与 `mall-minio` **保留**（C 档 IT 必需，AGENTS §3「必需容器不停」）；`ssh -fN mallcloud` 隧道是本就在用的，未动；我起的先后两枚进程（Docker Desktop）按 §2「不停引擎」留下，未起任何 JVM/node。
