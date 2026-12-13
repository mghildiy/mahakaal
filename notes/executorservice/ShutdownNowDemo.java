package com.cypherlabs.mahakaal.executorservice;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/*
    What shutdownNow() does:
    Stops accepting new tasks, same as shutdown().
    Removes the queued tasks from the queue and returns them to you as a List<Runnable>. They will never run.
    Interrupts every worker, including those running a task right now.
    So shutdown() says "finish what you have". shutdownNow() says "stop as soon as you can".
    Important: it is a request, not a kill. The interrupt only works if the running task cooperates (what we learned in the interrupt discussion):
    A task waiting in sleep, take, wait or get wakes up with InterruptedException and, if it handles it properly, stops.
    A task in a CPU loop that never checks isInterrupted() keeps running to the end.
    A task that swallows the exception keeps going.

    So shutdownNow() does not guarantee that tasks stop. It only guarantees that queued tasks are dropped and an interrupt is sent to tasks already running.
*/
public class ShutdownNowDemo {
    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);

        for (int i = 1; i <= 5; i++) {
            int id = i;
            pool.execute(() -> {
                try {
                    System.out.println("Task " + id + " started");
                    Thread.sleep(5000);
                    System.out.println("Task " + id + " finished");
                } catch (InterruptedException e) {
                    System.out.println("Task " + id + " interrupted");
                    Thread.currentThread().interrupt();
                }
            });
        }

        Thread.sleep(1000);
        List<Runnable> dropped = pool.shutdownNow();
        System.out.println("Dropped from queue: " + dropped.size());
    }
}
