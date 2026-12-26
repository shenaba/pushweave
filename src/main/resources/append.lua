-- The shared body has its own TTL. Only remove legacy hash entries, never renew their TTL.
local index, bodies, unread, pending = unpack(KEYS)
local id, timestamp, cutoff, limit, ttl, trackRead, replay = unpack(ARGV)
redis.call('ZADD', index, timestamp, id)
if trackRead == '1' then redis.call('SADD', unread, id) end
if replay == '1' then redis.call('SADD', pending, id) end

local function evict(ids)
    for _, old in ipairs(ids) do
        redis.call('ZREM', index, old)
        redis.call('HDEL', bodies, old)
        redis.call('SREM', unread, old)
        redis.call('SREM', pending, old)
    end
end
evict(redis.call('ZRANGEBYSCORE', index, '-inf', '(' .. cutoff))
evict(redis.call('ZRANGE', index, 0, -tonumber(limit) - 1))
for _, key in ipairs({index, unread, pending}) do
    redis.call('PEXPIRE', key, ttl)
end
return 1
