package com.demo.upimesh.ratelimit;

import java.util.List;

/**
 * The only thing the Redis-backed limiters need from Redis: run a Lua script atomically and get back a list
 * of integers. Keeping this tiny interface means the limiter logic is independent of the Redis client
 * library (Lettuce in production, a plain socket client in the contract tests).
 *
 * Implementations MUST throw a RuntimeException when Redis cannot be reached or times out, so that the
 * resilient wrappers can fall back to local limiting.
 */
public interface RedisScriptExecutor {
    List<Long> eval(String script, List<String> keys, List<String> args);
}
