package com.cypherlabs.mahakaal.executorservice.completablefuture;

import java.util.concurrent.*;

public class CompletableFutureStart {
    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);

        // returns a value
        CompletableFuture<Integer> cf = CompletableFuture.supplyAsync(() -> {
            System.out.println("Computing on " + Thread.currentThread().getName());
            sleep(1000);
            return 42;
        }, pool);

        System.out.println("Submitted, main continues");

        Integer result = cf.get();      // blocks, like Future.get()
        System.out.println("Result: " + result);

        // returns nothing
        CompletableFuture<Void> cf2 = CompletableFuture.runAsync(
                () -> System.out.println("Fire and forget"), pool);
        cf2.get();

        pool.shutdown();
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}