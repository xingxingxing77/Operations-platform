-- 秒杀活动额度的唯一写入口：入口扣减、超时取消回补、DB 回滚补偿、读侧钳位共用同一把 CAS。
-- 不变式：任何一次写入之后，Redis 余量必定落在 [0, 场次量] 之内。
-- 不变式 2（批347）：bought Hash 在写值处一律用同一个 ttl 续期 —— 与 stock 键同生同死，不得成为永久键。
-- KEYS[1]=stock KEYS[2]=pass KEYS[3]=bought（非扣减方向只碰 KEYS[1]，带 boughtUndo 时才碰 KEYS[3]）
-- ARGV[1]=delta（<0 扣减 / >0 回补 / 0 只钳位） ARGV[2]=cap 场次量 ARGV[3]=memberId ARGV[4]=limit
-- ARGV[5]=ttlSeconds ARGV[6]=boughtUndo（回补方向要不要同时退还限购件数，0 表示不退）
-- 返回：1 扣减成功；>=0 回补或钳位之后的余量；
--       -1 库存不足或未预热；-2 通行证缺失或已被消费；-3 超限购；-4 键不存在（非扣减方向）；-5 参数或值非法
local delta = tonumber(ARGV[1])
local cap = tonumber(ARGV[2])
local ttl = math.floor(tonumber(ARGV[5]) or -1)
local boughtUndo = tonumber(ARGV[6]) or 0
if (not delta) or (not cap) or (ttl < 0) or (cap < 0) or (boughtUndo < 0) then return -5 end

-- 扣减方向的判定顺序保持原样：通行证 → 库存 → 限购 → 才写。
-- 先扣库存再判限购会在异常路径漏库存；通行证先判才能让「同会员并发第二单」稳定报 -2。
if delta < 0 and redis.call('EXISTS', KEYS[2]) == 0 then return -2 end

local raw = redis.call('GET', KEYS[1])
if not raw then
  if delta < 0 then return -1 end
  return -4
end
local cur = tonumber(raw)
-- 脏值（被外部写坏、或不同序列化的历史遗留）不参与任何算术：扣减方向按「不足」处理，回补方向明确报非法，
-- 两个方向都把键留给 ensureStock/reconcile 按 DB 差值重建，绝不裸加裸减。
if (not cur) or (cur < 0) then
  if delta < 0 then return -1 end
  return -5
end
-- 🔴 这一行就是「没人看守的活动额度」的看守：外部把余量写成多大，都只承认到场次量。
local clamped = cur
if clamped > cap then clamped = cap end

if delta == 0 then
  -- 值合法且还带 TTL：一次纯读，既不写也不顺手把 TTL 往前推。
  -- 值合法但 TTL 没了（外部裸 SET 过）也要补写一次 —— 没有 TTL 的额度键会在场次结束后一直充当场次量。
  if clamped == cur and redis.call('TTL', KEYS[1]) > 0 then return clamped end
  redis.call('SET', KEYS[1], tostring(clamped), 'EX', ttl)
  return clamped
end

if delta > 0 then
  local after = clamped + delta
  if after > cap then after = cap end
  redis.call('SET', KEYS[1], tostring(after), 'EX', ttl)
  if boughtUndo > 0 then
    -- DB 回滚补偿与超时取消（T-19 甲档起退还，开关 seckill.return-quota-on-timeout-cancel 默认开）
    -- 都在同一次原子写里退还限购件数。
    -- 退还件数不超过 Hash 里已有的计数，避免补偿重投把计数写成负数。
    local bought = tonumber(redis.call('HGET', KEYS[3], ARGV[3]) or '0') or 0
    local undo = boughtUndo
    if undo > bought then undo = bought end
    if undo > 0 then
      redis.call('HINCRBY', KEYS[3], ARGV[3], -undo)
      redis.call('EXPIRE', KEYS[3], ttl)
    end
  end
  return after
end

local want = -delta
if clamped < want then return -1 end
local bought = tonumber(redis.call('HGET', KEYS[3], ARGV[3]) or '0') or 0
local limit = tonumber(ARGV[4]) or 0
if bought + want > limit then return -3 end
redis.call('GETDEL', KEYS[2])
redis.call('SET', KEYS[1], tostring(clamped - want), 'EX', ttl)
redis.call('HINCRBY', KEYS[3], ARGV[3], want)
-- 批347：没有这行，bought 就是一个只增不消的永久键（每条抢购记录永远留在 Redis 里）
redis.call('EXPIRE', KEYS[3], ttl)
return 1
