-- 比较锁的值是否等于当前线程标识，相等才删除
if (redis.call('get', KEYS[1]) == ARGV[1]) then
    return redis.call('del', KEYS[1])
end
return 0
