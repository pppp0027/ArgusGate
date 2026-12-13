local execute = assert(loadfile('gateway-core/src/main/resources/llm/token-quota-v1.lua'))
local hash, scores, ttl = {}, {}, {}
KEYS = {'window', 'expiry'}
redis = {}

function redis.call(command, key, ...)
    local args = {...}
    local field = args[1]
    if command == 'HMGET' then
        local result = {}
        for index, name in ipairs(args) do result[index] = hash[name] or false end
        return result
    elseif command == 'HGET' then
        return hash[field]
    elseif command == 'HSET' then
        for index = 1, #args, 2 do hash[args[index]] = args[index + 1] end
    elseif command == 'HEXISTS' then
        return hash[field] and 1 or 0
    elseif command == 'HDEL' then
        hash[field] = nil
    elseif command == 'HINCRBY' then
        hash[field] = tostring(tonumber(hash[field] or '0') + tonumber(args[2]))
    elseif command == 'ZADD' then
        scores[args[2]] = tonumber(field)
    elseif command == 'ZSCORE' then
        return scores[field] and tostring(scores[field])
    elseif command == 'ZREM' then
        scores[field] = nil
    elseif command == 'ZRANGEBYSCORE' then
        assert(field == '-inf' and args[3] == 'LIMIT' and args[4] == 0 and args[5] == 64)
        local result = {}
        for member, score in pairs(scores) do
            if score <= tonumber(args[2]) and #result < args[5] then table.insert(result, member) end
        end
        return result
    elseif command == 'PEXPIREAT' then
        ttl[key] = field
    else
        error(command)
    end
end

local function reserve(id, amount, limit, now)
    ARGV = {'reserve', tostring(now), tostring(id), tostring(amount), tostring(limit),
            '86400000', tostring(now + 60000), '90060000'}
    return execute()[1]
end

local function finish(id, amount, now)
    ARGV = {'finish', tostring(now), tostring(id), tostring(amount)}
    assert(execute()[1] == 1)
    assert(tonumber(hash.reserved) >= 0)
end

assert(reserve('first', 60, 100, 0) == 1)
assert(reserve('second', 40, 100, 0) == 1)
assert(reserve('third', 1, 100, 0) == 0)
assert(ttl.window == '90060000' and ttl.expiry == ttl.window)
finish('first', 20, 1)
finish('first', 20, 2)
finish('first', 0, 3)
assert(hash.used == '20' and hash.reserved == '40')
assert(reserve('lowered', 1, 50, 4) == 0)
finish('second', 0, 5)
finish('second', 70, 5)
assert(hash.used == '20' and hash.reserved == '0')
assert(reserve('lowered', 30, 50, 6) == 1)
finish('lowered', 100, 7)
assert(hash.used == '120' and reserve('over', 1, 50, 8) == 0)
for index = 1, 100 do assert(reserve(index, 1, 220, 10) == 1) end
finish(100, 5, 60010)
assert(hash.used == '120' and tonumber(hash.reserved) <= 36 and tonumber(hash.reserved) >= 35)
assert(reserve('reclaimed', 100, 220, 60011) == 1)
finish(1, 10, 60012)
assert(hash.used == '120' and hash.reserved == '100')
finish('reclaimed', 0, 60012)
assert(reserve('large', 1, 220, 86399999) == 1)
assert(reserve('larger', 1, 220, 86399999) == 1)
finish('large', '9223372036854775807', 86400001)
finish('larger', '9223372036854775807', 86400002)
assert(hash.used == '18446744073709551734' and hash.reserved == '0')
print('Token quota Lua contract passed')
