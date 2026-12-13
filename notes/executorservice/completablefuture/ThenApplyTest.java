package com.cypherlabs.mahakaal.executorservice.completablefuture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;


import java.util.concurrent.*;

public class ThenApplyTest {
    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);   // closed gate

        CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> {
            try {
                gate.await();                          // a waits here until main opens the gate
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.out.println("A on " + Thread.currentThread().getName());
            return 1;
        }, pool);

        System.out.println("a.isDone() = " + a.isDone());   // always false here

        a.thenApply(x -> { System.out.println("B on " + Thread.currentThread().getName()); return x; });
        a.thenApplyAsync(x -> { System.out.println("C on " + Thread.currentThread().getName()); return x; });

        gate.countDown();                               // open the gate: a can now finish
        a.join();

        a.thenApply(x -> { System.out.println("B2 on " + Thread.currentThread().getName()); return x; });

        Thread.sleep(200);
        pool.shutdown();
    }
}