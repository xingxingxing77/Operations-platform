-- KEYS[1]=stock ARGV[1]=expected('' 表示不比) ARGV[2]=value ARGV[3]=ttlSeconds
-- 返回写入后的值；期望值不匹配返回 -1
local cur = redis.call('GET', KEYS[1])
if ARGV[1] ~= '' and (not cur or cur ~= ARGV[1]) then return -1 end
redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
return tonumber(ARGV[2])
