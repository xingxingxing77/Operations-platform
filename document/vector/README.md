# L1e 日志采集（Vector → Elasticsearch）

> 状态：**配置与模板已写，未部署、未执行**。本目录不是运行中的产物；部署前必须按
> `docs/operations/runbook.md` §14 做容量/保留期确认，并用 `vector validate` 校验后再启动。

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
  由 Brave 写入 MDC；`order_id` 等业务字段需业务代码在埋点处写 MDC（当前只保证格式，未全链路注入）。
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

- 真实 Vector/ES 部署与 `vector validate` 未跑（本机 Docker/中间件未起）。
- 日志查询读口（admin `/ops/observability/logs`）与前端日志层未接线；
  本目录只交采集侧配置。
- `order_id` 等业务字段的 MDC 注入尚未全链路铺开；当前只在格式与索引模板里冻结字段名。
