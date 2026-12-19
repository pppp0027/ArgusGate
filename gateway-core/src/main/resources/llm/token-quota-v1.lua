-- KEYS: UTC window hash and same-slot expiration index (ZSET).
-- ARGV: operation, nowMillis, [reservationId, tokens, [limit, windowEnd, expiresAt, retainUntil | costMicrounits]].
-- A pending hash field r:<id> stores tokens:createdAt. Its ZSET score is expiresAt.
-- Removing the field consumes the right to settle or release it. No terminal history is needed.
local window, expiry = KEYS[1], KEYS[2]
local op, now, id = ARGV[1], tonumber(ARGV[2]), ARGV[3]
local state = redis.call('HMGET', window, 'used', 'reserved', 'windowEnd', 'limit', 'cost')
local used, reservedText = state[1] or '0', state[2] or '0'
local reserved, cost = tonumber(reservedText), state[5] or '0'

-- Read-only snapshot: must not mutate or clean up pending reservations.
if op == 'read' then
    if state[1] or state[4] then
        return {'1', used, reservedText, state[4] or '0', state[3] or '0', cost}
    end
    return {'0', '0', '0', '0', '0', '0'}
end

-- Admission is bounded by 2^53-1. Actual usage can exceed that and even overflow
-- HINCRBY when several in-flight requests settle. Keep the sum exact in decimal.
local function addUsage(a, b)
    local i, j, carry, sum = #a, #b, 0, ''
    while i > 0 or j > 0 or carry > 0 do
        local n = carry
        if i > 0 then n = n + string.byte(a, i) - 48 end
        if j > 0 then n = n + string.byte(b, j) - 48 end
        carry = math.floor(n / 10)
        sum = string.char(48 + n % 10) .. sum
        i, j = i - 1, j - 1
    end
    return sum
end

local function consume(member)
    local field = 'r:' .. member
    local record = redis.call('HGET', window, field)
    local held = tonumber(string.match(record, '^(%d+):'))
    assert(held > 0 and reserved >= held, 'invalid quota reservation')
    reserved = reserved - held
    redis.call('HINCRBY', window, 'reserved', '-' .. string.match(record, '^(%d+):'))
    redis.call('HDEL', window, field)
    redis.call('ZREM', expiry, member)
end

-- A backlog beyond this batch conservatively occupies quota until later calls.
local expired = redis.call('ZRANGEBYSCORE', expiry, '-inf', ARGV[2], 'LIMIT', 0, 64)
for _, member in ipairs(expired) do consume(member) end

if op == 'finish' then
    local deadline = redis.call('ZSCORE', expiry, id)
    local costDelta = ARGV[5] or '0'
    if deadline then
        -- The target can be expired even when it did not fit in the cleanup batch.
        consume(id)
        if tonumber(deadline) > now then
            if ARGV[4] ~= '0' then
                redis.call('HSET', window, 'used', addUsage(used, ARGV[4]))
            end
            if costDelta ~= '0' then
                redis.call('HSET', window, 'cost', addUsage(cost, costDelta))
            end
        end
    else
        assert(redis.call('HEXISTS', window, 'r:' .. id) == 0, 'missing quota expiry')
    end
    return {1}
end

local requested, limit = tonumber(ARGV[4]), tonumber(ARGV[5])
local windowEnd, expiresAt, retainUntil = tonumber(ARGV[6]), tonumber(ARGV[7]), tonumber(ARGV[8])
assert(op == 'reserve' and requested > 0 and limit > 0 and limit <= 9007199254740991, 'invalid quota')
assert(now >= windowEnd - 86400000 and now < windowEnd and expiresAt > now and expiresAt <= retainUntil,
       'invalid quota window')
assert(not state[3] or state[3] == ARGV[6], 'quota window mismatch')
local remaining = math.max(0, limit - tonumber(used) - reserved)
if requested > remaining then return {0, remaining} end
assert(redis.call('HEXISTS', window, 'r:' .. id) == 0, 'duplicate quota reservation')
redis.call('HSET', window, 'limit', ARGV[5], 'windowEnd', ARGV[6], 'used', used,
           'r:' .. id, ARGV[4] .. ':' .. ARGV[2])
redis.call('HINCRBY', window, 'reserved', ARGV[4])
redis.call('ZADD', expiry, ARGV[7], id)
redis.call('PEXPIREAT', window, ARGV[8])
redis.call('PEXPIREAT', expiry, ARGV[8])
return {1, remaining - requested}
