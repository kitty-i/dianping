package com.dp.utils;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.dp.dto.UserDTO;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static com.dp.utils.RedisConstants.LOGIN_USER_KEY;
import static com.dp.utils.RedisConstants.LOGIN_USER_TTL;

public class RefreshTokenInterceptor implements HandlerInterceptor {

    private final StringRedisTemplate stringRedisTemplate;

    /** 本地缓存有效期：这段时间内同一个 token 不再访问 Redis */
    private static final long LOCAL_CACHE_TTL_MS = 60_000L;
    /** 缓存条目上限，防止 token 泛滥撑爆内存 */
    private static final int LOCAL_CACHE_MAX_SIZE = 10_000;

    /** token → 用户，降低 HGETALL/EXPIRE 的访问频次（代价：登出后最多 60s 内仍可用） */
    private final Map<String, CacheEntry> localCache = new ConcurrentHashMap<>();

    private static class CacheEntry {
        private final UserDTO user;
        private final long expireAt;

        CacheEntry(UserDTO user, long expireAt) {
            this.user = user;
            this.expireAt = expireAt;
        }

        boolean valid() {
            return System.currentTimeMillis() < expireAt;
        }
    }

    public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // 1.取 token
        String token = request.getHeader("authorization");
        if (StrUtil.isBlank(token)) {
            // 没有 token 也放行，让后面的拦截器去决定要不要拦
            return true;
        }
        // 2.先查本地缓存，命中就直接放行（省掉 HGETALL + EXPIRE 两次往返）
        CacheEntry cached = localCache.get(token);
        if (cached != null) {
            if (cached.valid()) {
                UserHolder.saveUser(cached.user);
                return true;
            }
            localCache.remove(token);
        }
        // 3.本地没命中，再查 Redis
        String key = LOGIN_USER_KEY + token;
        Map<Object, Object> userMap = stringRedisTemplate.opsForHash().entries(key);
        if (userMap.isEmpty()) {
            // 查不到也放行（token 过期/伪造），后面自然会 401
            return true;
        }
        // 4.转 UserDTO 存进 ThreadLocal
        UserDTO userDTO = BeanUtil.fillBeanWithMap(userMap, new UserDTO(), false);
        UserHolder.saveUser(userDTO);
        // 5.续期：每次回源都重置为满时长
        stringRedisTemplate.expire(key, LOGIN_USER_TTL, TimeUnit.MINUTES);
        // 6.回填本地缓存
        if (localCache.size() >= LOCAL_CACHE_MAX_SIZE) {
            localCache.clear();
        }
        localCache.put(token, new CacheEntry(userDTO, System.currentTimeMillis() + LOCAL_CACHE_TTL_MS));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) throws Exception {
        // 清理 ThreadLocal，必须放在这个拦截器里
        UserHolder.removeUser();
    }
}
