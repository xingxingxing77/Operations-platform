import json
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.parse
from datetime import datetime
from pathlib import Path

import requests

REPO = Path(r"E:\java-agent\mall-dev")
COMPOSE = REPO / "document" / "docker" / "docker-compose-native-backup.yml"
TMP = REPO / ".qoder-tmp" / "native-migration"
TMP.mkdir(parents=True, exist_ok=True)
OUT = Path(r"H:\mall-cloud-backup\2026-11-24\native-after")
ES_SOURCE_REPO = Path(r"H:\mall-cloud-backup\2026-11-24\pre-native-cutover\es-snapshots")
MYSQL = r"F:\mysql-8.0.40-winx64\bin\mysql.exe"
MYSQLDUMP = r"F:\mysql-8.0.40-winx64\bin\mysqldump.exe"
MONGODUMP = Path(r"E:\java-agent\mall-native\tools\mongodb-database-tools-windows-x86_64-100.20.1\bin\mongodump.exe")
MONGOSH = r"F:\mongodb\bin\mongosh.exe"
RABBITCTL = r"E:\RabbitMq\rabbitmq_server-4.2.4\sbin\rabbitmqctl.bat"
sys.path.insert(0, r"E:\java-agent\mall-native\scripts")
from dpapi import unprotect

native_root = unprotect(Path(r"E:\java-agent\mall-native\secrets\mysql-root.dpapi").read_bytes()).decode("utf-8")
source_credentials = json.loads(unprotect(Path(r"E:\java-agent\mall-native\secrets\source-credentials.dpapi").read_bytes()))
minio_credentials = source_credentials["minio"]
rabbit_credentials = source_credentials["rabbitmq"]

env = os.environ.copy()
env["MALL_BACKUP_MYSQL_ROOT_PASSWORD"] = native_root
env["MALL_BACKUP_MINIO_ROOT_USER"] = minio_credentials["root_user"]
env["MALL_BACKUP_MINIO_ROOT_PASSWORD"] = minio_credentials["root_password"]
env["MINIO_ROOT_USER"] = minio_credentials["root_user"]
env["MINIO_ROOT_PASSWORD"] = minio_credentials["root_password"]
env["MALL_BACKUP_RABBITMQ_USER"] = rabbit_credentials["default_user"]
env["MALL_BACKUP_RABBITMQ_PASSWORD"] = rabbit_credentials["default_password"]

manifest = {"started_at": datetime.now().astimezone().isoformat(), "services": {}}


def run(command, **kwargs):
    return subprocess.run(command, check=True, **kwargs)


def port_open(port):
    with socket.socket() as sock:
        sock.settimeout(0.3)
        return sock.connect_ex(("127.0.0.1", port)) == 0


def preflight():
    for port in (3307, 6379, 27017, 9000, 5672, 8848, 9200):
        if not port_open(port):
            raise RuntimeError(f"native service port {port} is not reachable")
    run(["docker", "version", "--format", "{{.Server.Version}}"], stdout=subprocess.DEVNULL)


def compose(*args):
    run(["docker", "compose", "-f", str(COMPOSE), *args], env=env, stdout=subprocess.DEVNULL)


def wait_health(container, timeout=150):
    deadline = time.time() + timeout
    while time.time() < deadline:
        result = subprocess.run(
            ["docker", "inspect", "-f", "{{.State.Health.Status}}", container],
            capture_output=True,
            text=True,
        )
        if result.returncode == 0 and result.stdout.strip() == "healthy":
            return
        time.sleep(2)
    raise RuntimeError(f"{container} did not become healthy")


def wait_http(url, timeout=150):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            if requests.get(url, timeout=2).status_code == 200:
                return
        except requests.RequestException:
            pass
        time.sleep(2)
    raise RuntimeError(f"HTTP service did not become ready: {url}")


def service_window(name, container, callback, http=None):
    compose("up", "-d", name)
    try:
        if http:
            wait_http(http)
        else:
            wait_health(container)
        value = callback()
        manifest["services"][name] = value
        print(f"{name}: ok {json.dumps(value, ensure_ascii=False)}")
    finally:
        compose("stop", name)


class RedisClient:
    def __init__(self, port):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=10)
        self.file = self.sock.makefile("rb")

    def command(self, *args):
        parts = [b"*%d\r\n" % len(args)]
        for arg in args:
            if isinstance(arg, str):
                arg = arg.encode("utf-8")
            elif not isinstance(arg, bytes):
                arg = str(arg).encode("utf-8")
            parts.append(b"$%d\r\n" % len(arg) + arg + b"\r\n")
        self.sock.sendall(b"".join(parts))
        return self._read()

    def _read(self):
        line = self.file.readline()
        if not line:
            raise EOFError("Redis closed connection")
        prefix, payload = line[:1], line[1:-2]
        if prefix == b"+":
            return payload
        if prefix == b"-":
            raise RuntimeError(payload.decode("utf-8", errors="replace"))
        if prefix == b":":
            return int(payload)
        if prefix == b"$":
            length = int(payload)
            if length == -1:
                return None
            data = self.file.read(length)
            if self.file.read(2) != b"\r\n":
                raise RuntimeError("invalid Redis bulk terminator")
            return data
        if prefix == b"*":
            length = int(payload)
            return None if length == -1 else [self._read() for _ in range(length)]
        raise RuntimeError("unknown Redis response")

    def close(self):
        self.file.close()
        self.sock.close()


def mysql_query(kind, text, timeout=600):
    if kind == "native":
        query_env = os.environ.copy()
        query_env["MYSQL_PWD"] = native_root
        command = [MYSQL, "-h", "127.0.0.1", "-P", "3307", "-uroot", "-N", "-B", "--default-character-set=utf8mb4"]
    else:
        query_env = env
        command = ["docker", "exec", "-i", "bk-mysql", "sh", "-c",
                   "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B --default-character-set=utf8mb4"]
    result = run(command, input=text, capture_output=True, text=True, encoding="utf-8",
                 errors="replace", env=query_env, timeout=timeout)
    return result.stdout.strip()


def mysql_content_parity():
    binary_types = {"binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob"}

    def columns(kind):
        text = mysql_query(kind, "select table_name, column_name, data_type from information_schema.columns"
                                  " where table_schema='mall' order by table_name, ordinal_position")
        out = {}
        for line in text.splitlines():
            table, column, data_type = line.split("\t")
            out.setdefault(table, []).append((column, data_type))
        return out

    def tables(kind):
        return mysql_query(kind, "select table_name from information_schema.tables"
                                  " where table_schema='mall' and table_type='BASE TABLE' order by 1").splitlines()

    def digests(kind, names, column_map):
        parts = ["SET SESSION group_concat_max_len = 1073741824;"]
        for table in names:
            expressions = []
            for column, data_type in column_map[table]:
                ref = f"`{column}`"
                value = f"IFNULL(HEX({ref}),'<N>')" if data_type in binary_types else f"IFNULL(CAST({ref} AS CHAR),'<N>')"
                expressions.append(value)
            inner = f"SELECT MD5(CONCAT_WS(CHAR(1),{','.join(expressions)})) h FROM `mall`.`{table}`"
            parts.append(f"SELECT '{table}', COUNT(*), COALESCE(MD5(GROUP_CONCAT(h ORDER BY h SEPARATOR ',')),'-') FROM ({inner}) x;")
        out = {}
        for line in mysql_query(kind, "\n".join(parts)).splitlines():
            table, count, fingerprint = line.split("\t")
            out[table] = (int(count), fingerprint)
        return out

    native_columns = columns("native")
    backup_columns = columns("backup")
    native_tables = tables("native")
    backup_tables = tables("backup")
    if native_tables != backup_tables or native_columns != backup_columns:
        raise RuntimeError("MySQL backup table or column structure mismatch")
    native_digests = digests("native", native_tables, native_columns)
    backup_digests = digests("backup", backup_tables, backup_columns)
    differences = {table: {"native": native_digests.get(table), "backup": backup_digests.get(table)}
                   for table in native_tables if native_digests.get(table) != backup_digests.get(table)}
    zero_row = [table for table in native_tables if native_digests[table][0] == 0]
    dash = [table for table in native_tables if native_digests[table][1] == "-"]
    if differences or zero_row != dash:
        raise RuntimeError(f"MySQL backup content mismatch: {differences}")
    return {"tables": len(native_tables), "same": len(native_tables),
            "rows": sum(value[0] for value in native_digests.values())}


def sync_mysql():
    native_env = os.environ.copy()
    native_env["MYSQL_PWD"] = native_root
    source_check = run(
        [MYSQL, "-h", "127.0.0.1", "-P", "3307", "-uroot", "-N", "-B", "mall", "-e",
         "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='mall'; SELECT COUNT(*) FROM information_schema.views WHERE table_schema='mall'; SELECT id,lock_stock FROM pms_sku_stock WHERE id IN (98,102) ORDER BY id;"],
        env=native_env, capture_output=True, text=True,
    ).stdout.strip().splitlines()
    dump = run(
        [MYSQLDUMP, "-h", "127.0.0.1", "-P", "3307", "-uroot", "--single-transaction", "--quick",
         "--routines", "--triggers", "--events", "--hex-blob", "--set-gtid-purged=OFF",
         "--default-character-set=utf8mb4", "--databases", "mall"],
        env=native_env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout
    run(["docker", "exec", "bk-mysql", "sh", "-c",
         'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -e "DROP DATABASE IF EXISTS mall; CREATE DATABASE mall CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"'],
        env=env, stdout=subprocess.DEVNULL)
    run(["docker", "exec", "-i", "bk-mysql", "sh", "-c",
         'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot --binary-mode --default-character-set=utf8mb4'],
        env=env, input=dump, stdout=subprocess.DEVNULL)
    check = run(["docker", "exec", "bk-mysql", "sh", "-c",
                 "MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B mall -e \"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='mall'; SELECT COUNT(*) FROM information_schema.views WHERE table_schema='mall'; SELECT id,lock_stock FROM pms_sku_stock WHERE id IN (98,102) ORDER BY id;\""],
                env=env, capture_output=True, text=True).stdout.strip().splitlines()
    if check != source_check:
        raise RuntimeError(f"MySQL backup verification mismatch: source={source_check} backup={check}")
    content = mysql_content_parity()
    return {"objects": int(check[0]), "views": int(check[1]), "stock_evidence": check[2:], "content": content}


def sync_redis():
    source = RedisClient(6379)
    target = RedisClient(6381)
    try:
        # R-P4-1 起本机原生 Redis 设了口令：口令只从环境变量/仓外密钥文件进，不写进本仓库。
        source_password = os.environ.get("MALL_REDIS_PASSWORD", "")
        if source_password:
            source.command("AUTH", source_password)
        source.command("SELECT", 10)
        target.command("SELECT", 10)
        target.command("FLUSHDB")
        cursor = 0
        keys = []
        while True:
            cursor, batch = source.command("SCAN", cursor, "COUNT", 1000)
            cursor = int(cursor)
            keys.extend(batch)
            if cursor == 0:
                break
        for key in sorted(keys):
            payload = source.command("DUMP", key)
            ttl = int(source.command("PTTL", key))
            target.command("RESTORE", key, ttl if ttl >= 0 else 0, payload, "REPLACE")
        if int(target.command("DBSIZE")) != len(keys):
            raise RuntimeError("Redis backup key count mismatch")
        for key in keys:
            if target.command("DUMP", key) != source.command("DUMP", key):
                raise RuntimeError("Redis backup DUMP mismatch")
        return {"keys": len(keys), "dump_match": True}
    finally:
        source.close()
        target.close()


def sync_mongo():
    archive = run(
        [str(MONGODUMP), "--uri=mongodb://127.0.0.1:27017", "--db=mall-port", "--archive", "--gzip"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout
    run(["docker", "exec", "-i", "bk-mongo", "mongorestore", "--archive", "--gzip", "--drop"],
        input=archive, stdout=subprocess.DEVNULL)
    script = 'const d=db.getSiblingDB("mall-port"); print(JSON.stringify({memberBrandAttention:d.memberBrandAttention.countDocuments({}),memberProductCollection:d.memberProductCollection.countDocuments({}),memberReadHistory:d.memberReadHistory.countDocuments({})}))'
    source_counts = json.loads(run([MONGOSH, "--quiet", "--eval", script],
                                   capture_output=True, text=True).stdout.strip())
    check = run(["docker", "exec", "bk-mongo", "mongosh", "--quiet", "--eval", script],
                capture_output=True, text=True).stdout.strip()
    counts = json.loads(check)
    if counts != source_counts:
        raise RuntimeError(f"MongoDB backup verification mismatch: source={source_counts} backup={counts}")
    return counts


def sync_minio():
    run(["docker", "exec", "-e", "MINIO_ROOT_USER", "-e", "MINIO_ROOT_PASSWORD", "bk-minio", "sh", "-c",
         'mc alias set native http://host.docker.internal:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null; mc alias set backup http://localhost:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null; mc mb --ignore-existing backup/mall; mc mirror --overwrite --remove native/mall backup/mall'],
        env=env, stdout=subprocess.DEVNULL)
    source_listing = run(["docker", "exec", "bk-minio", "mc", "ls", "--recursive", "--json", "native/mall"],
                         env=env, capture_output=True, text=True).stdout
    backup_listing = run(["docker", "exec", "bk-minio", "mc", "ls", "--recursive", "--json", "backup/mall"],
                         env=env, capture_output=True, text=True).stdout
    source_count = len([line for line in source_listing.splitlines() if line.strip()])
    count = len([line for line in backup_listing.splitlines() if line.strip()])
    if count != source_count:
        raise RuntimeError(f"MinIO backup object count mismatch: source={source_count} backup={count}")
    return {"objects": count}


def sync_rabbitmq():
    auth = (rabbit_credentials["default_user"], rabbit_credentials["default_password"])
    source_queues = requests.get("http://127.0.0.1:15672/api/queues/%2Fmall", auth=auth, timeout=30)
    source_exchanges = requests.get("http://127.0.0.1:15672/api/exchanges/%2Fmall", auth=auth, timeout=30)
    source_queues.raise_for_status()
    source_exchanges.raise_for_status()
    if sum(item.get("messages", 0) for item in source_queues.json()) != 0:
        raise RuntimeError("RabbitMQ source has in-flight messages; definitions-only backup refused")
    definitions = run([RABBITCTL, "export_definitions", "-"], stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout
    temp = TMP / f"rabbit-definitions-{int(time.time())}.json"
    temp.write_bytes(definitions)
    try:
        response = requests.delete("http://127.0.0.1:15674/api/vhosts/%2Fmall", auth=auth, timeout=30)
        if response.status_code not in (204, 404):
            response.raise_for_status()
        run(["docker", "cp", str(temp), "bk-rabbitmq:/tmp/definitions.json"], env=env, stdout=subprocess.DEVNULL)
        run(["docker", "exec", "bk-rabbitmq", "rabbitmqctl", "import_definitions", "/tmp/definitions.json"],
            env=env, stdout=subprocess.DEVNULL)
        run(["docker", "exec", "bk-rabbitmq", "rm", "-f", "/tmp/definitions.json"], env=env, stdout=subprocess.DEVNULL)
    finally:
        temp.unlink(missing_ok=True)
    queues = requests.get("http://127.0.0.1:15674/api/queues/%2Fmall", auth=auth, timeout=30)
    exchanges = requests.get("http://127.0.0.1:15674/api/exchanges/%2Fmall", auth=auth, timeout=30)
    queues.raise_for_status()
    exchanges.raise_for_status()
    if len(queues.json()) != len(source_queues.json()) or len(exchanges.json()) != len(source_exchanges.json()):
        raise RuntimeError(f"RabbitMQ backup topology count mismatch: source={len(source_queues.json())}/{len(source_exchanges.json())} backup={len(queues.json())}/{len(exchanges.json())}")
    return {"queues": len(queues.json()), "exchanges": len(exchanges.json()), "messages": 0}


def nacos_config_items(base):
    items = {}
    page = 1
    while True:
        response = requests.get(
            f"{base}/v3/admin/cs/config/list",
            params={"search": "accurate", "dataId": "", "groupName": "", "tenant": "",
                    "pageNo": page, "pageSize": 100},
            timeout=30,
        )
        response.raise_for_status()
        data = response.json().get("data", {})
        for item in data.get("pageItems", []):
            namespace = item.get("namespaceId") or ""
            tenant = "" if namespace == "public" else namespace
            key = (item["dataId"], item.get("groupName") or "DEFAULT_GROUP", tenant)
            items[key] = item.get("type") or ("json" if item["dataId"].endswith(".json") else "yaml")
        if page >= int(data.get("pagesAvailable") or 1):
            return items
        page += 1


def sync_nacos():
    source = "http://127.0.0.1:8848/nacos"
    target = "http://127.0.0.1:8849/nacos"
    source_items = nacos_config_items(source)
    count = 0
    for (data_id, group, tenant), config_type in source_items.items():
        params = {"dataId": data_id, "group": group, "tenant": tenant}
        current = requests.get(f"{source}/v1/cs/configs", params=params, timeout=30)
        if current.status_code == 404:
            requests.delete(f"{target}/v1/cs/configs", params=params, timeout=30).raise_for_status()
            continue
        current.raise_for_status()
        response = requests.post(
            f"{target}/v1/cs/configs",
            data={**params, "content": current.text, "type": config_type},
            timeout=30,
        )
        response.raise_for_status()
        for _ in range(10):
            check = requests.get(f"{target}/v1/cs/configs", params=params, timeout=30)
            if check.status_code == 200 and check.text == current.text:
                count += 1
                break
            time.sleep(1)
        else:
            raise RuntimeError(f"Nacos backup readback mismatch: {data_id}")
    return {"configs": count}


def es_repository_stamp():
    latest = (ES_SOURCE_REPO / "index.latest").read_bytes()
    files = sorted(
        (item.name, item.stat().st_size, item.stat().st_mtime_ns)
        for item in ES_SOURCE_REPO.iterdir()
        if item.is_file()
    )
    return latest, files


def wait_es_repository_quiet():
    deadline = time.time() + 60
    previous = es_repository_stamp()
    changed_at = time.time()
    while time.time() < deadline:
        time.sleep(0.5)
        current = es_repository_stamp()
        if current != previous:
            previous = current
            changed_at = time.time()
        elif time.time() - changed_at >= 5:
            return previous
    raise RuntimeError("Elasticsearch source repository did not become quiet")


def clear_es(base):
    streams = requests.get(f"{base}/_data_stream?expand_wildcards=all", timeout=30)
    streams.raise_for_status()
    stream_names = [item["name"] for item in streams.json().get("data_streams", [])]
    for name in stream_names:
        requests.delete(f"{base}/_data_stream/{urllib.parse.quote(name, safe='')}", timeout=30).raise_for_status()
    deadline = time.time() + 60
    while stream_names and time.time() < deadline:
        current = requests.get(f"{base}/_data_stream?expand_wildcards=all", timeout=30)
        current.raise_for_status()
        remaining = {item["name"] for item in current.json().get("data_streams", [])}
        if not remaining.intersection(stream_names):
            break
        time.sleep(1)
    else:
        if stream_names:
            raise RuntimeError("Elasticsearch data streams were not fully deleted")
    indices = requests.get(f"{base}/_cat/indices?expand_wildcards=all&format=json&h=index", timeout=30)
    indices.raise_for_status()
    for item in indices.json():
        name = item["index"]
        requests.delete(f"{base}/{urllib.parse.quote(name, safe='')}", timeout=30).raise_for_status()


def prepare_es_snapshot():
    source = "http://127.0.0.1:9200"
    repository = "native_cutover"
    snapshot = f"backup_{int(time.time())}"
    if requests.get(f"{source}/_snapshot/{repository}", timeout=30).status_code == 404:
        requests.put(f"{source}/_snapshot/{repository}", json={"type": "fs", "settings": {"location": "es-snapshots", "compress": True}}, timeout=30).raise_for_status()
    source_rows = requests.get(f"{source}/_cat/indices?expand_wildcards=all&format=json&h=index,docs.count", timeout=30)
    source_rows.raise_for_status()
    source_map = {row["index"]: int(row.get("docs.count") or 0) for row in source_rows.json()}
    response = requests.put(
        f"{source}/_snapshot/{repository}/{snapshot}?wait_for_completion=true",
        json={"indices": "*", "include_global_state": False, "compress": True},
        timeout=300,
    )
    response.raise_for_status()
    payload = response.json()
    info = payload["snapshot"] if "snapshot" in payload else payload["snapshots"][0]
    if info["state"] != "SUCCESS" or info["failures"]:
        raise RuntimeError(f"Elasticsearch source snapshot failed: {info}")
    target_dir = OUT / f"docker-es-snapshots-{snapshot}"
    for _ in range(3):
        before = wait_es_repository_quiet()
        if target_dir.exists():
            shutil.rmtree(target_dir)
        shutil.copytree(ES_SOURCE_REPO, target_dir, ignore=shutil.ignore_patterns("index.latest"))
        shutil.copy2(ES_SOURCE_REPO / "index.latest", target_dir / "index.latest")
        if es_repository_stamp() == before:
            break
    else:
        raise RuntimeError("Elasticsearch source repository changed during copy")
    generation = int.from_bytes((target_dir / "index.latest").read_bytes(), "big")
    if not (target_dir / f"index-{generation}").is_file():
        raise RuntimeError("Elasticsearch backup repository pointer is incomplete")
    requests.post(f"{source}/_snapshot/{repository}/_verify", timeout=120).raise_for_status()
    return {"snapshot": snapshot, "info": info, "source_map": source_map, "target_dir": target_dir}


def restore_es(prepared):
    target = "http://127.0.0.1:9201"
    snapshot = prepared["snapshot"]
    repository = f"native_cutover_{snapshot}"
    source_map = prepared["source_map"]
    info = prepared["info"]
    clear_es(target)
    requests.put(f"{target}/_snapshot/{repository}?verify=false", json={"type": "fs", "settings": {"location": "/snapshots", "compress": True}, "readonly": True}, timeout=30).raise_for_status()
    restored = requests.post(
        f"{target}/_snapshot/{repository}/{snapshot}/_restore?wait_for_completion=true",
        json={"indices": "*", "include_global_state": False, "include_aliases": True},
        timeout=300,
    )
    restored.raise_for_status()
    indices = requests.get(f"{target}/_cat/indices?expand_wildcards=all&format=json&h=index,docs.count", timeout=30)
    indices.raise_for_status()
    target_map = {row["index"]: int(row.get("docs.count") or 0) for row in indices.json()}
    if target_map != source_map:
        raise RuntimeError(f"Elasticsearch backup verification mismatch: source={source_map} target={target_map}")
    requests.delete(f"{target}/_snapshot/{repository}", timeout=30).raise_for_status()
    docs = sum(target_map.values())
    return {"snapshot": snapshot, "indices": len(target_map), "docs": docs, "shards": info["shards"], "snapshot_dir": prepared["target_dir"].name}


def run_es_backup():
    prepared = prepare_es_snapshot()
    env["MALL_BACKUP_ES_SNAPSHOT_DIR"] = prepared["target_dir"].as_posix()
    service_window("elasticsearch", "bk-es", lambda: restore_es(prepared), http="http://127.0.0.1:9201/_cluster/health")
    return manifest["services"]["elasticsearch"]


def main():
    preflight()
    service_window("mysql", "bk-mysql", sync_mysql)
    service_window("redis", "bk-redis", sync_redis)
    service_window("mongo", "bk-mongo", sync_mongo)
    service_window("minio", "bk-minio", sync_minio)
    service_window("rabbitmq", "bk-rabbitmq", sync_rabbitmq)
    service_window("nacos", "bk-nacos", sync_nacos)
    run_es_backup()
    manifest["finished_at"] = datetime.now().astimezone().isoformat()
    manifest["backup_containers_running"] = run(
        ["docker", "ps", "--filter", "name=bk-", "--format", "{{.Names}}"],
        capture_output=True,
        text=True,
    ).stdout.strip()
    if manifest["backup_containers_running"]:
        raise RuntimeError("backup containers still running after sync")
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f"docker-backup-{int(time.time())}.json"
    out.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"backup_manifest={out}")


if __name__ == "__main__":
    main()
