-- KEYS[1] = lock marker. Returns { remaining_lock_ms } (0 if not locked).
local ttl = redis.call('PTTL', KEYS[1])
if ttl < 0 then return { 0 } end
return { ttl }
