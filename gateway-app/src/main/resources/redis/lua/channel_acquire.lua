-- KEYS[1]=channel in-flight key; ARGV[1]=maxConcurrency, ARGV[2]=ttlSec
local current = tonumber(redis.call('GET', KEYS[1]) or '0')
if current + 1 > tonumber(ARGV[1]) then
  return 'LIMITED'
end
redis.call('INCR', KEYS[1])
redis.call('EXPIRE', KEYS[1], ARGV[2])
return 'OK'
