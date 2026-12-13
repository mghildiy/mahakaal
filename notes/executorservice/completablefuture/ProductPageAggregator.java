package com.cypherlabs.mahakaal.executorservice.completablefuture;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

public class ProductPageAggregator {

    public static void main(String[] args) throws ExecutionException, InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(5);

        long start = System.currentTimeMillis();

        CompletableFuture<Double> price = CompletableFuture.supplyAsync(() -> slow("price", 1000, 99.5), pool);
        CompletableFuture<Integer> stock = CompletableFuture.supplyAsync(() -> slow("stock", 800, 7), pool);
        CompletableFuture<String> review = CompletableFuture.supplyAsync(() -> slow("reviews", 1200, "4.5 stars"), pool);

        CompletableFuture<String> page = price
                .thenCombine(stock, (p,s) -> "Price " + p + " | stock " + s)
                .thenCombine(review, (ps, r) -> ps + " | " + r);

        System.out.println("Submitted, main is free to do other work");
        System.out.println("Page: " + page.join());  // main waits only here
        System.out.println("Part A took " + (System.currentTimeMillis() - start) + " ms");

        // ---- Part B: wait for N similar results (allOf) ----
        start = System.currentTimeMillis();

        List<CompletableFuture<Double>> prices = IntStream.rangeClosed(1, 5)
                .mapToObj(id -> CompletableFuture.supplyAsync(
                        () -> slow("price of item " + id, 1000, id * 10.0), pool))
                .toList();

        CompletableFuture.allOf(prices.toArray(new CompletableFuture[0])).join();   // wait for all 5

        double total = prices.stream().mapToDouble(CompletableFuture::join).sum();  // already done, no waiting
        System.out.println("Cart total: " + total);
        System.out.println("Part B took " + (System.currentTimeMillis() - start) + " ms");

        // error handling
        // 1. exceptionally API.... recover with fallback value
        CompletableFuture<Integer> cf = CompletableFuture
                .supplyAsync(() -> {
                    if (true) throw new IllegalStateException("price service down");
                    return 10;
                }, pool)
                .thenApply(x -> x * 2)
                .exceptionally(ex -> 0); // runs only when one of the previous operation failed
        System.out.println(cf.get());

        // 2. handle API....handle both outcomes
        cf = CompletableFuture
                .supplyAsync(() -> {
                    if (true) throw new IllegalStateException("price service down");
                    return 10;
                }, pool)
                .thenApply(x -> x * 2)
               .handle((val, ex) -> { // always runs
                    if(ex != null) return -1;
                    return val;
                });
        System.out.println(cf.get());

        // 3. whenComplete API....for logging purposes, it cant change value in final completable future
        cf = CompletableFuture
                .supplyAsync(() -> {
                    if (true) throw new IllegalStateException("price service down");
                    return 10;
                }, pool)
                .thenApply(x -> x * 2)
                .whenComplete((val, ex) -> { // always runs
                    if(ex != null) System.out.println("failed:"+ ex);
                });
        try {
            System.out.println(cf.get());
        } catch(Exception e) {
            System.out.println("Error:"+ e);
            pool.shutdown();
        }

    }

    static <T> T slow(String what, long ms, T value) {
        System.out.println("  fetching " + what + " on " + Thread.currentThread().getName());
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return value;
    }

}
