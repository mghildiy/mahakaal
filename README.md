export JAVA_HOME=$(/usr/libexec/java_home -v 25)
java -version

# Job scheduler

A job scheduler service that accepts jobs, runs them reliably at the right time on a pool of workers, 
and survives crashes. Several instances of the app run together against one shared database.

## Functional requirements (v1):

- Submit a job: with a type, a payload, and a schedule.
- Schedule types:
  - run immediately
  - run once at a given time
  - recurring (cron expression)
- Execute jobs: workers pick up due jobs and run the handler registered for that job type.
- Job states: track each job (pending, running, succeeded, failed, dead, cancelled).
- Retries: a failed job is retried with backoff, up to a max attempts limit, then goes to a dead state.
- Query and control: get job status, list jobs, cancel a job, view attempt history.
- Crash recovery: if a worker dies mid-job, another worker picks the job up.
- No duplicate runs: a due job is claimed by only one worker at a time, even with several app instances.

Example job types: 
"send email", "generate report", "call webhook". 
The handlers will be simple stand-ins, since the interesting part is the scheduling machinery, not what a job does.

## Roadmap:

- Scope and requirements (done)
- Components (done, now to be built as Maven modules)
- Non-functional requirements (next)
- Domain model
- High-level architecture
- Data model
- API design
- Key flows
- Distributed and concurrency design
- Maven module layout and dependency rules
- LLD: classes and design patterns


## HLD 
The big picture. What components the system is made of and how they talk to each other.

- Components and services, how they connect
- technology decisions
- infrastructure decisions: containers or nto, kubernetes or not, cahces, queues
- who owns what data
- Scale, data consistency, delivery guarantees, failure handling, trade-offs
- Output: boxes-and-arrows diagram, data flow, technology choices


### System design template (HLD)

Try to find what will break, and how to fix it. Boxes and arrows are the easy part.

#### The steps

1. **Clarify requirements.** Functional (what it does) and non-functional (scale, latency, delivery guarantee, durability, availability).
   *Scheduler: jobs, schedules, retries; at-least-once; start within 1-2 s.*
2. **Estimate load.** Rate, volume, storage, burst shape, job duration mix.
   Formula: `workers = Σ(count × duration) ÷ window × headroom`
   *Scheduler: 100 jobs/s peak, ~20 GB, ~700 concurrent jobs at the monthly peak.*
3. **Core entities and API.** The nouns, and what clients can do.
   *Scheduler: Job, Target, Attempt; submit, batch, status, cancel.*
4. **Components and boundaries.** Split where scaling or failure profiles differ.
   *Scheduler: API tier and worker tier.*
5. **Data model and ownership.** Which store, who owns what, what is the source of truth.
   *Scheduler: Postgres; `jobstore` is the only gatekeeper.*
6. **Interaction style.** Pull or push, sync or async, queue or DB.
   *Scheduler: workers pull from the DB.*
7. **Walk the key flows.** Submit, run, fail, retry, crash.
8. **Break it on purpose.** For every component, run the failure checklist below. Most of the score comes from here.
9. **State trade-offs and evolution.** What you rejected and why, and what you would add at 10x scale.

#### Failure checklist

| What can go wrong | Standard fix | In the scheduler |
|---|---|---|
| Two actors take the same work | Atomic claim, row lock | `FOR UPDATE SKIP LOCKED` |
| Actors queue behind one lock | Skip locked rows, partition the work | `SKIP LOCKED` |
| Owner dies holding work | Lease with expiry, plus a cleaner | `locked_until`, sweeper thread |
| Owner is slow, not dead | Heartbeat to extend the lease | periodic `locked_until` update |
| Stale owner wakes up and writes | Fencing token, ownership check on every write | `attempt` number |
| Work runs twice | Idempotency key, same across retries | job ID as `Idempotency-Key` |
| Two stores must agree (dual write) | One source of truth, or outbox pattern | Postgres only, no Kafka |
| Overload | Pull model, bounded queues, limits, rate limiting | pull, max batch size |
| Retry storms | Backoff plus jitter, max attempts, dead state | `DEAD` status |
| Slow downstream eats all threads | Timeouts, per-target limits, bulkheads | Semaphore per target |
| Polling when idle | Backoff, longer intervals, one poller per node | worker poll design |
| Something must happen once | Leader election (lease or advisory lock) | cron trigger |
| Something is safe to repeat | Let everyone do it | the cleaner |
| Secrets leak | Store references, not secrets | Vault path in target registration |
| Can't see what's wrong | Metrics, logs with IDs, health checks | Actuator, job ID on every log line |

#### Rules of thumb

- Name the guarantee first, then the mechanism. "I need an exclusive claim" comes before "so I'd use SKIP LOCKED".
- Exactly-once doesn't exist. Build at-least-once plus idempotency.
- Pull beats push when consumers have uneven capacity.
- You can't tell dead from slow. Use leases with timeouts, never "ask and trust".
- Use the simplest store that meets the numbers. Add Kafka or Redis only if you can name the bottleneck it removes.
- Safe to repeat means everyone does it. Must happen once means elect a leader.
- Separate tiers when their scaling profiles differ.
- Pick a different language or technology only if you can name the bottleneck it removes.
- A lock guards the database. Idempotency guards the outside world.
- System decides hard limits on value slike timeout, retries attempts, backoff, jitter, retry window. 
  Clients have to respect it, else request is rejected, and client is communicated during job submission or other stage.

## LLD
The inside of one component. How the code is actually structured.

- Classes, interfaces, methods, relationships
- technology decisions that impact that component, like language, libraries
- Design patterns, SOLID
- Output: class diagram, method signatures, code structure