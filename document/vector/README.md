# L1e 日志采集（Vector → Elasticsearch）

> 状态：**2026-10-25 已真机部署**（commit `d9e78426`；容器 `cm-vector` + `cm-es`，部署/回滚命令在
> `docs/operations/runbook.md` §13/§14）。2026-10-25 晚现读：索引 `ops-logs-2026.10.25` 1710 条
> （portal 1365 / admin 189 / gateway 155 / pipeline-probe 1）。采样率、容量、保留期实测仍未做。

## 数据路径（单一路径冻结）

```
Java 服务 logback（logstash-logback-encoder）
  └─ TCP 4560（LOG_STASH_DEBUG，root 全级别）
       └─ Vector socket source（JSON 解码）
            └─ Vector remap（二次脱敏 + body_redacted）
                 └─ Elasticsearch ops-logs-YYYY.MM.DD
                      └─ admin 只读查询（L1e 读口，后续接线）
```

- **只接 4560**：4561/4562/4563 是 ERROR / 业务 / 访问记录的分流口，内容是 4560 的子集
  （或经 logger 再分发的重复项）。部署时若 Vector 只监听 4560，应把这三个 appender 的
  `appender-ref` 摘掉或指到各自的 consumer，避免“无人接收的 TCP 重试”。
- **日志字段**：`@timestamp / project / environment / level / service / pid / thread / class /
  trace_id / span_id / event_name / order_id / correlation_id / run_id / message_id /
  delivery_attempt_id / error_code / body_redacted / stack_trace`。其中 `trace_id/span_id`
  由 micrometer-tracing 的 Slf4j MDC 监听自动写入（2026-10-25 真机读数：1710 条中 portal 1227 /
  admin 54 条非空；gateway 是 reactive 线程，MDC 不达，见「未做」）；`order_id` 等业务身份键由
  业务代码经 `mall-common` 的 `OpsLogMdc` 在埋点处写入 —— 已铺：admin 观测读口
  （`OpsLogMdcInterceptor`，路径/查询参数里的 order_id/run_id）与 portal 取消订单消息收发两端；
  其余路径见「未做」。
- **脱敏**：代码侧 `WebLogSanitizer` 是主路径；Vector remap 是第二层（token/password/手机号/邮箱），
  `body_redacted` 才是进索引的正文，原始 `message` 在 transform 里删除。
- **保留**：`ops-logs-14d` ILM，14 天后删除；普通 INFO 采样、关键错误全量由 logback 级别与
  部署侧 logstash 配置决定，本目录不承诺采样率。

## 部署（未执行）

> ES 未开安全认证时，删掉 `vector.toml` 里的 `auth.strategy/auth.user/auth.password` 三行
> （Vector 对空 basic 凭据会报错）；开了认证则用只写 `ops-logs-*` 的采集账号。

```bash
# 1) 校验配置（必须用与部署同版本的 Vector）
vector validate --no-environment /etc/vector/vector.toml

# 2) 建 ILM 策略与索引模板（ES 账号只需 manage_index_templates + manage_ilm）
curl -u "$ES_USER:$ES_PASSWORD" -XPUT "$ES_ENDPOINT/_ilm/policy/ops-logs-14d" \
  -H 'Content-Type: application/json' --data-binary @ops-logs-ilm-policy.json
curl -u "$ES_USER:$ES_PASSWORD" -XPUT "$ES_ENDPOINT/_index_template/ops-logs" \
  -H 'Content-Type: application/json' --data-binary @ops-logs-index-template.json

# 3) 起 Vector（systemd 单元示例见 runbook §14）
ES_ENDPOINT=http://127.0.0.1:9200 ES_USER=ops_log_writer ES_PASSWORD=... \
  vector --config /etc/vector/vector.toml
```

## 回滚

1. 停 Vector（`systemctl stop vector`）。
2. 服务侧把 `logstash.enableInnerLog` 置回 `false`（或摘掉 4560 的 appender-ref），
   日志继续落本地滚动文件，不影响业务。
3. 索引不立即删除：保留期到点由 ILM 清理；如需立即回收，按日期删 `ops-logs-*` 前先确认
   没有审计/故障证据引用。

## 未做

- 采样率、容量与保留期未实测（ILM 14 天已建；磁盘缓冲 1 GiB 的容量账未按部署机测算）。
- 业务身份键 MDC 注入已铺（2026-10-25/26 两批）：admin 观测与诊断读口（order_id/run_id）、
  portal 取消单收发两端/支付入账/下单落库后/直接取消；mall-ai 侧经 `app/log_shipping.py`
  直发同一条 4560（`mall.ai.log-ship.*` 四键缺省关，启用需在 Nacos 配 host）。
  **仍未铺**：portal 秒杀链路；gateway 的 trace_id 在 reactive 线程上 MDC 不达。
- 4561/4562/4563 分流口未摘（无人接收的 TCP 重试；部署侧处理，见上「只接 4560」）。
- 🔴 **2026-10-26 真机第四个部署缺陷（已修）**：`api_version` 缺省 auto 时，0.44 启动版本探测
  在「ES 晚于 Vector 起来」一次失败后，sink 只成功冲刷一批即停摆——磁盘缓冲持续增长、
  无错误日志（internal 日志限流压掉），裸探针也要 ~30s 才落一批。显式 `api_version = "v8"`
  跳过逐次探测后恢复正常（实测积压 317 条秒级冲清、事件秒级入库）；升级 ES 大版本时该行要跟着改。
