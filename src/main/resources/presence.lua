-- Use Redis time so nodes agree on the lifetime of each device, even after a node crash.
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
if ARGV[1] == 'renew' then
    redis.call('ZADD', KEYS[1], now + 90000, ARGV[2])
    redis.call('PEXPIRE', KEYS[1], 90000)
elseif ARGV[1] == 'remove' then
    redis.call('ZREM', KEYS[1], ARGV[2])
end
return redis.call('ZCARD', KEYS[1])
