#!/usr/bin/env bash
# ============================================================================
# local-backup.sh —— 本机 CommerceMind 备份（2026-10-10 批284 立：云机下线后本机是唯一数据点）
# ----------------------------------------------------------------------------
# 备份什么（都是"本机独有/不可再生"的那几样）：
#   1. MySQL  `mall` 全库（含 2 视图）——手工判据数据、秒杀场次、订单行都在里面
#   2. Nacos  11 个 yaml dataId（含 jasypt 密文；主钥另存，见下）——🔴 2026-10-17 D104-7b 校准 7→11，见 §2 那一段的注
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
    say "  [OK] mysql  $DEST/mall-$D.sql.gz  $(stat -c %s "$DEST/mall-$D.sql.gz") B  对象数=$n（期望 94）"
    # 🔴 MO-M1f 校准：期望值 85 → **94**（MallOps 的 ops 九表自 MO-M1d 起在册，见 docs/database/schema-changes.md 的 MO-M1 节）。
    #    ⛔ 再把期望改回 85 去「让备份绿」——那等于用假期望掩盖漏表；这一行的用途就是数对不对。
    n=$((n+0)); [ "$n" = 94 ] || { say "  [!!] MySQL 对象数不是 94，检查"; fail=$((fail+1)); }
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
  say "  [OK] nacos  $DEST/nacos-$D.tar.gz  $(stat -c %s "$DEST/nacos-$D.tar.gz") B  dataId=$c（期望 11）"
  # 🔴 2026-10-17 D104-7b 校准：期望 7 → **11**。一手对照 = 前一日那份 tar 的逐字差集
  #   （`/h/mall-cloud-backup/daily/2026-10-16` 的 yaml 数 = 7；今日 = 11。多出的四枚是
  #   `mall-admin-probe-dev` / `mall-portal-dev2` / `mall-probe-ascii` / `mall-probe-cn` —— 本仓限流探测线
  #   （RL1~RL3 / 批305~310）留下的配置，容器目录现数也是 11 枚 yaml ⇒ 与 tar 同值）。
  #   变化方向是**多备份了**而不是漏备份 ⇒ 安全侧；⛔ 别把期望改回 7 去「让备份绿」，那等于把四枚配置划出备份。
  #   ⚠️ 未独立证实的一半：差异出现在 cm-nacos 重启之后，「重启把 derby 里的配置再物化成文件」只是候选解释，
  #   没拿第二枚读口（v3 API  guessed path 404）交叉过 ⇒ 只当"期望值过期"处理，别引成结论。
  [ "$c" = 11 ] || { say "  [!!] dataId 不是 11 个"; fail=$((fail+1)); }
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
  for i in pms ai_product_vector ai_comment_vector; do
    docker exec cm-es curl -s "http://localhost:9200/$i/_mapping" >> "$DEST/es-mappings-$D.json" 2>/dev/null
  done
  say "  [OK] es     $DEST/es-indices-$D.txt（六索引 docs.count 口径；数据可重建，重建要 ollama 在跑）"
  need_size es "$DEST/es-indices-$D.txt" 100
  # 🔴 批322 更正：期望 5 → 6 —— 第 6 枚 = ai_bench_live_only（9,587，评估语料的"在售"子集索引；
  #    RAG5 备份（10-12 01:25，当时逐 5 枚 ✓）之后才在位）。它与 ai_bench_product_vector 同为常驻件。
  l=$(wc -l < "$DEST/es-indices-$D.txt"); [ "$l" = 6 ] || { say "  [!!] es-indices 行数=$l（期望 6 个索引）"; fail=$((fail+1)); }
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
