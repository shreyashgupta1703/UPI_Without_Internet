package com.demo.upimesh;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.service.DemoService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

/** Shared helpers for the Spring-based tests. */
public final class TestFixtures {

    private TestFixtures() {}

    /** A fresh account with its own simulated device key, so tests never interfere with each other. */
    public static Account newAccount(DemoService demo, String prefix, String balance) {
        String vpa = prefix + UUID.randomUUID().toString().substring(0, 8) + "@demo";
        return demo.ensureDemoAccount(vpa, prefix, new BigDecimal(balance));
    }

    public static BigDecimal balanceOf(AccountRepository accounts, String vpa) {
        return accounts.findById(vpa).orElseThrow().getBalance();
    }

    /** Releases all tasks at the same instant (start gate) and collects results. */
    public static <T> List<T> runConcurrently(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> t : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return t.call();
                }));
            }
            ready.await(10, TimeUnit.SECONDS);
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Polls a condition (never a fixed sleep) until it holds or the timeout passes. */
    public static boolean eventually(java.time.Duration timeout, java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    public static long count(List<String> outcomes, String outcome) {
        return outcomes.stream().filter(outcome::equals).count();
    }
}
