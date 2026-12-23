local raw = redis.call('HGET', KEYS[1], 'workers_id')
local list = (raw and raw ~= '') and cjson.decode(raw) or {}
table.insert(list, ARGV[1])
redis.call('HSET', KEYS[1], 'workers_id', cjson.encode(list))
return #list
