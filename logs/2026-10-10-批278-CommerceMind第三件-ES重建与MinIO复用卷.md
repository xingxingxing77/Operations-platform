# 批278 · CommerceMind 第三件：ES 五索引按云机 mapping 重建（4 小件已含文档）+ MinIO 复用卷验证 + MySQL 漂移判定

时间：2026-10-10 21:20~21:42（锁 `qoder-2026-10-10-commercemind`，批278）
一句话：本机 ES 现在有**与云机同 mapping 同文档数**的五个索引（`pms` **110** 是这个判据的关键——同样 20 个源文档，动态 mapping 只给 20 条，带上真 mapping 才是 110）；MinIO 复用既有卷读到 **239 个对象 / 24 MB**；MySQL 判定"云机没漂"（两份 dump 逐行相同，只差一行时间戳）⇒ 本机副本仍是最新，**不需要重灌**。

---

## 一、现象与开工前置

批277 收口时剩余两件：ES 未起、MySQL 副本可能过期。
开工复测：内存 avail phys **2.96 GB**；Docker VM `vm.max_map_count = 262144`（ES 8 的下限，**刚好达标**）；**ollama 没在跑**（0 进程）⇒ 向量索引"重算"这条路本轮不可用——但也因此发现了更省的路：**已拉回的 `_source` 里带 `vec` 字段**，重放即可，不必重算。

## 二、排查过程（六处工装自己咬自己，全部当场改对）

1. `docker compose up -d es` → `no such service: es`：compose **服务名**是 `elasticsearch`（`cm-es` 只是 `container_name`）。⇒ 判据里引用服务名要用 `docker compose config --services` 核。
2. 后台跑脚本**卡死不动**：`docker exec -i` 在 `input=None` 时**继承父进程 stdin**，后台没有终端 ⇒ 永久等待。修法：一律显式给空输入。
3. `text=True` 与 `input=bytes` 不能混用（`TypeError: write() argument must be str, not bytes`）——更阴的是**写线程抛异常时 curl 仍收到空 body**：`PUT /pms` 空体 ⇒ ES **用默认设置建了一个索引**，于是后面看到"空态里已经有 pms/ai_product_vector 0 条"。
4. settings 前缀拼错成 **`index.index.*`**（`_settings` 返回 `{idx:{settings:{index:{…}}}}`，我铺平后又套了一层 `{'settings':{'index':…}}`）⇒ `unknown setting` 全红；而"全红"的同时 `_bulk` 又把 4 个小索引**自动建成了动态 mapping**（`pms` 只认 20 条）。
5. 删索引要 **DELETE 不带 body**（带空 body 的那次没删掉，第二次才干净）。
6. 判"向量在不在 _source" 时我按 `*vector*/*embedding*` 找键，实际字段名是 **`vec`** ⇒ 假红；改成打印 `_source` 键名后一眼看见。

## 三、交付物

- 无新增仓库文件；本批产出的是**本机 ES 的可复现重建路径**与归档件里的再放脚本：`.qoder-tmp/b278c-es-rebuild.py`（删→按云机 mapping 建→重放→对账）。
- 归档里还多了一份"云机未漂"的证据：`mysql/mall-20261010-211801.sql.gz` 与 20:40 那份逐行相同。
- 顺手修掉 `b276-pull.py` 那条**假红判据**（视图语句用 `VIEW \`` 计数，不再写死 `CREATE ALGORITHM`）。

## 四、一手读数

| 项 | 判据 | 读数 |
|---|---|---|
| ES 五索引 | 按云机 settings/mapping 建出 | 5/5 `acknowledged:true`；`pms` mapping 带 **ik_max_word** |
| `pms` | `docs.count` == 云机 **110** | **110**（对照：同 20 个源文档在动态 mapping 下只算 **20** ⇒ 这条同时证明"mapping 正确"与"nested 生效"） |
| 4 个小索引 | 文档重放无错 | `pms` 20 条 / `ai_product_vector` 20 / `ai_faq_vector` 48 / `ai_comment_vector` 4，`errors=false` |
| 存储大小 | ⚠️ 不是判据 | 本机 `pms` 36.6kb vs 云机 52.3kb、`ai_product_vector` 308kb vs 949kb（分片布局/`_source` 压缩差异）⇒ **别拿 store.size 判相等** |
| `ai_bench_product_vector` | 建出但空 | 0 条（要 10,000 条 ⇒ 需 ollama + `bench_load --seed 20261009`；本轮 ollama 未起） |
| MinIO | 复用既有 `mall-minio-data` 可读 | 桶 `mall` **239 个对象 / 24 MB** 全部列出（含 09-19~10-01 的图） |
| MySQL 漂移 | 两份 dump 逐行比 | 行数 2677=2677、**差异只有 1 行**（`-- Dump completed on …` 时间戳）⇒ 云机未漂，本机副本仍最新 |
| 内存 | 起 ES+MinIO 后 | avail phys 2.96 → **2.11 GB**；`es-data` 卷 3.017 MB |
| 容器 | 现状 | `cm-es` Up、`cm-minio` healthy（其余五件 Exited，卷全留） |

## 五、三分法

- ✅ **已实测**：五个索引按云机 mapping 建出、4 个小索引文档数逐索引与云机相同、`pms` 110（带对照解释）、MinIO 复用卷 239 对象可读、MySQL 未漂（无需重灌）。
- 🟡 **已修未实测**：
  1. `ai_bench_product_vector` **0 条**（云机 10,000）——恢复第一条命令：起 ollama（本机 GPU）→ `cd mall-ai && ./.venv/Scripts/python.exe jobs/bench_load.py --products 10000 --seed 20261009 --index ai_bench_product_vector`（批量嵌入 35.37 doc/s ⇒ ≈4.7 min）。
  2. 本机 ES 的**检索面端到端**没跑（要 mall-search JVM；那需要把端口发布 ⇒ 停隧道，属"切换预演"，要窗口）。
  3. `pms` 索引在云机是由 `importAll` 从现库生成的；本机这份是**重放云机的 `_source`** ⇒ 两者文档数相同但**不是同一条生成路径**。下次刷新 MySQL 后若要严格同步，仍推荐走 `importAll` 重生成（或重放新拉的文档）。
- ⚪ **非代码问题**：ollama 未起（用户侧应用）；云机 `backup.sh` 四处缺仍按令未修；口径翻面仍归切换批。
- 环境停净：`cm-es`/`cm-minio` 已 `compose stop`（**卷全留**：es 3.017 MB / minio 复用 `mall-minio-data`）；隧道未动；旧 `mall-*` 容器与 `mall-swarm_*` 卷未动。
  **重启方式**：`docker compose -f document/docker/docker-compose-commerce-mind.yml -f document/docker/docker-compose-commerce-mind-noports.yml up -d elasticsearch minio`（+ 需要时 `mysql nacos mongo rabbitmq redis`）。
