-- ArgusGate token bucket, version 1.
-- KEYS[1] bucket key
-- ARGV[1] capacity, ARGV[2] refill tokens, ARGV[3] refill period milliseconds
--
-- State is a hash containing fractional tokens, the last update timestamp, and the policy
-- values used to detect a hot update. Redis server time is the only clock used here.

local key = KEYS[1]
local capacity = tonumber(ARGV[1])
local refill_tokens = tonumber(ARGV[2])
local refill_period_ms = tonumber(ARGV[3])

local redis_time = redis.call('TIME')
local now_sec = tonumber(redis_time[1])
local now_ms = now_sec * 1000 + math.floor(tonumber(redis_time[2]) / 1000)

local state = redis.call('HMGET', key, 'tokens', 'ts', 'capacity', 'refill_tokens', 'refill_period_ms')
local tokens = tonumber(state[1])
local updated_at = tonumber(state[2])
local stored_capacity = tonumber(state[3])
local stored_refill_tokens = tonumber(state[4])
local stored_refill_period_ms = tonumber(state[5])

if tokens == nil or updated_at == nil then
    tokens = capacity
    updated_at = now_ms
elseif stored_capacity ~= capacity
        or stored_refill_tokens ~= refill_tokens
        or stored_refill_period_ms ~= refill_period_ms then
    -- A policy change starts a new interval and never applies the new rate to old elapsed time.
    if tokens > capacity then
        tokens = capacity
    end
    updated_at = now_ms
else
    local elapsed = now_ms - updated_at
    if elapsed < 0 then
        elapsed = 0
    end
    tokens = math.min(capacity, tokens + elapsed * refill_tokens / refill_period_ms)
    updated_at = now_ms
end

local allowed = 0
local retry_after_ms = 0
if tokens >= 1 then
    tokens = tokens - 1
    allowed = 1
else
    retry_after_ms = math.ceil((1 - tokens) * refill_period_ms / refill_tokens)
end

local remaining = math.floor(tokens)
if remaining < 0 then
    remaining = 0
end

local seconds_to_full = 0
if tokens < capacity then
    seconds_to_full = math.ceil((capacity - tokens) * refill_period_ms / refill_tokens / 1000)
end
local reset_sec = now_sec + seconds_to_full

-- A full refill from empty plus one period and one minute of slack is a safe idle TTL.
local ttl_ms = math.ceil(capacity * refill_period_ms / refill_tokens) + refill_period_ms + 60000
if ttl_ms < 60000 then
    ttl_ms = 60000
end

redis.call('HSET', key,
    'tokens', tostring(tokens),
    'ts', tostring(updated_at),
    'capacity', tostring(capacity),
    'refill_tokens', tostring(refill_tokens),
    'refill_period_ms', tostring(refill_period_ms))
redis.call('PEXPIRE', key, ttl_ms)

return {allowed, remaining, retry_after_ms, reset_sec}
