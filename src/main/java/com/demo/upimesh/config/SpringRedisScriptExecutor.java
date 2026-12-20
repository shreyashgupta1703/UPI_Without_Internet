package com.demo.upimesh.config;

import com.demo.upimesh.ratelimit.RedisScriptExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the limiter Lua scripts through Spring Data Redis (Lettuce). Spring caches the script SHA and uses
 * EVALSHA. Redis errors and timeouts surface as RuntimeExceptions (RedisConnectionFailureException,
 * QueryTimeoutException), which is exactly what the Resilient* wrappers expect.
 */
public class SpringRedisScriptExecutor implements RedisScriptExecutor {

    private final StringRedisTemplate template;
    private final Map<String, DefaultRedisScript<List>> scripts = new ConcurrentHashMap<>();

    public SpringRedisScriptExecutor(StringRedisTemplate template) {
        this.template = template;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Long> eval(String script, List<String> keys, List<String> args) {
        DefaultRedisScript<List> s = scripts.computeIfAbsent(script, text -> new DefaultRedisScript<>(text, List.class));
        List<Long> result = (List<Long>) template.execute(s, keys, args.toArray());
        if (result == null) throw new IllegalStateException("Redis returned no result for a rate-limit script");
        return result;
    }
}
