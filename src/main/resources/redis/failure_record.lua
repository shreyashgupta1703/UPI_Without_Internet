-- Records one failed attempt; locks the key with exponential backoff once the threshold is reached.
-- KEYS[1] = failure counter   KEYS[2] = lock marker   KEYS[3] = lockout level
-- ARGV[1] = max failures   ARGV[2] = failure window ms   ARGV[3] = base lock ms
-- ARGV[4] = max lock ms    ARGV[5] = TTL of the level counter ms
-- Returns { lock_ms } if this call caused a lockout, otherwise { 0 }.
if redis.call('EXISTS', KEYS[2]) == 1 then
  return { 0 }                               -- already locked: failures do not extend the lock
end
local failures = redis.call('INCR', KEYS[1])
if failures == 1 then
  redis.call('PEXPIRE', KEYS[1], ARGV[2])
end
if redis.call('PTTL', KEYS[1]) < 0 then
  redis.call('PEXPIRE', KEYS[1], ARGV[2])    -- never leave a counter without an expiry
end
if failures >= tonumber(ARGV[1]) then
  local level = redis.call('INCR', KEYS[3])
  redis.call('PEXPIRE', KEYS[3], ARGV[5])
  local exponent = level - 1
  if exponent > 20 then exponent = 20 end
  local lock = tonumber(ARGV[3]) * (2 ^ exponent)
  if lock > tonumber(ARGV[4]) then lock = tonumber(ARGV[4]) end
  lock = math.floor(lock)
  redis.call('SET', KEYS[2], '1', 'PX', lock)
  redis.call('DEL', KEYS[1])
  return { lock }
end
return { 0 }
