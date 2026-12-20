package com.demo.upimesh.ratelimit;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Loads the Lua scripts from src/main/resources/redis. */
final class RedisScripts {

    static final String RATE_LIMIT = load("rate_limit.lua");
    static final String FAILURE_RECORD = load("failure_record.lua");
    static final String FAILURE_RETRY_AFTER = load("failure_retry_after.lua");
    static final String FAILURE_CLEAR = load("failure_clear.lua");

    private RedisScripts() {}

    private static String load(String name) {
        try (InputStream in = RedisScripts.class.getResourceAsStream("/redis/" + name)) {
            if (in == null) throw new IllegalStateException("Missing classpath resource /redis/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
