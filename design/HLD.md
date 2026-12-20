## Job scheduler: HLD decisions so far

### Requirements and load
- Job types: run now, run once at a time, recurring (cron).
- At-least-once delivery, so handlers and targets need idempotency.
- Interactive jobs start within 1-2 s. Batch jobs start within 15 minutes.
- Peaks: 20,000 jobs at midnight, 50,000 on the 1st of the month, roughly 100 to 700 concurrent jobs.
- Data is about 20 GB, which is light for one Postgres.

### Components
- **API tier:** 2-3 nodes that accept and store jobs.
- **Worker tier:** scales separately, using threads or virtual threads.
- Same jar, different roles via Spring profiles.
- Postgres is the single source of truth. No Kafka in v1.

### What a job is
- The scheduler is a reliable, timed caller of the client's service.
- Clients register a **target**: URL, credential reference (Vault), timeout, retry policy, retryable status codes.
- A job carries the target name, payload and schedule.
- The platform enforces hard caps: attempts, retry window, timeout, payload size, batch size.

### Execution
- Workers **pull** from the `jobs` table.
- Claim uses `FOR UPDATE SKIP LOCKED` and sets `RUNNING`, `locked_by`, `locked_until`.
- Heartbeats extend the lease.
- The `attempt` number is a fencing token on every write.
- The idempotency key is the job ID, the same on every attempt.
- A cleaner thread on every node resets expired leases, through the same retry policy.

### Failure handling
- One `RetryPolicy` decides on every failure:
    - permanent error: `DEAD`
    - attempts exhausted: `DEAD`
    - next run past the deadline: `DEAD`
    - otherwise: `PENDING` with backoff and jitter
- Statuses: `PENDING`, `RUNNING`, `SUCCEEDED`, `DEAD`, `CANCELLED`.
- `DEAD` is never picked up automatically, but can be requeued manually.
- Policy defaults live in the target registration, and are resolved and snapshotted onto the job at submit time.

### Recurring jobs
- `schedules` table holds the recipe. `jobs` holds each run.
- A trigger thread on every node selects due schedules with `SKIP LOCKED`, inserts the job and advances `next_run_at` in one transaction.
- Unique constraint on `(schedule_id, run_at)` is the safety net.
- Client-chosen **misfire policy** (required) and **overlap policy**, with platform caps.

### Observability
- Attempts table for clients. Logs with job ID and attempt for operators.
- Metrics: queue depth, scheduling lag, `DEAD` count, failure rate per target, lease expirations.

### Still to design
- Data model (tables and indexes)
- API
- Module layout
- LLD (classes and patterns)

## Data model

### Tables

| Table | Owns |
|---|---|
| `owners` | The client or app that submits work. |
| `targets` | A registered callee: URL, credential reference, timeout, retry defaults. Stored once, so 1M jobs don't repeat the same URL. |
| `schedules` | The recurring recipe ("every night at 2 AM"). Each run becomes a separate job. |
| `jobs` | Every run, whether it came from a schedule or a direct API call. Also carries the lease and fencing fields workers need. |
| `attempts` | History of each try of a job. One row per try. |

### Columns

**owners**
- `id`, name and contact details

**targets**
- `id`, `owner_id` (FK)
- `name` (unique per owner; this is what the client uses)
- `url`, `credential_ref` (for example a Vault path), `timeout`
- retry defaults: max attempts, backoff settings, retryable status codes

**schedules**
- `id`, `owner_id` (FK), `target_id` (FK)
- `cron_expression`, `timezone` (2 AM in Mumbai is not 2 AM in London)
- `payload` (copied into every job the schedule creates)
- `next_run_at` (the trigger thread queries `WHERE next_run_at <= now()`)
- `misfire_policy` (required, no default), `overlap_policy` (default: allow)
- `enabled` (pause or delete)

**jobs**
- Identity: `id`, `owner_id` (FK), `target_id` (FK), `schedule_id` (FK, empty for one-off jobs)
- State: `status` (`PENDING`, `RUNNING`, `SUCCEEDED`, `DEAD`, `CANCELLED`), `run_at` (when it becomes eligible)
- Lease: `locked_by`, `locked_until`
- Fencing token: `attempt`
- Work: `payload`, snapshotted retry settings (max attempts, backoff)
- Times: `submitted_at`, `completed_at`
- Constraint: unique `(schedule_id, run_at)`

**attempts**
- Key: `(job_id, attempt_no)`
- `started_at`, `finished_at`
- `status` (succeeded, failed, lease expired), HTTP status code
- `error_message` (short, capped in size)
- `worker_id`

### Decisions and reasons

**Targets are separate from jobs.** Normalization. The URL and policy live once in `targets`; the job points to it with `target_id`.

**Retry policy is snapshotted onto the job at submit time.** A job keeps the rules it was submitted under. If the client later edits the target (5 retries to 2), jobs already submitted still use 5.
- Why: predictable for the client, and a job's behavior can be explained from its own row.
- Cost: a few extra columns per job. An edit to the target only affects new jobs.

**Unique `(schedule_id, run_at)` is a safety net, not the main mechanism.** The main mechanism is `FOR UPDATE SKIP LOCKED` on the trigger thread. The constraint makes the database reject a duplicate run if a bug, a retry after a crash or a manual fix ever tries to insert one.

**`attempt` is the fencing token.** It goes up by 1 on every claim. Every write carries the attempt number the worker was given:

```sql
UPDATE jobs
SET status = 'SUCCEEDED'
WHERE id = ? AND status = 'RUNNING' AND attempt = ?
```

A stale worker (frozen, lease expired, job reclaimed by another worker) sends an old number, matches zero rows, and knows it lost. This protects our table. It does not undo a call already made to the target; that is what the idempotency key (the job ID) is for.

`attempts.attempt_no` is the value of the token at the moment of the claim, so `(job_id, attempt_no)` lines up with the job's `attempt`.

**Write order when a worker finishes (one transaction):**
1. Update `jobs` with the `WHERE ... attempt = ?` guard.
2. Check the number of rows updated.
3. If 0: the worker is stale. Roll back and do not touch `attempts`. (The cleaner already closed that attempt row as "lease expired".)
4. If 1: update the `attempts` row `(job_id, attempt_no)` with outcome and finish time, then commit.

The `jobs` update is the gate; `attempts` only records the result.

### Indexes

**Claim query** (workers pick `PENDING` jobs ordered by `run_at`):

```sql
CREATE INDEX idx_jobs_claim
ON jobs (run_at)
WHERE status = 'PENDING';
```

**Cleaner query** (expired leases on `RUNNING` jobs):

```sql
CREATE INDEX idx_jobs_lease
ON jobs (locked_until)
WHERE status = 'RUNNING';
```

Why partial indexes:
- A normal index on `(status, run_at)` has an entry for every row. Most of the 1M rows are `SUCCEEDED` or `DEAD` and are never read by these queries, but they still cost space and slow every write.
- A partial index holds only rows matching its condition. Its size follows the number of waiting (or running) jobs, not the total.
- When a row stops matching (for example `PENDING` to `RUNNING`), its entry leaves the index automatically.
- Postgres uses a partial index only when the query repeats the condition. The claim query must include `status = 'PENDING'`, and the cleaner query must include `status = 'RUNNING'`. Each index is useless for the other's query.

How a composite index works (for reference): it is still one B-tree. The key is the pair `(status, run_at)`, sorted by the first column, ties broken by the second, like a phone book sorted by last name then first name. Put equality columns first, the range or sort column after.

### Retention (the `attempts` table grows fastest)

Problems as it grows: size, slower queries as indexes grow, extra write load (at least one row per try, on the same Postgres that serves the claim query), and costly cleanup.

Old attempts are rarely read: clients look at recent history, and old rows are kept only for audit.

| Option | Cost accepted |
|---|---|
| Scheduled `DELETE` of old rows, in small batches | Dead rows and VACUUM load, slow deletes on a huge table |
| Monthly range partitioning, drop old partitions | Setup effort, partition key must be in the primary key, a job must create next month's partition (if it fails, inserts break) |

**v1 choice: scheduled `DELETE`**, for example `finished_at < now() - interval '90 days'`, in batches of about 10,000 rows. Simplest thing that meets the numbers. If `attempts` grows past tens of millions of rows, move to monthly partitions; only the way old data is removed changes.

The cleanup runs on every node. A delete is safe to repeat, so no leader is needed, and Postgres handles concurrent deletes correctly (the second waits, then finds the row gone). The cost is wasted work and lock waiting. Reduce it by running nightly and/or picking batches with `FOR UPDATE SKIP LOCKED`.

The same retention idea applies to finished `jobs` (`SUCCEEDED`, `DEAD`) older than some date. Partitioning suits `jobs` less, because rows are updated a lot while active.

## ## API design (distributed job scheduler)

### Endpoints

| Method and path | Purpose |
|---|---|
| `POST /targets` | Register a target (URL, credential reference, timeout, retry settings) |
| `GET /targets/{name}` | Read a target |
| `PATCH /targets/{name}` | Edit a target |
| `DELETE /targets/{name}` | Remove a target |
| `POST /jobs` | Submit a job (run now, or at a later time) |
| `GET /jobs/{id}` | Job status and summary |
| `GET /jobs?status=...` | List the owner's jobs (paged) |
| `GET /jobs/{id}/attempts` | History of tries (paged) |
| `POST /jobs/{id}/cancel` | Cancel a job that has not finished |
| `POST /jobs/{id}/requeue` | Put a `DEAD` job back in the queue (operators only) |
| `POST /schedules` | Create a recurring schedule |
| `PATCH /schedules/{id}` | Pause or resume (`enabled`) |
| `DELETE /schedules/{id}` | Delete a schedule |

Notes:
- Schedules and jobs are separate resources. A schedule has a cron rule, time zone and policies; a job has none of those. Different tables, different lifecycles.
- Targets are addressed by `name`, which is unique per owner. This is the same name a job uses to refer to its target.
- The owner always comes from authentication, never from the body. If it were in the body, a client could submit jobs as someone else.

### Cancel and requeue: actions, not edits

- Plain value changes use `PATCH` (for example, `enabled` on a schedule).
- Operations with rules use `POST .../cancel` and `POST .../requeue`.
- "No verbs in paths" is the usual REST guideline, and `/cancel` is a known, accepted exception (Stripe does the same). `PATCH` with `{"status": "CANCELLED"}` is also valid.
- Either way the server checks the current status and allows only valid transitions:
  - Cancel: `PENDING` to `CANCELLED`. A `RUNNING` job is harder, since a worker may already be calling the target. A finished job (`SUCCEEDED`, `DEAD`) cannot be cancelled.
  - Requeue: only from `DEAD`.
- A general `PATCH /jobs/{id}` is avoided because it invites edits to fields that are frozen at submit time (retry settings) or owned by workers while running (lease, attempt).
- The job ID stays in the path (`/jobs/{id}/cancel`): consistent with `GET /jobs/{id}`, visible in logs and metrics, and the owner check can run from the URL. A body is only for extras such as `{"reason": "..."}`. IDs go in the body only for bulk operations (not in v1).

### Request: `POST /jobs`

Header:
- `Idempotency-Key`: a client-generated unique value (UUID), reused unchanged on every retry. It goes in the header, not the body, because it describes the request, not the job's data.

Body:
- `target`: required. The target's name.
- `payload`: the data sent to the target on every attempt. Required, unless the target needs no data.
- `run_at`: optional. If missing, the job runs now.

Retry and timeout settings are **not** part of the request. They come from the target and are copied onto the job at submit time.

### Where retry and timeout values come from

Only one source exists at job time: the target.

- The platform's hard caps (attempts, retry window, timeout, payload size) are checked **once, when a target is created or edited**. If a value is over the cap, the request is rejected and nothing is saved.
- The rejection is `422` (or `400`) with a message naming every bad field, the value sent and the limit. For example: `max_attempts is 500, but the platform allows at most 10`.
- When a job is submitted, the system copies the target's values onto the job. No merging, no per-job cap check.
- If a cap is lowered later, existing targets keep their values until the client edits them. The platform made a promise when it accepted the target and keeps it. Jobs already submitted keep their snapshot too. If a cap must be lowered urgently (a target is overloading the system), an operator acts on that specific target.
- Per-job overrides of retry settings are not in v1. They would add a second source and a per-job cap check. If a client needs different behavior, they register another target. Overrides can be added later as optional fields without breaking anyone.

### Duplicate submissions: idempotency key

The problem: a client sends `POST /jobs`, the server saves the job, but the response is lost. The client cannot tell "the server never got it" from "the server did it but I did not hear back", so it retries. Without protection, a second job is created and the target is called twice.

Causes of retries: lost responses, client timeouts, load balancer or proxy resends, auto-retrying HTTP libraries, and users clicking twice.

The fix:
1. The client sends `Idempotency-Key` with `POST /jobs` and `POST /schedules`.
2. The key is stored in an `idempotency_key` column on the row.
3. A unique constraint on `(owner_id, idempotency_key)` lets the database reject a second insert with the same key.
4. The loser does not return an error. It finds the existing row and returns the same response as the first time, so the client cannot tell a retry from the original.

```sql
INSERT INTO jobs (...) VALUES (...)
ON CONFLICT (owner_id, idempotency_key) DO NOTHING
RETURNING id
```

If a row comes back, we created the job. If nothing comes back, the key existed: select the existing job and return it.

Details:
- The constraint uses values that are identical on every retry. `job_id` cannot be part of it: we generate it at insert, so a retry gets a new ID and no conflict would ever be seen. `owner_id` only scopes keys per client, so two clients cannot clash.
- Why the database and not an "exists?" check: check-then-insert is two steps, and a second request can slip in between (two nodes, or two threads on one node). The unique constraint is enforced inside the insert as one atomic step, so only one row can exist. The check is a shortcut for the common case; the constraint is the guarantee. A `HashMap` of seen keys in one node's memory cannot work, because another node cannot see it.
- Same key with a different body is a client bug. Return `422` or `409`, do not silently return the old job.
- Keys can expire with the job rows (same retention policy).
- `POST /targets` needs no key: the unique `(owner_id, name)` already rejects a retried registration.
- Schedules matter even more than jobs: a duplicate schedule keeps firing every day until someone notices.
- Retried requests may return `200` or repeat `201`. Pick one and document it. Returning the same response as the first time is simplest.

Timeouts and idempotency work together. Client timeout longer than server timeout, plus retries with backoff, lowers how often duplicates happen. But timeouts cannot tell the client the truth: a lost response, a crash after commit, a load balancer resend or a client restart all leave the client guessing (you cannot tell dead from slow). The key makes the remaining duplicates harmless. Timeouts lower the chance; the key removes the damage.

Two different protections, same technique:
- `Idempotency-Key` header: protects against a duplicate **submission** (client to us).
- Job ID sent to the target: protects against a duplicate **call** (us to the target).

### Response: `POST /jobs`

- Status `201 Created`.
- Body: `id`, `status` (usually `PENDING`), `run_at` (resolved to an actual time), `target`.
- The client needs `id` for everything later: status, attempts, cancel. The job runs outside the request, so the ID is its only handle.
- Optional: a `Location` header (`/jobs/42`).

### Response: `GET /jobs/{id}`

Return:
- `id`, `target`, `status`
- `run_at` (after a failed try, this shows the next retry time)
- `submitted_at`, `completed_at` (empty until finished)
- `attempts_made`, `max_attempts`
- `last_error` (short message from the latest failed try)

Do not return:
- `locked_by`, `locked_until`, and the fencing `attempt` value. These are internal to workers.
- The full try history. It can be long, so it lives in `GET /jobs/{id}/attempts`.

### Access control: 404 versus 403

- A client asks for a job that belongs to someone else: return **404**. With `403`, the client learns the job exists. With sequential IDs, a client could try 1, 2, 3... and map the platform's size and activity. `404` makes "not yours" look the same as "does not exist". Cost: a mistyped ID and a permission problem look alike. GitHub does the same for private repos.
- Use **403** when the client can already see the resource but is not allowed the action. Example: the owner of job 42 calls `POST /jobs/42/requeue`, which is operators only.

### Pagination (`GET /jobs?status=...`, `GET /jobs/{id}/attempts`)

Never return all rows at once. Two styles:

| | Offset | Cursor (keyset) |
|---|---|---|
| Client sends | `?limit=50&page=3` | `?limit=50&cursor=7000` |
| Query | `LIMIT 50 OFFSET 100` | `WHERE id < 7000 ... LIMIT 50` |
| New rows arrive between calls | rows shift: repeats or gaps | no effect |
| Deep pages | slow (database reads and discards skipped rows) | fast (index jumps to the start) |
| Jump to page 10 | yes | no, forward only |

Cursor query (the cursor is just the last `id` the client saw; with no cursor, leave out the `id < ?` line):

```sql
SELECT * FROM jobs
WHERE owner_id = ? AND status = 'DEAD' AND id < ?
ORDER BY id DESC
LIMIT ?
```

Rules:
- `limit` is a query parameter. The server applies a default (for example 50) and a platform maximum (for example 100), and cuts larger values down.
- The query asks for `limit + 1` rows. If `limit + 1` rows come back, the server returns `limit` rows and sets `next_cursor` to the `id` of the last returned row. If fewer come back, there is no `next_cursor`. This avoids a final empty page.
- IDs only go up as jobs are created, so sorting by `id` gives the same order as submission time, and the cursor can be the plain last `id`. If the sort column were something else (for example `submitted_at`), the cursor would need both values: `(submitted_at, id)`.
- Direction for v1: cursor, because new jobs arrive constantly while a client pages. Final details are settled at implementation.

## Module and Maven layout

One codebase, one deployable jar. The API and worker roles run the same jar, started with different Spring profiles.

### Modules

| Module | Holds | Depends on |
|---|---|---|
| `common` | `JobStatus`, `Job`, `RetryPolicy`, status-transition rules | nothing |
| `jobstore` | All table access: claim, finish, reset expired leases, insert jobs and schedules, attempts | `common` |
| `api` | REST controllers, request validation, idempotency-key handling | `jobstore`, `common` |
| `worker` | Claim loop, heartbeat, HTTP client that calls targets | `jobstore`, `common` |
| `scheduler` | Trigger thread: turns due schedules into jobs | `jobstore`, `common` |
| `recovery` | Cleaner: resets expired leases through `RetryPolicy`, retention deletes | `jobstore`, `common` |
| `app` | Spring Boot main class, profile config, builds the executable jar | all of the above |

```
parent pom
├── common      (no dependencies)
├── jobstore    -> common
├── api         -> jobstore, common
├── worker      -> jobstore, common
├── scheduler   -> jobstore, common
├── recovery    -> jobstore, common
└── app         -> all of the above  (builds mahakaal.jar)
```

### Rules

- Dependency arrows point one way, so there are no circles (a circle would not compile).
- The four role modules never depend on each other. They meet only in the database, through `jobstore`.
- Only `app` knows about every module, and nothing depends on `app`.

### Why all SQL lives in `jobstore`

- The fencing condition (`WHERE id = ? AND status = 'RUNNING' AND attempt = ?`) is written once. If several modules wrote it, one could get it wrong and break the safety guarantee.
- Transaction boundaries (claim plus `attempts` insert, finish plus `attempts` update) are kept in one place.
- A change to a column or index touches one module.
- Callers decide *why*, the store runs the query. `RetryPolicy` (in `common`) decides "retry or `DEAD`". The worker or cleaner passes that outcome to `jobstore`, which only writes it.
- Example methods: `claimNextJob(workerId)`, `markSucceeded(jobId, attempt)`, `resetExpiredLeases()`, `insertJob(...)`.

### Why `jobstore` depends on `common`

`jobstore` never calls the retry logic. It depends on `common` for the types that cross its boundary: `JobStatus` is an argument it writes to the `status` column, and `Job` is what `claimNextJob` returns. Types used by both caller and store must live where both can see them. The alternative is separate copies of each type in `jobstore` plus conversion code, which can go wrong.

### Jars

- Every module builds a small library jar (not runnable). They exist to separate code and enforce who may depend on whom.
- Only `app` builds the runnable jar. The Spring Boot Maven plugin packages it with the other module jars inside. This is the single file deployed.
- Deploying each module as its own service would be microservices. Not needed at these loads and with one Postgres.

### Spring Boot placement

- Spring Boot itself (main class, auto-configuration, packaging plugin) lives only in `app`.
- Library modules depend only on the plain Spring pieces they use (`spring-context`, `spring-tx`). Only `api` pulls in the web part.
- The worker is a Spring app too: it needs dependency injection,