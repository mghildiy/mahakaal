# Language fundamentals

string pool, autoboxing, pass-by-value, initialization order, inner/anonymous classes, generics and type erasure, exceptions, interfaces, enums, annotations, reflection, 
classloaders


# Collections and data structures

## HashMap

### Structure

An array of slots (buckets). Each bucket holds a linked list, or a tree if it gets long.
Index = hash & (n - 1), where n is the table size.

### Why the table size is a power of two

It makes n - 1 all ones in binary, so every slot can be chosen. Otherwise some slots could never be used.
On resize (doubling), each entry either stays in its slot or moves by exactly the old size.
new HashMap<>(10) rounds up to 16. The number you pass is slots, not entries.

Spread (h ^ (h >>> 16))

Only the low bits of the hash pick the slot, so hashes that differ only in the high bits would all collide.
The spread mixes high bits into low bits, which is cheap insurance.

### Resizing

Triggered when total entries exceed capacity * 0.75. It counts all entries, not occupied slots.
It copies every entry, so the one put that triggers it is slow.
To store 1,000 entries without resizing, you need capacity above 1000 / 0.75, which becomes 2048.
Too big a capacity wastes memory and makes iteration slow.

### Long buckets (a separate trigger)

When one bucket reaches 8 entries:
Table under 64 slots: resize, because it’s probably just crowded.
Table 64 or more: convert that bucket to a tree, because bad hashes are the likely cause.
A tree makes lookup in that bucket O(log n) instead of O(n). It reduces the damage but doesn’t fix bad hashes.
It goes back to a list at 6 or fewer entries.
Some buckets can be lists while others are trees.
Neither resizing nor treeifying is a full fix. A good hashCode is the real fix.

### Mutable keys

Each stored entry keeps its old hash. If you change a key after inserting, get and remove both miss.
The entry is still in the map and shows up in iteration, but nothing can remove it normally. That is a memory leak.
Keys should be immutable.

### Thread safety

Plain HashMap is not safe. Problems: lost updates, wrong size, entries lost during resize, stale reads.
Java 7 could loop forever during a concurrent resize. Java 8 fixed the hang, but data can still be lost.

Hashtable locks the whole map, so threads wait even for different keys.
You worked out the fix: lock per bucket. That leads to ConcurrentHashMap.

## ConcurrentHashMap

### Why it exists

HashMap: no locks, not thread-safe, fast.
Hashtable and Collections.synchronizedMap: one lock for the whole map, so threads wait even for different keys.
ConcurrentHashMap: thread-safe and much more parallel.

### How writes work (Java 8+)

Empty bucket: the first node is placed using CAS (compare-and-set, one atomic CPU instruction). The loser of a race retries and sees a non-empty bucket.
Non-empty bucket: synchronized on the head node of that bucket only. Threads wait only if they hit the same bucket.
All writers (put, remove, compute, merge, resize) use the same lock, so no one can modify a bucket behind your back.
Java 7 used fixed groups of buckets (segments), one lock per segment.

### How reads work

get takes no lock. Table slots and node val/next fields are volatile.
A writer builds the node fully, then links it in. A reader sees either the old or the new state, never a half-built node.
A get may miss a put that is still in progress. That is correct behavior.

### Volatile

It does not mean “bypass CPU cache”. It prevents reordering and creates happens-before: if you see the write, you see everything before it.

### Single calls are safe, sequences are not

containsKey then put: two threads can both see “absent”, and the second overwrites the first.
get then put(+1): lost update.
Use atomic methods: putIfAbsent, computeIfAbsent, merge, compute.
putIfAbsent: you build the value first (eager). computeIfAbsent: the function runs only if absent (lazy), under the bucket lock.
Keep the function short, and never touch the same map inside it.

### Counters

AtomicLong: CAS on one location. Exact value, but many CAS retries under heavy contention.
LongAdder: base value plus cells, threads spread across cells under contention. Fast for metrics, but sum() is not exact during updates.
Choice depends on use: exact decision (limits, stock) means AtomicLong; statistics means LongAdder.

### No nulls

get returning null must mean “absent”. With nulls allowed, you can’t tell absent from “present with null”, because containsKey then get isn’t safe when other threads change the map between calls.
HashMap can allow nulls because single-thread use makes the check reliable.

### Iteration and size

Iterators are weakly consistent: never throw CME, may or may not show changes made after they started. Removing during iteration is safe.
size() uses a base counter plus cells (like LongAdder), so it is approximate under updates. Prefer mappingCount() for huge maps.
Don’t use size() for hard limits. Use a Semaphore or an atomic counter.

### ConcurrentHashMap vs synchronizedMap

synchronizedMap: one lock, iteration needs manual locking, compound operations unsafe.
ConcurrentHashMap: lock per bucket, lock-free reads, safe iteration, atomic compound methods. Better for read-heavy, many-thread use.

TODO:
ArrayList vs LinkedList, LinkedHashMap as LRU, TreeMap, PriorityQueue, ArrayDeque, CopyOnWriteArrayList, fail-fast vs weakly consistent iterators (partly covered), 
immutable collections, sequenced collections

### Why multithreading

CPU-bound work: split across cores, so things truly run in parallel.
I/O-bound work: while one thread waits, another uses the CPU.
Thread count: CPU-bound is about the number of cores. I/O-bound is cores × (1 + wait/compute), capped by what you wait on (e.g. DB connection pool size).
Costs: complexity, memory per thread (about 1 MB stack), context switching.

### Pitfalls

Race condition: the result depends on thread timing. It has two separate causes:
- Atomicity: a multi-step operation gets interleaved (count++). Fix: synchronized or atomics.
- Visibility: one thread doesn’t see another’s write (a stop flag). Fix: volatile.

Deadlock: threads wait for each other forever. The simplest fix is a consistent lock order (e.g. by account ID). 
tryLock(timeout) also helps by setting a timeframe for acquiring lock, skipping it once timeframe is over.

Hot locks: many threads queue on one lock. Fixes: shorter critical sections, splitting the data, a queue per key.

Starvation: a thread rarely or never gets what it needs, like due to unfair lock assign,ment or unfair OS scheduling.
Livelock: threads stay active but make no progress.

### Thread states

NEW: object created, start() not called.
RUNNABLE: stsrt() called, waiting in the OS queue for a core, or running on a core.
BLOCKED: in lock queue, waiting for a signal that it can compete for a lock for a synchronized block.
WAITING / TIMED_WAITING: in lock queue, waiting for a signal that it can compete for a reentrant lock.
TERMINATED: finished.
BLOCKED, WAITING and TIMED_WAITING use no CPU. They only hold memory.
Many RUNNABLE threads with high CPU means more work than cores. The queued ones use no CPU.

### How a lock works

A lock holds a state: free, or owned by thread X.
Acquire: the thread does an atomic CAS on that state. Release: it resets the state to free.
A thread that fails to acquire joins the lock’s queue and waits.
On release, one waiter is signalled. The signal means “you may try now”, not “you own it”.
The woken thread must first get a core from the OS scheduler, then tries the lock.

### synchronized vs ReentrantLock

Both protect a critical section and are reentrant (the same thread can re-acquire; ReentrantLock keeps a count).
synchronized: automatic release, no timeout, not interruptible while waiting, no fairness guarantee.
ReentrantLock: manual unlock() in finally, plus tryLock(timeout), lockInterruptibly() and an optional fair mode.

normal reentrant lock
```
lock.lock(); // wait forever, no timeframe, no interruption
try {
    // critical section
} finally {
    lock.unlock();
}
```
tryLock (no wait):
```
if (lock.tryLock()) {
    try {
        // critical section
    } finally {
        lock.unlock();
    }
} else {
    // lock busy, do something else
}
```
tryLock (with timeout):
```
if (lock.tryLock(2, TimeUnit.SECONDS)) {   // throws InterruptedException
    try {
        // critical section
    } finally {
        lock.unlock();
    }
} else {
    // timed out
}
```
Interruptible:
```
lock.lockInterruptibly();   // throws InterruptedException
try {
    // critical section
} finally {
    lock.unlock();
}
```

Timeout is decided in advance (“wait at most 2 s”). Interruptible is decided later by someone else (e.g. shutdown).
Rule of thumb: use synchronized by default, and ReentrantLock only when you need those extras.

### Fair vs unfair reentrant lock

Unfair (default): a new arrival can take the free lock before the woken waiter gets a core. The lock never sits idle, 
so throughput is higher, but a waiter can lose repeatedly.
Fair: new arrivals queue behind. No starvation, but the lock sits idle during each wake-up gap, so throughput is lower.
Don’t make locks fair by default. Use fair only when starvation is a real, observed problem.

### Synchronized, Volatile, Atomics

#### Synchronized gives both atomicity and visibility. Visibility works only between threads using the same lock object.
Volatile gives visibility only. No lock, no waiting, so it is cheap.
Volatile is safe only when each operation is a single read or a single write (a stop flag). It is not safe for count++ or if (x > max) max = x, because both are read-then-write.

#### Locking rules

Every shared variable must be guarded by one specific lock, and every access (read and write) must use it.
Different lock objects mean no protection. Common mistakes: synchronized (this) with a shared static field, 
locking on a field that gets reassigned, locking on a String literal or boxed Integer.
A non-synchronized read of a variable written under a lock is a visibility bug, not an atomicity bug: the reader may see a stale value.
Fixes: synchronize the getter too, or make the variable volatile (fine when the only unsynchronized access is a single read).
Volatile alone fails if the writer does balance += amount (read, add, write), so lost updates are possible.

#### Hardware view

Each core has its own cache. The cache coherence protocol (MESI) keeps copies in agreement: before a write, other cores’ copies are invalidated.
volatile is not “skip the cache”. It stops the JIT from keeping the value in a register, and it inserts memory barriers to stop reordering.
There is no shared clock between cores. The guarantee is on the agreed order of operations on that variable: a read ordered after the write sees it. If two operations are too close to tell, either outcome is legal, and the program must be correct with both.

#### Atomics and CAS

CompareAndSet(expected, new): set only if the value is still expected, as one atomic CPU instruction (LOCK CMPXCHG on x86).
addAndGet, incrementAndGet, updateAndGet, accumulateAndGet already contain the retry loop. You write your own loop only for logic they can’t express, and the calculation inside must have no side effects, since it re-runs on failure.
A failed CAS means the thread retries: it stays RUNNABLE and uses CPU (spinning). No lock, no queue, no deadlock, and a paused thread blocks nobody.
Under heavy contention many retries waste CPU. That is the AtomicLong vs LongAdder point.

#### When to use which

Atomics: one variable, small operation, low to moderate contention.
Locks: several variables that must change together, long operations or I/O, heavy contention.
Two AtomicLongs are each atomic, but a transfer using both is not atomic as a whole. Another thread can see the in-between state.
Use a lock covering both.

### Wait and Notify

#### The problem

A consumer finds the queue empty and must wait for a producer to add an item.

Busy waiting burns a full core.
```
while (empty) {}
```

Polling with Thread.sleep uses no CPU but may react late and may wake up for nothing.
wait() / notify() lets the thread wait with no CPU and no polling, and be signalled exactly when something changes.

#### Thread.sleep vs wait()

sleep(ms): waits for time to pass, state TIMED_WAITING. No lock queue involved. It keeps any locks it holds. It can be interrupted.
wait(): waits for a signal from another thread, state WAITING. It releases the lock.
TIMED_WAITING only means “waiting with an alarm”. The stack trace in a thread dump shows what it is really waiting for.

#### API (methods of every object)

wait(): release the lock, wait for a signal.

notify(): wake one thread from that object’s wait set.

notifyAll(): wake all threads in the wait set.

These methods must be called only while holding that object’s synchronized lock, otherwise IllegalMonitorStateException.

#### What wait() does

Releases the lock on the object (otherwise the producer could never enter).
Puts the thread in the object’s wait set (WAITING).
Blocks inside wait() for as long as it takes. When notified, the thread must re-acquire the lock before wait() returns, because the code after it is still inside the synchronized block.

Two queues per object

Entry queue: threads that want to enter synchronized but can’t. State BLOCKED.
Wait set: threads that entered and then called wait(). State WAITING.
notify() looks only at the wait set. It moves one thread from the wait set to the back of the entry queue.
Being notified means “you are now in line for the lock”, not “you go next”.
On each lock release, one thread is woken from the entry queue (which one is unspecified for synchronized).
If nobody is in the wait set when notify() is called, the signal is lost. It is not remembered.

#### Why while, not if

Consumer:
```
synchronized (queue) {
    while (queue.isEmpty()) {   // while, not if
        queue.wait();           // releases lock, waits, re-acquires on wake
    }
    item = queue.remove();
}
```
Producer:
```
synchronized (queue) {
    queue.add(item);
    queue.notify();             // wake one waiting thread
}
```

Another consumer may take the item between the notify and this thread getting the lock back. The queue is empty again.
Being woken means “go and look”, not “your condition is now true”.
while re-checks the condition after every wake-up. if would call remove() on an empty queue.
It also protects against spurious wakeups (a wake-up with no notify at all).

#### Prefer notifyAll over notify

The wait set can contain different kinds of threads, for example consumers waiting for “queue not empty” and producers waiting for “queue not full”. 
notify() wakes just one, and it might be the wrong kind. That thread re-checks its condition, finds it false, and waits again, while the signal is used up and the right thread keeps sleeping. 
Everyone may end up waiting forever. notifyAll() wakes all of them, each re-checks its own condition in the while loop, and the right ones proceed.
Prefer notifyAll() unless you are sure that all waiting threads are interchangeable and any one of them can use the signal.The cost is some wasted wake-ups.

### Interrupts

#### Idea

Sometimes we may want a thread to stop doing what it is doing. Java has no safe way to force-stop a thread (stop() is deprecated). 
The clean way is a polite request: thread.interrupt().
Interrupt is cooperative. It works only if the target thread checks the flag and acts on it.

#### What interrupt() does

Always sets the thread’s interrupted flag.
If the thread is waiting in an interruptible call, it also wakes it (unpark).
If the thread is running normally, nothing else happens. The flag stays set.

#### Interruptible methods

sleep, wait, join, BlockingQueue.take/put, lockInterruptibly, tryLock(timeout), awaitTermination.
Any method declaring throws InterruptedException checks the flag itself:
- On entry: if already set, it throws immediately.
- After waking: it checks again, to tell “interrupted” from “item arrived”.
- It clears the flag and throws InterruptedException.
- Plain synchronized and lock() ignore interrupts.

#### Handling InterruptedException

- Propagate (throws InterruptedException). Best.
- Catch, restore the flag, stop the work:
```
catch(InterruptedException ie) {
    Thread.currentThread().interrupt(); 
    return; 
}
```
Reset the flag os that code upstream can get to know that this thread is interrupted,and appropriate action needs to be taken
Release resources in finally, then 1 or 2.
- Never swallow it (empty catch, or only logging). The thread then refuses to stop.
- If you own the thread’s loop, catching and exiting the loop is fine.

#### When the flag has no effect

- A swallowed exception (flag cleared, nobody told).
- A CPU loop that never checks isInterrupted().

### Thread Pools and ExecutorService

#### Why pools exist

Thread per request causes:
- Memory issues as creating a thread needs memory(~ 1 MB per thread)
- Too many threads means lots of context switching for CPU instead of doing real work
- Creating a thread itself takes time, and if real task is tiny then creating a thread for task takes more time than task itself, making thread creation major factor in overall latency
- No upper limit on number of threads when a spike happens

A pool creates a limited set of threads once and reuses them. Tasks wait in a queue until a worker is free.

#### How a pool works

- Each worker runs a loop: take a task from the queue, run it, come back for the next.
- The queue is a BlockingQueue. Its take() makes a worker wait (no CPU) when the queue is empty, and wakes one when a task arrives.
- BlockingQueue is built on ReentrantLock and Condition, the same idea as wait/notify.
- Workers are created lazily, as tasks are submitted.
- The producer is whoever calls submit(): your code, or a framework. Tomcat’s request pool works this way, with each HTTP request submitted as a task.

#### The types, and who is what

- ExecutorService: the interface (submit(), shutdown(), ...).
- ThreadPoolExecutor: the main JDK class implementing it. It holds the workers and the queue.
- Executors.newFixedThreadPool(n) and similar static factory methods, not classes. They only build a ThreadPoolExecutor with preset settings.
- ScheduledThreadPoolExecutor is a subclass, used for delayed or repeated tasks.
- Not ThreadPoolExecutor: ForkJoinPool (parallel streams, CompletableFuture default) and the virtual-thread executor (newVirtualThreadPerTaskExecutor, an internal JDK class with no queue or core size).
- BlockingQueue can also be used directly for your own producer-consumer design.

#### Settings of ThreadPoolExecutor

- Core size, maximum size, queue, keep-alive time, rejection policy.
- Order of decisions on submit():
  - Fewer workers than core size: start a new worker.
  - Otherwise, put the task in the queue.
  - Queue full: start extra workers, up to maximum size.
  - Maximum reached and queue full: reject.
- The extra workers (above core) are removed after the keep-alive time if they sit idle.

#### Rejection policies

- AbortPolicy (default): throws RejectedExecutionException.
- CallerRunsPolicy: the submitting thread runs the task itself, inside submit(). Nothing is lost, and the caller slows down, which acts as back-pressure.
- DiscardPolicy: silently drops the task.
- DiscardOldestPolicy: drops the oldest queued task and retries.

#### The Executors shortcuts and their risks

- newFixedThreadPool(n): unbounded queue, so memory can run out.
- newCachedThreadPool(): unbounded thread count, so it can recreate the original problem.
- newSingleThreadExecutor(): one worker, tasks run in order.
- newScheduledThreadPool(n): delayed or repeated tasks.

Production services usually build a ThreadPoolExecutor with the constructor (bounded queue, chosen rejection policy). No subclassing is needed, only different arguments.
The shortcuts are fine for scripts, tests and limited, known loads.

### Sizing thread pool

#### CPU-bound tasks (calculation, parsing, compression):

Pool size is about cores (or cores + 1).
More threads only add context switching.

#### I/O-bound tasks (database, HTTP calls, disk):

Pool size is about cores × (1 + wait time / compute time).
Example: 8 cores, each task computes 10 ms and waits 90 ms. Wait/compute = 9, so 8 × 10 = 80 threads.

#### Get the cores in code:

```
int cores = Runtime.getRuntime().availableProcessors();
ExecutorService cpuPool = Executors.newFixedThreadPool(cores);
```

In containers (Docker/Kubernetes), availableProcessors() respects the CPU limit in modern JDKs. So a pod limited to 2 CPUs on a 64-core machine reports 2.

#### Factors that cap the useful size

- The resource program waits on. If database pool has 20 connections, 80 threads just queue for those 20. The size is then about 20.
- Memory. Each thread reserves about 1 MB of stack.
- The downstream service's capacity. 80 threads calling a service that handles 30 concurrent requests will only overload it. 

Empirical rule is to have minimum number of threads as decided by these constraints.

#### General points

- Use separate pools for different kinds of work
- Do not put CPU-bound and I/O-bound tasks in one pool. Slow I/O tasks can occupy all workers, and quick CPU tasks then wait behind them (a form of starvation). A common setup is:
  - one small pool for CPU work (size ≈ cores)
  - one larger pool for blocking calls
  - a separate pool for each downstream service, so one slow service can't take all threads. This is called a bulkhead mechanism. 
  
Don't trust the formula blindly. The formula gives a starting point. Start with an estimate based on above considerations, then load test,
watch throughput, latency (p99), CPU and queue size, and adjust.

#### Signs of a wrong size:

Too small: CPU is low, the queue keeps growing, latency rises.
Too large: CPU is high with lots of context switching, memory is high, and downstream services are overloaded.

#### Name your threads

Pool threads are named pool-1-thread-1 by default, which is useless in a thread dump. Give them meaningful names with a ThreadFactory:

```
AtomicInteger n = new AtomicInteger();
ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
Thread t = new Thread(r, "payment-worker-" + n.incrementAndGet());
return t;
});
```

#### Virtual threads change this

For I/O-bound work, virtual threads remove the need to size the pool at all, because you can create one per task. The limit moves to the downstream resource (for example, DB connections).
With virtual threads based executor service, limit the number of tasks based on limitations of other parts. Something like semaphore cna be used for this.

#### Future and submit()

execute(Runnable): task returns nothing. submit(Callable) returns a Future, a handle to a result that may not be ready yet.
Callable.call() returns a value and may throw checked exceptions. Runnable.run() returns nothing.
future.get() blocks until done (WAITING, no CPU). It is interruptible. get(timeout, unit) throws TimeoutException. isDone() does not block.
If the task throws, get() throws ExecutionException with the original exception as cause.
Submit all tasks first, then collect. Calling pool.submit(task).get() inside the loop makes the tasks run one after another.
invokeAll(tasks) submits all and waits for all. get() in list order means a slow first task delays reading faster ones (ExecutorCompletionService or CompletableFuture avoid this).
future.get() says "this task finished". It says nothing about the pool. Workers stay alive, so shutdown() is still needed.

Two different threads can be interrupted:
- The waiter (e.g. main inside get()): interrupt means "stop waiting". The task keeps running.
- The worker running the task: future.cancel(true) or shutdownNow() interrupt it, "stop working".

#### Demo programs done

- FixedPoolBasics: 8 tasks on 3 reused workers.
- SingleResultWithFuture: submit a Callable, get() the result.
- ParallelSumWithFutures: submit all first, then collect (about 2 s instead of 5 s).
- BoundedPoolOverload: core 2, max 4, queue 3. Tasks 1-2 new workers, 3-5 queue, 6-7 extra workers, 8-10 rejected.
- ScheduledTasksDemo: schedule, scheduleAtFixedRate, cancel.
- ShutdownNowDemo: sleeping tasks get interrupted, queued tasks are dropped.
- ProductPageAggregator: thenCombine and allOf.

#### Scheduled executor

ScheduledExecutorService from Executors.newScheduledThreadPool(n). The object behind it is ScheduledThreadPoolExecutor (a subclass of ThreadPoolExecutor).
- schedule(task, delay, unit): run once.
- scheduleAtFixedRate(task, initialDelay, period, unit): start times are fixed. If a run is longer than the period, the next starts late. Runs never overlap.
- scheduleWithFixedDelay(...): delay counted from the end of one run to the start of the next.
  Pitfall: an uncaught exception in a repeating task silently stops its schedule. Wrap the body in try/catch and log.
  cancel(false) stops future runs without interrupting a run in progress.
  Uses: cleanup, cache refresh, heartbeats, metrics, delayed retry, timeouts, delayed actions.
  Limits: runs inside one JVM (5 instances means 5 runs), schedules are lost on restart. For cluster-wide or cron-style jobs use Quartz, ShedLock or a Kubernetes CronJob.
  Cache stampede (thundering herd): refresh-ahead for hot keys (about 80% of TTL), random jitter on TTL, keep stale value if refresh fails, request coalescing (computeIfAbsent), Caffeine refreshAfterWrite, a lock in Redis.

#### Shutdown

- shutdown(): no new tasks accepted (rejection policy applies). Running tasks continue. Queued tasks still run. It interrupts only idle workers, just to wake them. Workers exit when the pool is shut down AND the queue is empty. It does not block.
- awaitTermination(timeout): blocks the caller only. A short timeout does nothing to the pool. It just returns false.
- shutdownNow(): removes queued tasks (returned as a List<Runnable>) and interrupts all workers. It is a request, not a kill. A task in a CPU loop that never checks the flag keeps running.
- Standard pattern: shutdown(), awaitTermination(10 s), if false then shutdownNow(), awaitTermination again, log if still not terminated. On InterruptedException call shutdownNow() and restore the flag.
- Use shutdown() by default. Use shutdownNow() when the graceful wait timed out, on urgent stop (e.g. SIGTERM grace period), or when results are no longer needed.
- close() (Java 19+, ExecutorService is AutoCloseable): shutdown() plus wait forever. If interrupted while waiting it calls shutdownNow(). Use try-with-resources, but remember it has no timeout.
- Pool workers are non-daemon by default, so the JVM stays alive until they end. Forgetting shutdown() means the program never exits. If get() throws before shutdown() is reached, the same hang happens, so put shutdown() in finally.
- Daemon workers need a ThreadFactory with setDaemon(true). Tasks may then be cut off at exit.
- Main ending does not end the JVM. The JVM exits when no non-daemon threads remain.
- Task order: queued tasks are picked in FIFO order, but start order across running workers and finish order are not guaranteed. newSingleThreadExecutor guarantees order.

#### Sizing: extra points

- Pool size is the minimum of: formula, DB connection pool, memory, downstream concurrency limit. It is a ceiling, then load test.
- Separate pools by bottleneck and importance (bulkhead). For CPU-bound work start with one pool. If you split, divide the cores, don't multiply them.
- Signs one workload hurts another: queue wait time (start minus submit), p99 of short tasks spiking, queue size and active count, thread dumps, correlation with a specific job. Measure per task type (Micrometer), then split.
- With virtual threads you limit the resource, not the threads (Semaphore per downstream service). CPU-bound work, scheduling and pinning cases still need real pools.

#### Exceptions across threads

An exception travels up the stack of the thread that threw it. A worker has no caller, so a failure must be stored somewhere or it vanishes.
- Plain Thread and execute(): uncaught handler prints to stderr. The pool replaces the dead worker.
- submit(): stored in the Future, silent until get() is called. Classic bug: tasks failing with no log.
- CompletableFuture: stored in the CF and passed down the chain. Silent unless handled or joined.
- Rules: always get() or log inside tasks, end CF chains with exceptionally/handle, try/catch in repeating scheduled tasks.
- Other problems: siblings keep running when one fails, and children can outlive a failed parent. Structured concurrency fixes both by tying subtasks to a scope (to be covered after virtual threads).

#### CompletableFuture (cf): details

Why it exists: Future.get() blocks. If we need the result of task A to start task B, we must wait in get(), which holds a thread idle.
CompletableFuture lets us say "when A finishes, do B with its result" without blocking a thread in between.
Its idea in one line: we describe a chain of steps, and each step runs when the previous one completes.

Step by step:

- Starting a task: supplyAsync and runAsync
- Chaining: thenApply, thenAccept, thenCompose
- Combining two results: thenCombine, allOf
- Error handling: exceptionally, handle
- Which thread runs each step, and which pool (a common trap)

If we call CompletableFuture.supplyAsync(task) without giving a pool, the task runs on the common pool.
That is a shared ForkJoinPool that the JVM creates once for the whole application (ForkJoinPool.commonPool()).
Parallel streams use the same pool. Its size is roughly cores minus 1. Its threads are daemon threads, so they don't keep the JVM alive.
We never create it or shut it down.The common pool is small and shared by the whole application.
If we run blocking I/O tasks (DB or HTTP calls) on it, a few slow calls can occupy all its threads, and everything
else using it (other CompletableFutures, parallel streams) gets stuck.
So the usual advice is: use the default only for short CPU work, and pass your own pool for blocking work.

- Async means the work runs on another thread and the caller does not wait.
- supplyAsync(Supplier) returns a value. runAsync(Runnable) returns nothing. Without a pool argument they use the common pool.
- Supplier instead of Callable: Supplier cannot throw checked exceptions. It fits the Java 8 functional API, and failures travel inside the CF, so wrap checked exceptions in unchecked ones.
- get() vs join(): get() throws checked InterruptedException and ExecutionException and reacts to interrupt. join() throws unchecked CompletionException (works inside lambdas and streams) but ignores interrupts.
- Blocking is optional. The real benefit is not blocking a thread: chain the final step (thenAccept) or return the CF to the framework. With virtual threads, plain blocking code is often just as good.

Chaining:
- thenApply(fn): transform the result (like map).
- thenAccept(consumer): use the result, returns CF<Void>.
- thenRun(runnable): do something after.
- thenCompose(fn): next step returns a CF (like flatMap). Use it for dependent calls.

Combining:
- thenCombine(other, fn): wait for both, combine. The tasks already run in parallel when started. thenCombine only controls when combining happens.
- allOf(cfs...): completes when all are done, returns CF<Void>. Read results with join() afterwards (no wait).
  Use CF when there is composition (A and B in parallel, then C needs both). For "run N tasks and collect", invokeAll or Futures are simpler.

Error handling:
- A failed CF skips later steps until something handles it.
- exceptionally(fn): recover with a fallback value, runs only on failure.
- handle((v, ex) -> ...): always runs, returns a new value.
- whenComplete((v, ex) -> ...): observe only. The lambda returns nothing, but the method passes the same value or the same failure on. A failure stays a failure, and get() throws instead of hanging.
- If the lambda in whenComplete throws: a successful CF becomes failed. If the CF had already failed, the original exception is kept and the new one is added as suppressed.
- Returning null from exceptionally counts as a value. Prefer a meaningful fallback.
- ex may be wrapped in CompletionException when it passed through steps. Unwrap with getCause().
- Timeouts (Java 9+): orTimeout(), completeOnTimeout(). They stop the CF from waiting, not the task.
- Graceful degradation: give optional dependencies (reviews) their own fallback, keep critical ones (price) fatal.

Which thread runs a step:
- Plain thenApply: runs on the thread that completes the previous step, or on the caller if it was already complete. NOT guaranteed. When main waits in join() on the same CF it can end up running the step itself (observed: B ran on main).
- thenApplyAsync(fn): submitted to the common pool.
- thenApplyAsync(fn, yourPool): the only deterministic form. Pass the pool every time, otherwise work silently moves to the common pool.
- Attaching a step to an already completed CF runs it immediately on the caller.
- To control timing in demos, use a CountDownLatch instead of sleep.

#### Virtual threads: the idea

The problem they solve. A platform thread is a thin wrapper over an OS thread, with a ~1 MB stack reserved and OS-scheduled. 
For I/O-bound work, the thread spends most of its life WAITING, doing nothing but still costing memory. 
Sizing formula (cores × (1 + wait/compute)) exists because threads are expensive, so we cap them. That forces a choice between 
simple blocking code with limited scale, or async code (CompletableFuture chains) that scales but is hard to write, debug and read.

The virtual thread answer: Make threads so cheap that we create one per task and write plain blocking code. 
A virtual thread is a Thread object managed by the JVM, not the OS. Its stack lives on the heap, starts at a few hundred bytes, 
and grows as needed. We can have millions of VTs. Also, waiting large number of VTs are no burden on OS as VT is just a java object in heap,
while platform threads have ot be tracked and scehduled, putting lots of burden on OS.

How it works:
- Virtual threads run on a small set of carrier threads, which are ordinary platform threads in a dedicated ForkJoinPool. The default size is the number of cores.
- Mount: the scheduler puts a virtual thread on a carrier, and it runs.
- Unmount: when it hits a blocking operation (socket read, sleep, BlockingQueue.take, lock() on ReentrantLock), the JVM copies its stack to the heap and frees the carrier. The carrier picks up another virtual thread.
- When the I/O completes, the virtual thread is scheduled again, possibly on a different carrier.
- The blocking call is turned into non-blocking machinery under the hood (the JDK's I/O classes were reworked for this). Your code still looks blocking, but no OS thread sits idle.

So it is the same trick as async code (don't hold a thread while waiting), but the JVM does it for you, and stack traces and debuggers still make sense.

Creating VTs:
```
Thread.startVirtualThread(runnable);

Thread t = Thread.ofVirtual().name("worker-", 0).start(runnable);

try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
    for (int i = 0; i < 10_000; i++) {
        ex.submit(() -> callRemoteService());
    }
}
```

##### Rules that change
- Never pool virtual threads. Pools exist to share expensive threads. These are cheap, so a pool just adds a bottleneck. One thread per task, and let it die.
- Limit the resource, not the threads. 10,000 virtual threads hitting a DB with 20 connections will just queue for connections. Use a Semaphore per downstream (as your notes say), or a bounded connection pool.
- They don't make CPU-bound work faster. With only N cores, N threads already saturate them. Use real pools or ForkJoinPool for that.
- They improve throughput, not latency. A single request is not faster. You can handle far more concurrent waiting requests.
- Daemon always. Virtual threads are always daemon threads, so they don't keep the JVM alive.

##### Pinning (the main pitfall)

A virtual thread is pinned when it can't unmount while blocked, so it holds its carrier hostage. 
With few carriers, a handful of pinned threads can stall everything.
- Before JDK 24: blocking inside a synchronized block pinned the thread. The usual workaround was switching to ReentrantLock.
- JDK 24+ (JEP 491): synchronized no longer pins. This is largely solved on current JDKs.
- Still pins: blocking while a native method or foreign function (FFM) frame is on the stack.
- Diagnose with JFR's jdk.VirtualThreadPinned event.

### ThreadLocal

- Each thread gets its own independent copy of a variable. No sharing, so no locking needed.
- set(), get(), remove(). withInitial(() -> ...) gives a default value.

```
static final ThreadLocal<String> TRACE_ID = new ThreadLocal<>();
....
....
TRACE_ID.set("abc-123");
String id = TRACE_ID.get();   // only this thread sees it
TRACE_ID.remove();            // always clean up, in finally
```

How it works: the value is not stored in the ThreadLocal object. Each Thread holds its own map, and the ThreadLocal is just the key.

Typical uses: request context (user ID, trace ID, MDC logging), per-thread non-thread-safe objects (old SimpleDateFormat), Spring's transaction and security context.

The big pitfall: with thread pools, threads are reused. If we don't remove(), the next task on that worker sees the previous task's data (a data leak between users) and the value is never freed (a memory leak). Always try { set } finally { remove }.


### Semaphores

```
Semaphore sem = new Semaphore(30);   // we want only 30 threads to access payment API
....
....
sem.acquire();          // take a permit, waits if none left (interruptible)
try {
callPaymentApi();
} finally {
sem.release();      // always return it
}
```

- What it is: a counter of permits. acquire() takes one (waits if none), release() returns one.
- Purpose: limit how many threads use a resource at once, to protect a downstream (API, DB pool). Payment API example: 5,000 VTs exist, only 30 call it.
- Not a lock: no owner, up to N threads inside. It doesn't protect shared data, so you still need locks or atomics for that.
- 30 is only the starting count, not an enforced cap. release() just does +1, so extra releases push it above 30 silently.
- Why no check: permits aren't tied to threads, so one thread can release what another acquired. That enables signaling (new Semaphore(0), producer releases, consumer acquires). Cost: buggy releases go unnoticed.
- Pattern: acquire() before try, release() in finally. If acquire() is inside try and gets interrupted, finally releases a permit never taken.
- Other methods: tryAcquire() / tryAcquire(timeout) give up instead of waiting; new Semaphore(n, true) is fair (FIFO) but slower.

### CountDownLatch

Wait until N things have happened, like for some services to start before server traffic is accepted:
```
CountDownLatch done = new CountDownLatch(3);

for (int i = 0; i < 3; i++) {
   pool.submit(() -> {
      try {
          doWork();
      } finally {
          done.countDown();   // always, even on failure
      }
   });
}

done.await();   // main waits here until all 3 have counted down
```
Make workers start at once, like for tests and benchmarking:
```
CountDownLatch start = new CountDownLatch(1);   // "waiting for 1 signal"

// 3 workers
pool.submit(() -> {
   start.await();      // each worker waits here
   doWork();
});

// main thread
start.countDown();      // 1 → 0, all 3 workers are released at once
```

- Created with a count: new CountDownLatch(N).
- countDown() decrements the count (never blocks).
- await() blocks until the count hits 0. await(timeout, unit) gives up after a time.
- One-shot: once at 0, it stays 0. It can't be reset or reused.

### Scoped value
### Structured concurrency
------------------------------------------------------------------------------------------
## TODOs

Concurrency leftovers: ScopedValue, structured concurrency

