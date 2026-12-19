package com.demo.upimesh.support;

import com.demo.upimesh.ratelimit.RedisScriptExecutor;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal RESP (Redis protocol) client used ONLY by tests, so the real Redis-backed limiter classes and
 * Lua scripts can be exercised against a real Redis server without any client library. One connection,
 * synchronised: create one instance per simulated application instance / thread.
 */
public final class RespRedisScriptExecutor implements RedisScriptExecutor, AutoCloseable {

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    public RespRedisScriptExecutor(String host, int port, String password) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 2000);
        socket.setSoTimeout(5000);
        in = new BufferedInputStream(socket.getInputStream());
        out = new BufferedOutputStream(socket.getOutputStream());
        if (password != null && !password.isBlank()) command("AUTH", password);
    }

    @Override
    public synchronized List<Long> eval(String script, List<String> keys, List<String> args) {
        List<String> cmd = new ArrayList<>(List.of("EVAL", script, String.valueOf(keys.size())));
        cmd.addAll(keys);
        cmd.addAll(args);
        Object reply = command(cmd.toArray(new String[0]));
        List<Long> out = new ArrayList<>();
        if (reply instanceof List<?> l) for (Object o : l) out.add((Long) o);
        else if (reply instanceof Long n) out.add(n);
        return out;
    }

    /** Raw command, used by tests to inspect Redis state (TTL, EXISTS, DBSIZE...). */
    public synchronized Object command(String... parts) {
        try {
            out.write(("*" + parts.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            for (String p : parts) {
                byte[] b = p.getBytes(StandardCharsets.UTF_8);
                out.write(("$" + b.length + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(b);
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            return readReply();
        } catch (IOException e) {
            throw new IllegalStateException("redis i/o failure", e);
        }
    }

    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r') { in.read(); break; }
            sb.append((char) c);
        }
        return sb.toString();
    }

    private Object readReply() throws IOException {
        String line = readLine();
        char type = line.charAt(0);
        String rest = line.substring(1);
        switch (type) {
            case '+': return rest;
            case '-': throw new IllegalStateException("redis error: " + rest);
            case ':': return Long.parseLong(rest);
            case '$': {
                int len = Integer.parseInt(rest);
                if (len < 0) return null;
                byte[] b = in.readNBytes(len);
                in.read(); in.read();
                return new String(b, StandardCharsets.UTF_8);
            }
            case '*': {
                int n = Integer.parseInt(rest);
                List<Object> l = new ArrayList<>();
                for (int i = 0; i < n; i++) l.add(readReply());
                return l;
            }
            default: throw new IllegalStateException("unexpected RESP reply: " + line);
        }
    }

    @Override public void close() throws IOException { socket.close(); }
}
