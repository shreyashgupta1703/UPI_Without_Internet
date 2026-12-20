-- Fixed-window rate limiter, atomic on the Redis server.
-- KEYS[1] = counter key      ARGV[1] = window length in milliseconds
-- Returns { count_in_window, ttl_ms_remaining }
local count = redis.call('INCR', KEYS[1])
if count == 1 then
  redis.call('PEXPIRE', KEYS[1], ARGV[1])
end
local ttl = redis.call('PTTL', KEYS[1])
if ttl < 0 then
  -- Safety net: a counter must NEVER exist without an expiry (it would grow forever and block a client forever).
  redis.call('PEXPIRE', KEYS[1], ARGV[1])
  ttl = tonumber(ARGV[1])
end
return { count, ttl }
