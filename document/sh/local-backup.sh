#!/usr/bin/env bash
# ============================================================================
# local-backup.sh —— 本机 CommerceMind 备份（2026-10-10 批284 立：云机下线后本机是唯一数据点）
# ----------------------------------------------------------------------------
# 备份什么（都是"本机独有/不可再生"的那几样）：
#   1. MySQL  `mall` 全库（含 2 视图）——手工判据数据、秒杀场次、订单行都在里面
#   2. Nacos  7 个 yaml dataId（含 jasypt 密文；主钥另存，见下）——🔴 期望值沿革 7→11→7，**理由与事故出处全在 §2 那一段的注**
#   3. Mongo  `mall-port`（会员收藏/关注/浏览历史，MySQL 无第二份）
#   4. MinIO  桶 `mall` 的对象（用户上传的商品图，只有本机这一份）
#   5. ES     五索引的 settings/mapping + docs.count（**数据本身可重建**：pms 靠 importAll、
#             ai_* 靠嵌入作业、bench 靠 `bench_load --seed 20261009`；重建需要 ollama 在跑）
#
# ⛔ 不进仓库、不进 git：落点固定 H:\mall-cloud-backup\daily\<日期>\，保留 14 天。
# ⛔ 本脚本不备份的（有意）：MySQL 的用户/授权（`mysqldump <库>` 带不出；重建走
#    `document/sql/upgrade-ai-readonly-user.sql` + compose 里的 root 口令）；
#    jasypt 主钥与 mall-ai 四把凭据（另存仓外 `E:\_mall-secrets\`，别混进备份目录）。
#
# 用法：bash document/sh/local-backup.sh          # 跑一次
#       KEEP=30 bash document/sh/local-backup.sh  # 保留 30 天
# ============================================================================
set -uo pipefail
# 🔴 本脚本从 Git Bash 跑必须带这两条：`tar czf -` 里的 `-` 会被 MSYS 改成盘符路径
#    （批287 现证：不加 ⇒ minio/nacos 两段产出 0 B 且报错被 2>/dev/null 吞掉，脚本仍打 [OK]）
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

D=$(date +%F)
STAMP=$(date +%F-%H%M%S)
DEST="/h/mall-cloud-backup/daily/$D"
KEEP="${KEEP:-14}"
COMPOSE_FILE="document/docker/docker-compose-commerce-mind.yml"
ok=0; fail=0; skip=0
need_size() { # need_size <段名> <文件> <下限字节>：不足下限就记一条失败
  local sz; sz=$(stat -c %s "$2" 2>/dev/null || echo 0)
  if [ "$sz" -lt "$3" ]; then say "  [!!] $1 产物只有 $sz B（下限 $3 B）⇒ 记失败"; fail=$((fail+1)); else ok=$((ok+1)); fi
}
say() { printf '%s\n' "$*"; }

mkdir -p "$DEST"
say "== CommerceMind 备份 $(date '+%F %T') → $DEST"

# 容器必须在跑；缺哪个就跳过哪一段（不硬失败，最后汇总）
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }

# ---- 1. MySQL -------------------------------------------------------------
if running cm-mysql; then
  # ⚠️ 口令必须在**容器内**展开：`docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD"` 取的是宿主的值（通常为空）
  if docker exec cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysqldump -uroot \
       --single-transaction --routines --triggers --set-gtid-purged=OFF \
       --default-character-set=utf8mb4 --databases mall' 2>/dev/null | gzip > "$DEST/mall-$D.sql.gz"; then
    n=$(docker exec cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B -e "select count(*) from information_schema.tables where table_schema=\"mall\""')
    say "  [OK] mysql  $DEST/mall-$D.sql.gz  $(stat -c %s "$DEST/mall-$D.sql.gz") B  对象数=$n（期望 104）"
    # 🔴 MO-M1f 校准：期望值 85 → **94**（MallOps 的 ops 九表自 MO-M1d 起在册，见 docs/database/schema-changes.md 的 MO-M1 节）。
    # 🔴 2026-10-17 08:1x 校准：94 → **95**。多出的那一枚 = `ops_trade_event`（D104-7b 落库，M9 支付域事件台账表），
    #    出处 = `docs/database/schema-changes.md:587` 那句「改前/改后 information_schema.tables **逐名 diff：只多 ops_trade_event**」
    #    + 现库 `ops_%` 名单十条（audit_event / diagnosis_event / diagnosis_run / fault_injection / incident /
    #      incident_evidence / reconcile_receipt / repair_execution / repair_plan / trade_event）。方向是**多一张在册表**，
    #    不是漏 ⇒ 与下面那条「⛔ 别用假期望掩盖漏表」不冲突：期望值跟着已登记的 DDL 走，每次调都要能指回登记行。
    #    ⛔ 再把期望改回 85/94 去「让备份绿」——那等于用假期望掩盖漏表；这一行的用途就是数对不对。
    # 🔴 2026-10-19 18:4x 校准：95 → **97**。多出的两枚 = `ops_workflow_run` / `ops_workflow_step`
    #    （M12 跨域工作流两表，D92 第十二轮落库、第十三轮授权，出处 docs/database/schema-changes.md 的 MO-M12wf / MO-M12wf-2 节）。
    # 🔴 2026-10-24 16:1x 校准：97 → **98**。多出的一枚 = `ops_detect_cursor`（L1a-2 检测器游标，
    #    出处 docs/database/schema-changes.md 第 23 行）；L1a 收口时漏改本行，本轮首次备份的 98 才是现库正确值。
    # 🔴 2026-10-24 16:5x 校准：98 → **101**。多出的三枚 = `ops_trade_fact` / `ops_message_attempt` /
    #    `ops_observation_snapshot`（L1b/d/f，出处 docs/database/schema-changes.md 第 24 行）。
    # 🔴 2026-10-25 09:3x 校准：101 → **102 → 103**（中间 102 是 L4c job_heartbeat 的读数差沿革）；
    #    本轮新增 `ops_trace_link`（L1c，schema-changes 第 26 行）。
    # 🔴 2026-11-08 校准：103 → **104**。多出的一枚 = `ums_member_ai_preference`（批142 落库，schema-changes 第 9 行；
    #    当时该批走的是临时快照没回来校准本行——不是漏表，方向是多一张在册表）。
    #    🔴 同日稍后：对话链剔除批 DROP 了该表（schema-changes 第 30 行）⇒ 现库对象数回到 103。
    #    ⛔ 再把期望改回 103/104 去「让备份绿」——期望值跟着已登记的 DDL 走，每次调都要能指回登记行。
    # 🔴 2026-11-21 校准：校验值 104 → **103**（#30 删表后实况；校验值此前漏跟着注释走，#30 只改了注释）。
    #    🔴 同日稍后：P3-2 第 31 行落表 `ops_alert_outbox`（schema-changes 第 31 行）⇒ 现库回 **104**，校验值同步回 104。
    n=$((n+0)); [ "$n" = 104 ] || { say "  [!!] MySQL 对象数不是 104，检查"; fail=$((fail+1)); }
    need_size mysql "$DEST/mall-$D.sql.gz" 20000
  else
    say "  [!!] mysqldump 失败"; fail=$((fail+1))
  fi
else
  say "  [--] cm-mysql 没在跑，跳过（起法见 AGENTS.md §3.9）"; skip=$((skip+1))
fi

# ---- 2. Nacos ------------------------------------------------------------
if running cm-nacos; then
  docker exec cm-nacos tar czf - -C /home/nacos/data tenant-config-data > "$DEST/nacos-$D.tar.gz" 2>/dev/null
  c=$(tar -tzf "$DEST/nacos-$D.tar.gz" 2>/dev/null | grep -c '\.yaml$')
  say "  [OK] nacos  $DEST/nacos-$D.tar.gz  $(stat -c %s "$DEST/nacos-$D.tar.gz") B  dataId=$c（期望 7）"
  # 🔴 2026-10-17 08:2x 校准：期望 11 → **7**（D104-7b 那次写的「7→11」是把**瞬态**当成了基线，现按实况更正）。
  #   11 那枚数是 02:11 那一刻的真实文件数，多出的四枚全是**实验件**：`mall-admin-probe-dev.yaml` /
  #   `mall-portal-dev2.yaml` / `mall-probe-ascii.yaml` / `mall-probe-cn.yaml`（前端线 MO-F4r 为 WO-6 根因
  #   做的四组交叉判别，按它自己的收口条款「删掉自己发的每一把」应当删掉）。
  #   07:48 那一跑读到 5 枚 = **一次误删事故**，不是脚本坏：前端线把「覆盖式发布」当成了「我发的」——
  #   它先按同一 dataId 覆盖了 `mall-admin-dev.yaml` / `mall-portal-dev.yaml` 的正文（去中文注释的实验版），
  #   收口时把这六把一起删了，于是**两枚后端真配置跟着没了**。出处：
  #   `E:\java-agent\mall-admin-web\logs\2026-10-17-MO-F4r-WO6根因与窗口走查.md:29` 与同文件 `:63`
  #   （原文「删掉我发的六把…全回 true」⇒ 数 11-6=5 与本行那次读数逐枚对上）。
  #   已于 08:1x 按 `daily/2026-10-16/nacos-2026-10-16.tar.gz` 的正文回灌两枚，读口回读 **sha256 与源件全等**
  #   （admin 2903 B / ENC 8 处，portal 1633 B / ENC 5 处），五枚在线的未受影响 ⇒ 稳态 = 7 枚 yaml。
  #   ⛔ 别再拿这个数当「随便调」的口：要改期望值必须先答「少的那几枚是实验件还是真配置」，
  #     答不出就按本行这样先取**第二枚读口**交叉（见下条更正）。
  #   ✅ 上一版那句「未独立证实：v1/v3 读口没交叉过」现已证实并**推翻了两处结论**：`GET /nacos/v1/cs/configs`
  #   读的是 dump 出来的文件树（不是 derby），**写后有滞后**（现证：POST 回 `true` 后同 dataId GET 回 404，
  #   约 1 分钟内 dump 追上后回 200）⇒ 「读口 404」既不能证「配置被删」，也不能证「内容非 ASCII 所以不存在」。
  [ "$c" = 7 ] || { say "  [!!] dataId 不是 7 个"; fail=$((fail+1)); }
  need_size nacos "$DEST/nacos-$D.tar.gz" 1000
else
  say "  [--] cm-nacos 没在跑，跳过"; skip=$((skip+1))
fi

# ---- 3. Mongo ------------------------------------------------------------
if running cm-mongo; then
  docker exec cm-mongo sh -c 'mongodump --db mall-port --archive --gzip' > "$DEST/mongo-mall-port-$D.archive.gz" 2>/dev/null
  say "  [OK] mongo  $DEST/mongo-mall-port-$D.archive.gz  $(stat -c %s "$DEST/mongo-mall-port-$D.archive.gz") B"
  say "       云机时代读数（对照用）：memberBrandAttention 0 / memberProductCollection 2 / memberReadHistory 45"
  need_size mongo "$DEST/mongo-mall-port-$D.archive.gz" 100
else
  say "  [--] cm-mongo 没在跑，跳过"; skip=$((skip+1))
fi

# ---- 4. MinIO（用户上传件，不可再生）--------------------------------------
if running cm-minio; then
  # ⚠️ 两条坑（批284 都踩过）：① minio 镜像**没有 tar/find**（极简镜像）⇒ 别在 cm-minio 里打包，
  #    用有 tar 的镜像（mysql:8.0）挂它的卷来读；② 对象数按 **xl.meta 个数**数（全量文件 298 里含 MinIO 自己的元数据）。
  docker run --rm -v mall-minio-data:/d --entrypoint tar mysql:8.0 czf - -C /d mall > "$DEST/minio-mall-$D.tar.gz" 2>/dev/null
  n=$(docker run --rm -v mall-minio-data:/d --entrypoint sh mysql:8.0 -c 'find /d/mall -name xl.meta | wc -l' 2>/dev/null)
  say "  [OK] minio  $DEST/minio-mall-$D.tar.gz  $(stat -c %s "$DEST/minio-mall-$D.tar.gz") B  对象=$n（期望 239）"
  [ "$n" = 239 ] || { say "  [!!] 对象数不是 239，注意"; fail=$((fail+1)); }
  need_size minio "$DEST/minio-mall-$D.tar.gz" 1000000
else
  say "  [--] cm-minio 没在跑，跳过（卷 mall-minio-data 仍可单独读）"; skip=$((skip+1))
fi

# ---- 5. ES 结构件（数据可重建，故只存口径）--------------------------------
if running cm-es; then
  { docker exec cm-es curl -s 'http://localhost:9200/_cat/indices?h=index,docs.count,store.size' > "$DEST/es-indices-$D.txt" 2>/dev/null; } || true
  : > "$DEST/es-mappings-$D.json"   # 🔴 先清空：下面是 >> 追加，同一天跑两次会把 mapping 叠成双份（批287 现证 2,233 → 4,466）
  for i in pms ai_product_vector ai_comment_vector 'ai_ops_runbook_v*'; do
    docker exec cm-es curl -s "http://localhost:9200/$i/_mapping" >> "$DEST/es-mappings-$D.json" 2>/dev/null
  done
  say "  [OK] es     $DEST/es-indices-$D.txt（索引 docs.count 口径，含 KB 版本索引；数据可重建，重建要 ollama 在跑）"
  need_size es "$DEST/es-indices-$D.txt" 100
  # 🔴 批322 更正：期望 5 → 6 —— 第 6 枚 = ai_bench_live_only（9,587，评估语料的"在售"子集索引；
  #    RAG5 备份（10-12 01:25，当时逐 5 枚 ✓）之后才在位）。它与 ai_bench_product_vector 同为常驻件。
  # 🔴 2026-10-24 L6-1：知识库索引 `ai_ops_runbook_v<release>` 进备份面（当前 1 枚 ⇒ 6→7）。
  #    版本化索引会随发布新增，期望值按"现有 6 枚 + KB 版本索引数"动态算，⛔ 写死 7 让下一次发布就假红。
  # 🔴 2026-10-25 L1c：Zipkin 以 ES 为存储（`zipkin-span-<date>`，含历史日索引）⇒ 备份面 +Zipkin 索引数。
  kb=$(docker exec cm-es curl -s 'http://localhost:9200/_cat/indices/ai_ops_runbook_v*?h=index' 2>/dev/null | wc -l)
  zipkin=$(docker exec cm-es curl -s 'http://localhost:9200/_cat/indices/zipkin-*?h=index' 2>/dev/null | wc -l)
  # 🔴 2026-11-08：+ops-logs-*（L1e 日志船按日索引，2026-10-25/26 真跑产生两枚）——
  #    期望口径从「固定集合」改成「分类动态计数」：按日滚动的三族（KB 版本/Zipkin/ops-logs）
  #    都动态数，新的一天新索引不再假红（今天 12≠10 就是日期滚动撞上硬编码）。
  opslogs=$(docker exec cm-es curl -s 'http://localhost:9200/_cat/indices/ops-logs-*?h=index' 2>/dev/null | wc -l)
  expected=$((6 + kb + zipkin + opslogs))
  l=$(wc -l < "$DEST/es-indices-$D.txt"); [ "$l" = "$expected" ] || { say "  [!!] es-indices 行数=$l（期望 $expected = 6 + KB $kb + Zipkin $zipkin + ops-logs $opslogs）"; fail=$((fail+1)); }
else
  say "  [--] cm-es 没在跑，跳过"; skip=$((skip+1))
fi

# ---- 轮转与收尾 ----------------------------------------------------------
ls -1d /h/mall-cloud-backup/daily/*/ 2>/dev/null | head -n -"$KEEP" | while read -r old; do
  say "  轮转删除旧备份：$old"; rm -rf "$old"
done

say "== 汇总：成功 $ok 段 / 失败 $fail 段 / **跳过 $skip 段**；今日目录 $(du -sh "$DEST" | cut -f1)"
mkdir -p /h/mall-cloud-backup/daily
printf '%s  ok=%s fail=%s skip=%s  %s
' "$(date '+%F %T')" "$ok" "$fail" "$skip" "$DEST" >> /h/mall-cloud-backup/daily/backup.log
say "   ⚠️ 用户/授权不在 dump 里 —— 重建时跑 document/sql/upgrade-ai-readonly-user.sql"
say "   ⚠️ jasypt 主钥与 mall-ai 凭据是另存的（E:\\_mall-secrets\\），别混进备份目录也别进 git"
# 🔴 跳过也算不合格：定时任务跑在没起服务的栈上会产出"看着像成功"的空备份（批287 现证这个洞）
[ "$fail" -eq 0 ] || exit 1
if [ "$skip" -gt 0 ]; then say "  [!!] 有 $skip 段被跳过 ⇒ 这一份备份**不完整**（退出码 2 就是这个意思）"; exit 2; fi
