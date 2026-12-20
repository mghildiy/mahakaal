# Distributed system design: issues and fixes

How to read this: each entry is **Issue**, **Options**, **Choice for the job scheduler**, **Cost**. The point is choosing the most appropriate option for the numbers and requirements, not collecting patterns. Entries are grouped by area. New entries are added as we discuss more.

Scheduler numbers used for the choices: average 10 jobs/s, peak 100 jobs/s, about 1M stored jobs (about 20 GB), 100 to 700 concurrent jobs, one Postgres.

---

## 1. Delivery guarantees and duplicates

### 1.1 Exactly-once does not exist
- **Issue:** A call can succeed while the reply is lost, so the sender cannot know whether to resend.
- **Options:** at-most-once (may lose work), at-least-once (may repeat work), "exactly-once" (not achievable end to end).
- **Choice:** at-least-once delivery plus idempotency on the receiving side.
- **Cost:** targets must tolerate being called twice.

### 1.2 Duplicate call to the target
- **Issue:** A worker calls the target, then freezes or crashes before recording the result. The job is retried and the target is called again.
- **Options:** accept duplicates; make the target idempotent.
- **Choice:** send the job ID as an idempotency key, the same on every attempt. The target ignores repeats.
- **Cost:** the client's service must support it.
- **Note:** this protects the outside world. Fencing (1.4) protects our table.

### 1.3 Duplicate submission from the client
- **Issue:** `POST /jobs` is saved but the response is lost. The client cannot tell "never arrived" from "done, but I did not hear back", so it retries and a second job is created. Retries also come from client timeouts, load balancer resends, auto-retrying HTTP libraries and users clicking twice.
- **Options:** client-side timeouts only; server-side idempotency key.
- **Choice:** client sends an `Idempotency-Key` header. Stored on the row, with a unique constraint on `(owner_id, idempotency_key)`. The loser of a race catches the conflict, reads the existing row and returns the same response.
- **Why the database, not an "exists?" check:** check-then-insert is two steps and another request can slip in between, on another node or another thread. A unique constraint is enforced inside the insert as one atomic step. An in-memory map on one node cannot work because another node cannot see it.
- **Why not `job_id` in the constraint:** the ID is generated at insert, so a retry gets a new one and never conflicts. The constraint must use values that are identical on every retry. `owner_id` only scopes keys per client.
- **Detail:** same key with a different body is a client bug, so return an error instead of the old job.
- **Why timeouts alone are not enough:** a lost response, a crash after commit, a proxy resend or a client restart all leave the client guessing. Timeouts lower how often duplicates happen. The key makes the rest harmless.

### 1.4 Stale worker overwrites newer work (fencing)
- **Issue:** Worker A freezes (GC pause, network stall), its lease expires, worker B takes the job, then A wakes up and writes a result. You cannot tell dead from slow, and the lease cannot stop a late write.
- **Options:** longer leases (only reduces the chance); a fencing token.
- **Choice:** the `attempt` number is the token. It goes up by 1 on every claim. Every write carries it: `UPDATE ... WHERE id = ? AND status = 'RUNNING' AND attempt = ?`. A stale worker matches zero rows and learns it lost.
- **Write order:** update `jobs` first and check the row count. Update `attempts` only if it changed a row, in the same transaction. The cleaner already closed the stale attempt row as "lease expired", so the stale worker must not touch it.
- **Cost:** one extra column and a condition on every write.

### 1.5 Duplicate runs from a schedule
- **Issue:** Several nodes run the trigger thread and could create the same run twice.
- **Choice:** main mechanism is `FOR UPDATE SKIP LOCKED` when selecting due schedules. Job insert and `next_run_at` update happen in one transaction. Safety net: unique constraint on `(schedule_id, run_at)`. One-off jobs have `schedule_id` NULL, and NULLs never conflict in Postgres.
- **Cost:** none significant. The constraint only matters if a bug or manual fix goes wrong.

---

## 2. Failure handling

### 2.1 Cannot tell dead from slow
- **Issue:** A worker that stops responding may be dead or just slow.
- **Choice:** leases. A job gets `locked_until`, and a heartbeat extends it while the job runs. If the lease expires, the cleaner treats the worker as gone. Combine with fencing (1.4), because a "dead" worker may come back.
- **Cost:** a gap of up to the lease length before a lost job is retried. A shorter lease means a shorter gap but more false takeovers.

### 2.2 Retry storms
- **Issue:** A failing target gets hammered by retries from many jobs at once.
- **Choice:** exponential backoff, jitter, a maximum number of attempts, and a terminal `DEAD` state.

### 2.3 Poison job that loops forever
- **Issue:** A job that always crashes its worker keeps getting reclaimed.
- **Choice:** the cleaner resets expired leases through the same `RetryPolicy` as normal failures, so attempts run out and the job reaches `DEAD`.

### 2.4 Permanent versus temporary errors
- **Choice:** one `RetryPolicy` decides on every failure. Permanent error (4xx except 429) goes to `DEAD`. Attempts exhausted goes to `DEAD`. Next run past the deadline goes to `DEAD`. Otherwise `PENDING` with `run_at = now + backoff + jitter`. `DEAD` is never picked up automatically but can be requeued manually.

### 2.5 Rules change after a job is submitted
- **Issue:** A client edits a target (5 retries to 2) while a job is waiting.
- **Choice:** snapshot retry settings onto the job at submit time. A job keeps the rules it was submitted under. Predictable for the client, and a job's behavior can be explained from its own row.
- **Cost:** a few extra columns per job. Edits affect only new jobs.

### 2.6 Platform limits versus client promises
- **Issue:** Clients choose retry and timeout values, but the platform needs caps.
- **Choice:** check caps once, when a target is created or edited. Reject with `422` naming every bad field, the value and the limit. At job time there is one source (the target), copied onto the job.
- **If a cap is lowered later:** existing targets keep the values the platform accepted. A promise made is kept. An operator acts on a specific target in an emergency.
- **Per-job overrides:** not in v1. They add a second source and a per-job cap check. Can be added later as optional fields.

---

## 3. Coordination: who does the work

### 3.1 Safe to repeat versus must happen once
- **Rule:** safe to repeat means everyone does it. Must happen once means elect a leader or take a lock.
- **Choice:** the trigger thread and the cleaner are safe to repeat (SKIP LOCKED, constraints), so they run on every node. No election, no takeover gap.

### 3.2 Running a task that must happen once, without a single point of failure
- **Options and costs:**
    - **Lease row in Postgres:** every node tries `UPDATE leaders SET held_by = ?, locked_until = now() + 30s WHERE name = ? AND (held_by = ? OR locked_until < now())`. One row changed means leader. Costs: polling, takeover gap of lease plus poll interval, hand-written expiry logic.
    - **Postgres advisory lock:** released when the connection drops. Costs: a hung connection may not drop.
    - **etcd, ZooKeeper, Consul:** nodes compete to create a key attached to a lease. The leader renews it. If it dies, the key expires and watchers race again. Push notifications and built-in leases. Costs: another system to run. (etcd's own internal leader election, Raft, is separate from your service's leader.)
    - **One instance under an orchestrator:** simplest. Costs: longer restart gap, possible two copies during network problems.
- **Always:** a paused old leader may wake up and act, so the work needs a fencing token or must be safe to repeat.
- **Choice here:** not needed for v1. If needed, a lease row in Postgres, because the database is already a core dependency.
- **When not to use Postgres for it:** if the service otherwise does not depend on Postgres, you would tie its availability to a database it does not use. Use a dedicated coordination system.

### 3.3 What runs on which node
- **Rule:** light tasks can share a node. Work whose load is unpredictable or driven by outside systems gets its own tier. Also split when something needs to scale separately.
- **Choice:** workers in their own tier (they hold threads open as long as a target takes, up to its timeout, and are sized by job volume and duration). API nodes sized by request rate. `scheduler` and `recovery` are tiny loops, so they run on every node.
- **How:** same jar, Spring profile groups, for example `spring.profiles.group.api=api,scheduler,recovery` and `spring.profiles.group.worker=worker,scheduler,recovery`. Worker nodes switch the web server off with `spring.main.web-application-type=none`.
- **Cost of splitting later:** only a startup profile change.

### 3.4 Pull versus push
- **Choice:** workers pull from the `jobs` table. Backpressure comes for free: a busy worker simply does not claim.

### 3.5 Claiming jobs without clashes
- **Choice:** `SELECT ... FOR UPDATE SKIP LOCKED` then update to `RUNNING` with `locked_by`, `locked_until`, `attempt = attempt + 1`, and insert the `attempts` row, all in one transaction. `FOR UPDATE` locks. `SKIP LOCKED` only says what to do with already locked rows.

---

## 4. Data and storage

### 4.1 Repeated data in every row
- **Issue:** Putting URL and policy in every job repeats them 1M times.
- **Choice:** normalize into `targets`. Jobs point to it with `target_id`. The retry policy is still snapshotted (2.5).

### 4.2 Queue queries on a table full of finished rows
- **Issue:** Most of 1M rows are `SUCCEEDED` or `DEAD`, but the claim query only wants `PENDING`.
- **Options:** normal composite index on `(status, run_at)`; partial index.
- **Choice:** partial indexes: `ON jobs (run_at) WHERE status = 'PENDING'` for claims and `ON jobs (locked_until) WHERE status = 'RUNNING'` for the cleaner. Size follows waiting or running jobs, not total rows. Rows leave the index when they stop matching.
- **Catch:** Postgres uses a partial index only if the query repeats the condition. The claim index is useless for the cleaner's query and the other way round.
- **Composite index reminder:** one B-tree keyed by the pair, sorted by the first column, ties by the second. Equality columns first, range or sort column after.

### 4.3 A table that grows faster than the rest (`attempts`)
- **Issue:** size, slower queries as indexes grow, extra write load on the same Postgres, costly cleanup.
- **Key fact:** old attempts are rarely read.
- **Options:** scheduled batched `DELETE` (simple, leaves dead rows and VACUUM load); monthly range partitioning with `DROP` of old partitions (instant, but needs the partition key in the primary key and a job creating next month's partition; if it fails, inserts break).
- **Choice:** batched `DELETE` (for example 10,000 rows at a time, nightly). Move to partitions if the table passes tens of millions of rows.
- **Running it on every node:** a delete is safe to repeat, so no leader. Correctness holds (the second transaction waits, then finds the row gone). The cost is wasted work and lock waiting. Reduce with nightly runs or `FOR UPDATE SKIP LOCKED` batches.

### 4.4 Keys and constraints
- **Primary key:** unique plus no NULLs, one per table. **Unique constraint:** unique, NULLs allowed, many per table. **Foreign key:** not unique. **Index key:** what the tree is sorted by.
- `attempts` primary key `(job_id, attempt_no)` is a second safety net next to fencing. `job_id` is also a foreign key.

### 4.5 One datastore or several
- **Choice:** Postgres as the single source of truth. No Kafka or Redis in v1: they would add a dual-write problem and there is no bottleneck to remove.

---

## 5. API design

### 5.1 State changes with rules (cancel, requeue)
- **Options:** `PATCH /jobs/{id}` with a status value; `POST /jobs/{id}/cancel`; `DELETE`; a noun like `/cancellation`.
- **Choice:** `POST /jobs/{id}/cancel` and `POST /jobs/{id}/requeue`. "No verbs in paths" is a guideline, and this is an accepted exception (Stripe does it). `PATCH` on status is also valid. In both, the server checks the current status and allows only valid transitions. `DELETE` would mislead because we keep cancelled jobs.
- **Use `PATCH` for plain value changes** such as `enabled` on a schedule.
- **ID in the path:** consistent with `GET /jobs/{id}`, visible in logs, and the owner check can run from the URL. IDs in the body only for bulk operations.

### 5.2 Someone else's resource: 404 or 403
- **Choice:** `404`. With `403` and sequential IDs, a client can map other clients' activity. `404` makes "not yours" look like "does not exist". Use `403` when the client can already see the resource but is not allowed the action (for example, a non-operator calling requeue on their own job).

### 5.3 Returning big lists
- **Options:** offset paging (simple, jump to any page; slow on deep pages and rows shift when data arrives, giving repeats or gaps); cursor paging (fast at any depth and stable; forward only).
- **Choice:** cursor. Plain query: `WHERE owner_id = ? AND status = ? AND id < ? ORDER BY id DESC LIMIT ?`, leaving out `id < ?` when there is no cursor.
- **Rules:** `limit` is a query parameter with a default and a platform maximum. Ask the database for `limit + 1` rows. If extra rows come back, return `limit` and set `next_cursor` to the last `id`. If sorting by something other than `id`, the cursor needs both values.
- **Status:** direction chosen, details settled at implementation.

### 5.4 Who is the caller
- **Choice:** the owner comes from authentication, never from the body. A body field would let a client act as someone else.

---

## 6. Structure of the code (Maven)

- **Layout:** `common` (no dependencies: statuses, `Job`, `RetryPolicy`, transition rules), `jobstore` (depends on `common`; all table access), `api`, `worker`, `scheduler`, `recovery` (each depends on `jobstore` and `common`), `app` (depends on all; Spring Boot main class; builds the one executable jar).
- **Rules:** arrows point one way, so no circles. Role modules never depend on each other. Only `app` knows every module.
- **Why all SQL in `jobstore`:** the fencing condition and transaction boundaries are written once. A column or index change touches one module.
- **Division of work:** callers decide why (`RetryPolicy` says retry or `DEAD`), the store runs the query.
- **Why `jobstore` depends on `common`:** the types that cross its boundary (`JobStatus`, `Job`) must live where both sides see them. `jobstore` does not call the policy logic.
- **Library jars versus runnable jar:** every module builds a small library jar. Only `app` builds the runnable one. Roles run from the same jar and a profile decides which parts start.

---

## Rules of thumb
- Name the guarantee before the mechanism.
- Exactly-once does not exist: at-least-once plus idempotency.
- Pull beats push.
- You cannot tell dead from slow: use leases, and fence the writes.
- Simplest store that meets the numbers.
- Safe to repeat means everyone does it. Must happen once means elect a leader or lock.
- A lock guards the database. Idempotency guards the outside world.
- The database is the final judge: constraints beat application checks.
- Light tasks share nodes. Unpredictable or outside-driven work gets isolated.

## Further reading
- Designing Data-Intensive Applications (Kleppmann): fencing, leases, consensus, partitioning, transactions. Read by chapter when a topic comes up.
- Kleppmann's blog post "How to do distributed locking": fencing tokens in ten minutes.
- System Design Interview, vol. 1 and 2 (Xu): the interview answer format.
- Release It! (Nygard): timeouts, retries, retry storms.
- Understanding Distributed Systems (Vitillo): a gentler start.