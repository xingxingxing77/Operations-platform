-- KEYS[1]=stock KEYS[2]=pass KEYS[3]=bought
-- ARGV[1]=count ARGV[2]=memberId ARGV[3]=limit
-- 返回：1 成功；-1 库存不足或未预热；-2 通行证缺失或已被消费；-3 超限购
if redis.call('EXISTS', KEYS[2]) == 0 then return -2 end
local count = tonumber(ARGV[1])
local limit = tonumber(ARGV[3])
local stock = tonumber(redis.call('GET', KEYS[1]) or '-1')
-- 脏值（被外部写坏、或不同序列化的历史遗留）以前会让下面的比较报 "attempt to compare nil" 并抛回业务侧 500
if (not stock) or (not count) or (not limit) then return -1 end
if stock < count then return -1 end
local bought = tonumber(redis.call('HGET', KEYS[3], ARGV[2]) or '0') or 0
if bought + count > limit then return -3 end
redis.call('GETDEL', KEYS[2])
redis.call('DECRBY', KEYS[1], count)
redis.call('HINCRBY', KEYS[3], ARGV[2], count)
return 1
