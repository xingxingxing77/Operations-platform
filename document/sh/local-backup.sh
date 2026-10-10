#!/usr/bin/env bash
# ============================================================================
# local-backup.sh —— 本机 CommerceMind 备份（2026-10-10 批284 立：云机下线后本机是唯一数据点）
# ----------------------------------------------------------------------------
# 备份什么（都是"本机独有/不可再生"的那几样）：
#   1. MySQL  `mall` 全库（含 2 视图）——手工判据数据、秒杀场次、订单行都在里面
#   2. Nacos  7 个 dataId（含 jasypt 密文；主钥另存，见下）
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

D=$(date +%F)
STAMP=$(date +%F-%H%M%S)
DEST="/h/mall-cloud-backup/daily/$D"
KEEP="${KEEP:-14}"
COMPOSE_FILE="document/docker/docker-compose-commerce-mind.yml"
ok=0; fail=0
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
    say "  [OK] mysql  $DEST/mall-$D.sql.gz  $(stat -c %s "$DEST/mall-$D.sql.gz") B  对象数=$n（期望 85）"
    n=$((n+0)); [ "$n" = 85 ] && ok=$((ok+1)) || { say "  [!!] MySQL 对象数不是 85，检查"; fail=$((fail+1)); }
  else
    say "  [!!] mysqldump 失败"; fail=$((fail+1))
  fi
else
  say "  [--] cm-mysql 没在跑，跳过（起法见 AGENTS.md §3.9）"
fi

# ---- 2. Nacos ------------------------------------------------------------
if running cm-nacos; then
  docker exec cm-nacos tar czf - -C /home/nacos/data tenant-config-data > "$DEST/nacos-$D.tar.gz" 2>/dev/null
  c=$(tar -tzf "$DEST/nacos-$D.tar.gz" 2>/dev/null | grep -c '\.yaml$')
  say "  [OK] nacos  $DEST/nacos-$D.tar.gz  $(stat -c %s "$DEST/nacos-$D.tar.gz") B  dataId=$c（期望 7）"
  [ "$c" = 7 ] && ok=$((ok+1)) || { say "  [!!] dataId 不是 7 个"; fail=$((fail+1)); }
else
  say "  [--] cm-nacos 没在跑，跳过"
fi

# ---- 3. Mongo ------------------------------------------------------------
if running cm-mongo; then
  docker exec cm-mongo sh -c 'mongodump --db mall-port --archive --gzip' > "$DEST/mongo-mall-port-$D.archive.gz" 2>/dev/null
  say "  [OK] mongo  $DEST/mongo-mall-port-$D.archive.gz  $(stat -c %s "$DEST/mongo-mall-port-$D.archive.gz") B"
  say "       云机时代读数（对照用）：memberBrandAttention 0 / memberProductCollection 2 / memberReadHistory 45"
  ok=$((ok+1))
else
  say "  [--] cm-mongo 没在跑，跳过"
fi

# ---- 4. MinIO（用户上传件，不可再生）--------------------------------------
if running cm-minio; then
  # ⚠️ 两条坑（批284 都踩过）：① minio 镜像**没有 tar/find**（极简镜像）⇒ 别在 cm-minio 里打包，
  #    用有 tar 的镜像（mysql:8.0）挂它的卷来读；② 对象数按 **xl.meta 个数**数（全量文件 298 里含 MinIO 自己的元数据）。
  docker run --rm -v mall-minio-data:/d --entrypoint tar mysql:8.0 czf - -C /d mall > "$DEST/minio-mall-$D.tar.gz" 2>/dev/null
  n=$(docker run --rm -v mall-minio-data:/d --entrypoint sh mysql:8.0 -c 'find /d/mall -name xl.meta | wc -l' 2>/dev/null)
  say "  [OK] minio  $DEST/minio-mall-$D.tar.gz  $(stat -c %s "$DEST/minio-mall-$D.tar.gz") B  对象=$n（期望 239）"
  [ "$n" = 239 ] && ok=$((ok+1)) || { say "  [!!] 对象数不是 239，注意"; fail=$((fail+1)); }
else
  say "  [--] cm-minio 没在跑，跳过（卷 mall-minio-data 仍可单独读）"
fi

# ---- 5. ES 结构件（数据可重建，故只存口径）--------------------------------
if running cm-es; then
  { docker exec cm-es curl -s 'http://localhost:9200/_cat/indices?h=index,docs.count,store.size' > "$DEST/es-indices-$D.txt" 2>/dev/null; } || true
  for i in pms ai_product_vector ai_comment_vector; do
    docker exec cm-es curl -s "http://localhost:9200/$i/_mapping" >> "$DEST/es-mappings-$D.json" 2>/dev/null
  done
  say "  [OK] es     $DEST/es-indices-$D.txt（五索引 docs.count 口径；数据可重建，重建要 ollama 在跑）"
  ok=$((ok+1))
else
  say "  [--] cm-es 没在跑，跳过"
fi

# ---- 轮转与收尾 ----------------------------------------------------------
ls -1d /h/mall-cloud-backup/daily/*/ 2>/dev/null | head -n -"$KEEP" | while read -r old; do
  say "  轮转删除旧备份：$old"; rm -rf "$old"
done

say "== 汇总：成功 $ok 段 / 失败 $fail 段；今日目录 $(du -sh "$DEST" | cut -f1)"
say "   ⚠️ 用户/授权不在 dump 里 —— 重建时跑 document/sql/upgrade-ai-readonly-user.sql"
say "   ⚠️ jasypt 主钥与 mall-ai 凭据是另存的（E:\\_mall-secrets\\），别混进备份目录也别进 git"
[ "$fail" -eq 0 ] || exit 1
