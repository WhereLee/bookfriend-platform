-- Fixed-window limiter for credential endpoints.
-- KEYS[1]=window key; ARGV[1]=limit, ARGV[2]=windowSeconds
local current = redis.call('INCR', KEYS[1])
if current == 1 then
  redis.call('EXPIRE', KEYS[1], ARGV[2])
end
if current > tonumber(ARGV[1]) then
  local ttl = redis.call('TTL', KEYS[1])
  if ttl == nil or ttl < 0 then
    ttl = tonumber(ARGV[2])
  end
  return 'LIMITED|' .. tostring(ttl)
end
return 'OK'
