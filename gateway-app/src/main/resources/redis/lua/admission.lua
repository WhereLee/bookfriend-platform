-- Single-round-trip admission check: RPM minute window + in-flight concurrency + TPM reserve.
-- KEYS[1]=rpm minute key, KEYS[2]=inflight key, KEYS[3]=tpm minute key
-- ARGV[1]=rpmLimit, ARGV[2]=concurrencyLimit, ARGV[3]=tpmLimit, ARGV[4]=tpmReserve,
-- ARGV[5]=windowTtlSec, ARGV[6]=inflightTtlSec, ARGV[7]=retryAfterSec
local rpm = tonumber(redis.call('GET', KEYS[1]) or '0')
if rpm + 1 > tonumber(ARGV[1]) then
  return 'RPM|' .. ARGV[7]
end
local inflight = tonumber(redis.call('GET', KEYS[2]) or '0')
if inflight + 1 > tonumber(ARGV[2]) then
  return 'CONCURRENCY|' .. ARGV[7]
end
local tpm = tonumber(redis.call('GET', KEYS[3]) or '0')
if tpm + tonumber(ARGV[4]) > tonumber(ARGV[3]) then
  return 'TPM|' .. ARGV[7]
end
redis.call('INCR', KEYS[1])
redis.call('EXPIRE', KEYS[1], ARGV[5])
redis.call('INCR', KEYS[2])
redis.call('EXPIRE', KEYS[2], ARGV[6])
redis.call('INCRBY', KEYS[3], ARGV[4])
redis.call('EXPIRE', KEYS[3], ARGV[5])
return 'OK|' .. tostring(inflight + 1)
