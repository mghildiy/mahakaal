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