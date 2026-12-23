local raw = redis.call('HGET', KEYS[1], 'workers_id')
if not raw or raw == '' then return 0 end

local result = {}
for _, id in ipairs(cjson.decode(raw)) do
    if id ~= ARGV[1] then table.insert(result, id) end
end

-- cjson은 빈 테이블을 '{}'로 인코딩하므로 빈 목록은 '[]'로 직접 저장
if #result == 0 then
    redis.call('HSET', KEYS[1], 'workers_id', '[]')
else
    redis.call('HSET', KEYS[1], 'workers_id', cjson.encode(result))
end
return #result
