-- Releases one in-flight slot and reconciles the TPM reservation against actual tokens.
-- KEYS[1]=inflight key, KEYS[2]=tpm minute key
-- ARGV[1]=reservedTokens, ARGV[2]=actualTokens (negative sentinel means full release)
local current = tonumber(redis.call('GET', KEYS[1]) or '0')
if current > 0 then
  redis.call('DECR', KEYS[1])
end
local reserved = tonumber(ARGV[1])
local actual = tonumber(ARGV[2])
local delta = 0
if actual < 0 then
  delta = -reserved
else
  delta = actual - reserved
end
if delta ~= 0 and redis.call('EXISTS', KEYS[2]) == 1 then
  local updated = redis.call('INCRBY', KEYS[2], delta)
  if updated < 0 then
    redis.call('SET', KEYS[2], '0')
  end
end
return 'OK'
