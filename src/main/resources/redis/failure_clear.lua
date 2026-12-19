-- KEYS = failure counter, lock marker, lockout level. Clears everything after a success.
redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
return { 1 }
