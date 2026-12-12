# Phase 13 — Technology Deep Dive: Redis, Kafka, Docker, Kubernetes, CI

← [[Phase 12 - Failure Scenarios]] | Next: [[Phase 14 - Defence Interview]]

> **Rule for this note: verified status first, concepts second.** Everything marked ✅/❌ was checked by grepping the actual source, not the README.

---

## 13.0 The verdict table

| Technology | Dependency | Config | Code | Wired into a request path? | Verdict |
|---|---|---|---|---|---|
| **Redis** | ✅ `spring-boot-starter-data-redis` | ✅ host/port + `spring.cache.type=redis` | ✅ `RedisLockService`, `RateLimitService` | ❌ **never called** | **Present, disconnected** |
| **Redis caching** | ✅ | ✅ `spring.cache.type=redis` | ❌ no `@EnableCaching`, no `@Cacheable` | ❌ | **Not implemented** |
| **Kafka** | ✅ `spring-kafka` | ✅ bootstrap/acks/idempotence | ✅ 8 classes + 7 tables | ❌ **no producer writes, no outbox rows** | **Present, disconnected, and misconfigured** |
| **Docker (backend)** | — | ✅ multi-stage, layered, non-root | — | — | ✅ **Works** |
| **Docker (frontend)** | — | ❌ **`frontend/Dockerfile` does not exist** | — | — | ❌ **Broken** |
| **Docker Compose** | — | ✅ 5 services, healthchecks, volumes | — | — | ⚠️ **Fails on the frontend build** |
| **Kubernetes** | — | ✅ 9 manifests + kustomization | — | — | ⚠️ **Pods would be killed: `/actuator/health` returns 401** |
| **CI (GitHub Actions)** | — | ✅ 3 jobs | — | — | ⚠️ **backend `mvn test` needs a real DB; docker job needs the missing Dockerfile** |
| **Testcontainers** | ✅ dependency | ❌ no `@Container` in any test | — | — | ❌ **Declared, unused** |
| **Flyway/Liquibase** | ❌ | ❌ | ❌ | — | ❌ **Absent — `ddl-auto=update` instead** |
| **Spring Mail (SMTP)** | ✅ `starter-mail` | ✅ Gmail SMTP | ✅ `PasswordResetService` | ✅ **yes** | ✅ **Implemented** |
| **Actuator** | ✅ | ✅ `health,info` | — | — | ⚠️ health endpoint is auth-protected |
| **Message queue (other)** | ❌ | — | — | — | ❌ Absent |
| **Rate limiting** | — | — | ✅ class exists | ❌ | ❌ Not implemented (effectively) |
| **Caching** | — | — | ❌ | — | ❌ Absent |
| **Saga / distributed tx** | — | — | — | — | ❌ Absent (single monolith + 1 DB, so not needed yet) |

---

## 13.1 Redis — what is actually implemented

### 13.1.1 The concepts, bottom up

**A. Basic idea.** Redis is an in-memory key-value store with sub-millisecond operations, optional TTLs, and *atomic* single commands (plus Lua scripts for compound atomicity). It is a **separate process** — so using it means a network hop and a second failure domain.

**B. Why it exists.** Three jobs people give it: **caching** (avoid recomputing), **coordination** (locks, rate limiters, counters shared across replicas), and **queueing** (lists/streams).

**C. Analogy.** A whiteboard in the hallway: instantly readable by everyone, erasable after a while, but if the cleaner wipes it, the info is gone — it is not the filing cabinet (Postgres).

**D. Java foundation.** It's like a `ConcurrentHashMap<String,String>` that lives in another process. The Java API is `StringRedisTemplate` (Spring Data Redis) with `opsForValue()`, `opsForHash()`, `expire()`, `execute(script, keys, args)`.

### 13.1.2 The actual code: `RedisLockService`

```java
@Service
@RequiredArgsConstructor
public class RedisLockService {

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    @Value("${app.redis.lock-ttl-seconds:10}")
    private long defaultLockTtlSeconds;

    public String tryLock(String key) { return tryLock(key, Duration.ofSeconds(defaultLockTtlSeconds)); }

    public String tryLock(String key, Duration ttl) {
        String lockValue = UUID.randomUUID().toString();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, lockValue, ttl);
        return Boolean.TRUE.equals(acquired) ? lockValue : null;
    }

    public boolean releaseLock(String key, String lockValue) {
        if (lockValue == null) return false;
        Long result = redisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), lockValue);
        return result != null && result > 0;
    }
}
```

**Line by line, the engineering:**

1. `UUID.randomUUID()` as the value — the *owner token*. The lock is not just "key exists", it is "key exists AND I am the owner". Without this, client A whose TTL expired could delete client B's lock.
2. `setIfAbsent(key, value, ttl)` → Redis `SET key value NX PX <ms>`. **One atomic command**: it only sets if absent, and it always attaches the expiry. The expiry is the crash-safety property — if the holder dies, the lock self-releases instead of deadlocking the system forever.
3. `releaseLock` uses **Lua**, not `get` + `del`. Two commands would have a race: between your `get` (returns your own token) and your `del`, the key could expire and another client could acquire it — then your `del` removes *their* lock. Lua executes atomically on the Redis server, so the compare-and-delete cannot be interleaved. **This is the detail that shows you understand distributed locking**, and it's correct in this repo.
4. `defaultLockTtlSeconds` from `${app.redis.lock-ttl-seconds:10}` — property not defined in `application.properties`, so the default 10 s applies.

**Verified: no call sites.**
```
grep -rn "RedisLockService\|tryLock\|releaseLock" backend/src/main --include=*.java
→ only common/RedisLockService.java itself
```
`RedisLockServiceTest` (Mockito, mocked `StringRedisTemplate`) is the only consumer. So the *class* is tested, the *integration* is not.

### 13.1.3 What it would NOT be safe for (the advanced answer)

| Problem | Detail |
|---|---|
| **Not Redlock** | Single Redis instance, no quorum, no master-election protocol. On failover to a replica that hasn't received the `SET`, two clients can hold the "same" lock. |
| **TTL expiry mid-critical-section** | If the critical section outruns 10 s, the lock expires, another client acquires, and **both run concurrently**. This is the fundamental flaw of lease-based locking. |
| **The fix: fencing tokens** | The lock holder gets a monotonically increasing number; the guarded resource (DB) rejects any write bearing a lower fence than it has already seen. PostgreSQL row locks don't have this problem because a lock dies with its connection and the DB arbitrates. |
| **No wait/retry** | `tryLock` returns `null` immediately on contention. Every caller would need a backoff loop. Fine for "skip if busy", wrong for "wait your turn". |
| **Redis down** | `setIfAbsent` throws → the request fails. If you catch and continue, you've silently disabled the lock. That is the fail-open/fail-closed decision nobody wants to make at 2 a.m. |

**The honest interview answer** (memorise the shape):
> "There's a `RedisLockService` implementing `SET NX PX` with a UUID owner token and a Lua compare-and-delete release — the textbook naive distributed lock. It's unit-tested but not wired into any request path. The reason I didn't wire it is that PostgreSQL row locks are already the authoritative serialiser for escrow and account mutations, so adding Redis would create a second failure domain without improving correctness. If I needed cross-service coordination I'd come back to it with fencing tokens and a documented fail-open policy."

### 13.1.4 `RateLimitService` — the bug worth knowing

```java
public boolean isAllowed(String key, int maxRequests, Duration window) {
    Long count = redisTemplate.opsForValue().increment(key);
    if (count != null && count == 1L) {
        redisTemplate.expire(key, window);
    }
    return count != null && count <= maxRequests;
}
```
Concept: **fixed-window counter**. `INCR` returns the new value; if it's 1 (first hit), set the TTL.

Two real problems:
1. **`INCR` and `EXPIRE` are two commands.** If the process dies between them, the key exists with **no TTL** and the counter never resets → that user is rate-limited forever. Fix: use a Lua script, or `SET key 0 EX window NX` before the `INCR`, or `INCR` then `EXPIRE … NX` on *every* call (idempotent).
2. **Fixed windows allow 2× burst at the boundary** — 100 requests at 0:59 and 100 at 1:01 = 200 in two seconds. A sliding window (sorted set of timestamps) or a token bucket is the fix.
3. Not called anywhere, and not applied to login/forgot-password — where it matters most.

### 13.1.5 Redis caching — claimed but absent
```
spring.cache.type=redis        ← enables the CacheManager, nothing more
grep -rn "@EnableCaching|@Cacheable|@CacheEvict" src/main → ZERO results
```
So no method is cached. If you wanted a cache, the best candidates are:
- `User` lookups in `JwtAuthenticationFilter` (one per request) — TTL 30 s, evict on role change.
- `Account` lookups by number (every money operation) — but **caching a row you then lock is dangerous**; you'd cache only the id lookup, never the balance.

Concept to have ready: cache invalidation. A `@Cacheable` on account lookups with a 30 s TTL means a newly created account is invisible for 30 s → the escrow `findByAccountNumber` fails right after registration. **That's why you don't cache money-critical reads casually**, and it's a better answer than "I'd cache everything".

---

## 13.2 Kafka — the full picture and the honest status

### 13.2.1 Concepts, bottom up

**A. Basic idea.** Kafka is a distributed, append-only **log**. Producers append records to a *topic*; each topic is split into *partitions*; each record has an *offset*. Consumers read at their own pace and track their offset per *consumer group*. Records are not deleted on read — they expire by retention.

**B. Why it exists.** In a monolith, "notify the audit service" is a method call. The moment another service needs to react to an escrow release, a synchronous call couples availability (if the audit service is down, releases fail) and creates a distributed transaction problem. A durable log decouples them: publish once, let N consumers read independently, replay from an offset if a consumer bug is found.

**C. Analogy.** A newspaper archive. The publisher prints issues once; subscribers read at their own pace; a new subscriber can read old issues; you can re-read without affecting anyone else.

**D. Java foundation.** Think of a `List<Record>` that only grows, is shared across machines, and where your read position is a number you save. `KafkaTemplate.send()` is the producer; `@KafkaListener` is the consumer loop.

**Key vocabulary you must be able to define:**
- **Partition** — the unit of parallelism *and* ordering. Records with the same key always land in the same partition, so per-key order is guaranteed. `EscrowEventProducer.publish` uses `event.escrowId().toString()` as the key → **all events for one escrow are ordered**, which is exactly right.
- **Consumer group** — `revertpay-group`. Partitions are divided among group members, so scaling consumers scales throughput up to the partition count (3 here).
- **Offset** — the consumer's position. Committed by the container after processing (default) → **at-least-once delivery**, hence the need for idempotent consumers.
- **`acks=all`** — the producer waits for all in-sync replicas. Durability over latency.
- **`enable.idempotence=true`** — the broker dedupes producer retries using a sequence number, preventing duplicates from network retries.
- **Replication factor** — `app.kafka.replicas:1` default. With one replica there is no durability guarantee at all; `acks=all` is meaningless with RF=1. **Say this**: in compose/K8s the topic is created with `replicas=1` (single broker), so `acks=all` waits for exactly one copy.
- **DLT** — dead-letter topic for poison messages.

### 13.2.2 The actual code

`KafkaConfig` — declares topics and an error handler:
```java
@Bean public NewTopic escrowEventsTopic() {
    return TopicBuilder.name(EscrowEventProducer.TOPIC).partitions(partitions).replicas(replicas).build();
}
@Bean public NewTopic escrowEventsDltTopic() {
    return TopicBuilder.name(EscrowEventProducer.TOPIC + ".DLT").partitions(partitions).replicas(replicas).build();
}
@Bean public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String,Object> kafkaTemplate) {
    DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate);
    return new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 3L));
}
```
Partitions/replicas come from `app.kafka.partitions:3` / `app.kafka.replicas:1`.

`EscrowEvent` — the contract:
```java
public record EscrowEvent(UUID eventId, int schemaVersion, UUID escrowId, String eventType,
                          UUID buyerId, UUID sellerId, BigDecimal amount, Instant occurredAt) {}
```
`schemaVersion` shows intent to evolve the event. **But `escrowId`/`buyerId`/`sellerId` are `UUID` while the domain uses `Long` ids.** A consumer could not join this event back to `escrow_transaction.id`. That's a schema/domain mismatch, not a style nit.

`EscrowEventProducer`:
```java
public static final String TOPIC = "revertpay.escrow.events";
public void publish(EscrowEvent event) {
    log.info("Publishing escrow event {} for escrowId={}", event.eventType(), event.escrowId());
    kafkaTemplate.send(TOPIC, event.escrowId().toString(), event);
}
```
Never called. Grep confirms the only reference is `KafkaConfig` (for the topic name) and the consumer (for the topic name).

`EscrowEventConsumer`:
```java
@KafkaListener(topics = EscrowEventProducer.TOPIC, groupId = "revertpay-group")
@Transactional
public void consume(EscrowEvent event) {
    if (event.eventId() != null && processedEventRepository.existsById(event.eventId())) {
        log.debug("Skipping duplicate event {}", event.eventId());
        return;
    }
    AuditLog auditLog = new AuditLog();
    auditLog.setEventId(event.eventId());
    auditLog.setEventType(event.eventType());
    auditLog.setAggregateId(event.escrowId().toString());
    auditLogRepository.save(auditLog);
    if (event.eventId() != null) processedEventRepository.save(new ProcessedEvent(event.eventId(), Instant.now()));
}
```
The **idempotent consumer** pattern: at-least-once delivery + a dedupe table keyed by `eventId` (the PK of `processed_event`) ⇒ effectively-once side effects. Both writes are in one transaction, so the audit row and the dedupe marker commit together.

**Subtle flaw:** `existsById` then `save` is a check-then-act **race** — two threads (or a rebalance redelivery) could both pass and both insert. The PK on `processed_event` would then throw on the second insert and roll the whole consume back, which Kafka would retry forever. The correct pattern is to attempt the insert and catch the duplicate-key violation, treating it as "already processed".

`OutboxPublisher` — the transactional outbox poller:
```java
@Scheduled(fixedDelay = 2000) @Transactional
public void publishPendingEvents() {
    List<OutboxEvent> pending = outboxEventRepository.findPendingForUpdateSkipLocked();
    for (OutboxEvent event : pending) {
        try {
            kafkaTemplate.send(EscrowEventProducer.TOPIC, event.getAggregateId(), event.getPayload()).get();
            event.setStatus("PUBLISHED"); event.setPublishedAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) { log.error("Failed to publish outbox event {}: {}", event.getId(), e.getMessage()); }
    }
}
```
`OutboxEventRepository`:
```java
@Query(value = "SELECT * FROM outbox_event WHERE status='PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED", nativeQuery = true)
List<OutboxEvent> findPendingForUpdateSkipLocked();
```

### 13.2.3 Why the pipeline cannot work today — five verified reasons

1. **Nothing writes `outbox_event`.** No `new OutboxEvent(...)`, no `outboxEventRepository.save(...)` in `src/main`. The poller always finds zero rows.
2. **`EscrowEventProducer.publish` has no callers.** So even the direct path is dead.
3. **`EscrowEvent` ids are `UUID`; the domain uses `Long`.** Schema mismatch.
4. **No serializer/deserializer configuration.** `application.properties` sets only `bootstrap-servers`, `group-id`, `auto-offset-reset`, `acks`, `enable.idempotence`. With `KafkaTemplate<String,Object>` and a `EscrowEvent` listener, Spring Boot's defaults would try `StringSerializer` for the value and `StringDeserializer` on the consumer side → `ClassCastException` / deserialization failure. It needs:
   ```properties
   spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer
   spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.JsonDeserializer
   spring.kafka.consumer.properties.spring.json.trusted.packages=com.revertpay.kafka
   spring.kafka.consumer.properties.spring.json.value.default.type=com.revertpay.kafka.EscrowEvent
   ```
5. **`kafkaTemplate.send(...).get()` blocks inside a transaction** that holds `FOR UPDATE SKIP LOCKED` row locks. Even if wired, a slow broker would hold DB locks and one Hikari connection for the Kafka round-trip.

### 13.2.4 What *is* correct and worth claiming
- `FOR UPDATE SKIP LOCKED` for the claim query — the canonical multi-worker pattern.
- `acks=all` + `enable.idempotence=true` — durability + no duplicate-on-retry.
- DLT + `FixedBackOff(1000, 3)` — poison-message handling.
- Consumer dedupe via a PK table.
- Per-escrow partition key → ordering per aggregate.
- `schemaVersion` in the event.

That's a genuinely well-informed *design*. The gap is wiring, and the honest phrasing is: **"the mechanics are implemented and unit-tested; the integration is not closed, and I know the five specific things blocking it."**

### 13.2.5 The outbox concept, in interview form
> **Q: Why not publish to Kafka right after the DB commit?**
> "Two systems, one atomicity problem. If I commit then publish, a crash in between loses the event. If I publish inside the transaction and the transaction rolls back, I've published a lie. The outbox puts the event row in the *same* transaction as the business change — Postgres guarantees both or neither. A separate poller reads `PENDING` rows with `SKIP LOCKED`, publishes, and marks them. That gives at-least-once delivery with a retry loop I own, and the consumer dedupes on `eventId` to make it effectively-once."

> **Follow-up: is the outbox exactly-once?** No — nothing in a distributed system is. It's at-least-once publish + idempotent consume = effectively-once *effects*. That's the correct framing.

---

## 13.3 Docker — verified configuration

### 13.3.1 `backend/Dockerfile` — a genuinely good multi-stage build

```dockerfile
FROM maven:3.9.9-eclipse-temurin-25 AS build
WORKDIR /app
COPY backend/pom.xml ./pom.xml
RUN mvn dependency:go-offline -B            # ← cached layer: only re-runs when pom changes
COPY backend/src ./src
RUN mvn package -DskipTests -B
RUN java -Djarmode=tools -jar target/*.jar extract --layers --destination extracted

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
RUN apk add --no-cache curl && addgroup -S appgroup && adduser -S appuser -G appgroup
COPY --from=build /app/extracted/dependencies/ ./
COPY --from=build /app/extracted/spring-boot-loader/ ./
COPY --from=build /app/extracted/snapshot-dependencies/ ./
COPY --from=build /app/extracted/application/ ./
USER appuser
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD curl -f http://localhost:8080/actuator/health || exit 1
ENTRYPOINT ["java","-XX:+UseContainerSupport","-XX:MaxRAMPercentage=75.0","org.springframework.boot.loader.launch.JarLauncher"]
```

Every decision here is defensible and you should be able to name them:

| Technique | Why |
|---|---|
| **Two stages** | The JDK + Maven + `~/.m2` (hundreds of MB) never reach the runtime image. Final image is a JRE + your jar. |
| **`pom.xml` copied before `src`** | Docker caches layers per instruction. `dependency:go-offline` only re-runs when the POM changes; editing a `.java` file reuses the cached dependency layer. This is the single biggest CI speed win. |
| **`extract --layers`** (Spring Boot's layered jar) | `dependencies` (rarely changes) / `spring-boot-loader` / `snapshot-dependencies` / `application` (changes every build) become separate COPY layers, so a code change only re-pushes the small `application` layer to the registry. |
| **`-DskipTests` in the image build** | Tests run in a dedicated CI job; a release image shouldn't depend on a DB being available. |
| **`USER appuser` (non-root)** | Container escape with root is far worse. Also required by most cluster security policies (`runAsNonRoot`). |
| **`apk add curl`** | Needed for the `HEALTHCHECK` — a real reason to keep curl in a minimal image (or use a static wget/busybox). |
| **`UseContainerSupport` + `MaxRAMPercentage=75`** | The JVM reads the cgroup limit, not host RAM (default since JDK 10+, explicit here). 75% leaves room for metaspace/thread stacks; the K8s limit is 1Gi so heap ≈ 768 MB. |
| **`JarLauncher`** | With an extracted layered jar you launch the loader, not `-jar app.jar`. |
| **`HEALTHCHECK`** | Docker-level liveness. Note: it hits an endpoint that currently returns **401** (see 13.5), so the container would be marked `unhealthy` after 30 s. |

**Missing / worth noting:** no `.dockerignore` awareness beyond `backend/.dockerignore` (context is the repo root, so `COPY backend/src ./src` is correct); no `ARG`/version pinning of the app artifact; no `tini`/`--init` (Spring handles SIGTERM gracefully, so acceptable); no JVM GC flags (fine, let the defaults or `-XX:+UseZGC` in a bigger environment do the work).

### 13.3.2 `frontend/Dockerfile` — **does not exist**

`docker-compose.yml` and `.github/workflows/ci.yml` both reference `frontend/Dockerfile`. Neither directory listing nor `find` shows the file. Consequences:

- `docker compose up --build` → **fails** at the `frontend` service.
- The CI `docker` job → **fails** on `docker build -f frontend/Dockerfile`.

The intended shape (for the notes; not present in the repo):
```dockerfile
FROM node:22-alpine AS build
WORKDIR /app
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/ .
RUN npm run build

FROM nginx:1.27-alpine
COPY --from=build /app/dist /usr/share/nginx/html
COPY frontend/nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 80
```
and `nginx.conf` must serve `index.html` for unknown paths (SPA fallback, so `/reset-password` works) **and** proxy `/api` to the backend — otherwise the browser calls `http://localhost:8080` from the container-served page, hitting CORS and a non-existent host:
```nginx
server {
  listen 80;
  root /usr/share/nginx/html;
  location /api/ { proxy_pass http://backend:8080; }
  location / { try_files $uri $uri/ /index.html; }
}
```
The `try_files … /index.html` line is critical and easy to miss: `App.jsx` reads `window.location.pathname === "/reset-password"`, so without SPA fallback a password-reset link served by Nginx returns a 404 page and the reset flow is unreachable in the Docker deployment.

### 13.3.3 `docker-compose.yml` — verified services

| Service | Image | Ports | Healthcheck | Notes |
|---|---|---|---|---|
| `postgres` | `postgres:16-alpine` | 5432 | `pg_isready` | named volume `postgres_data` |
| `redis` | `redis:7-alpine` | 6379 | `redis-cli ping` | volume `redis_data`; **no `--appendonly yes`**, so Redis loses everything on restart (fine for locks, not for reliability assumptions) |
| `kafka` | `apache/kafka:3.9.0` | 9092 | `kafka-topics.sh --list` | **KRaft mode** (`KAFKA_PROCESS_ROLES: broker,controller`, `CONTROLLER_QUORUM_VOTERS`), no ZooKeeper. `ADVERTISED_LISTENERS: PLAINTEXT://kafka:9092` |
| `backend` | built from `backend/Dockerfile` | 8080 | image HEALTHCHECK | `depends_on` all three with `condition: service_healthy` |
| `frontend` | built from **missing** `frontend/Dockerfile` | 3000:80 | — | blocks the whole stack |

**Two subtleties worth knowing:**
1. `KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://kafka:9092` while the host port is published as `9092:9092`. A client **outside** Docker (your IDE) connecting to `localhost:9092` gets bootstrap metadata pointing at `kafka:9092`, which doesn't resolve → it hangs. That's the classic "works in compose, not from the host" Kafka issue. Fix: two listeners (`PLAINTEXT://kafka:9092` for containers + `EXTERNAL://localhost:9092` advertised as `localhost:9092`).
2. `depends_on: condition: service_healthy` only orders *startup*. It does not restart `backend` if `postgres` dies later. Real resilience needs connection-pool retry and readiness probes (which is what K8s is for).

### 13.3.4 Docker concepts you should be able to define
- **Image vs container vs layer.** An image is an immutable stack of layers; a container is a running image plus a writable layer. Layers are cached and shared; that's why instruction order matters.
- **Build context.** `context: .` sends the *whole repo* to the daemon — hence `COPY backend/...` paths and `.dockerignore` files. A big context slows every build.
- **Volume vs bind mount.** Named volumes (`postgres_data`) are managed by Docker and survive `down`; bind mounts map a host directory (dev only).
- **Healthcheck vs readiness.** Docker health = "is the process alive and answering"; readiness = "should traffic hit it". K8s has both; compose only has health.
- **PID 1 / signal handling.** `java` as PID 1 without `--init` can ignore SIGTERM's default behaviour; the Spring Boot launcher registers a shutdown hook, so `SIGTERM` → graceful shutdown. Good enough here.
- **Image size.** JRE-alpine + layered jar ≈ 200 MB; a naive `FROM openjdk` + fat jar ≈ 500 MB+.

---

## 13.4 Kubernetes — 9 manifests, one fatal problem

### What's there
```
k8s/namespace.yaml      Namespace revertpay
k8s/configmap.yaml      DB_URL, REDIS_HOST, REDIS_PORT, KAFKA_BOOTSTRAP_SERVERS, APP_FRONTEND_URL
k8s/secret.yaml         DB_USERNAME, DB_PASSWORD, JWT_SECRET, APP_PASSWORD, MAIL_*,  (stringData, plaintext!)
k8s/postgres.yaml       StatefulSet + headless Service + volumeClaimTemplates 5Gi
k8s/redis.yaml          Deployment + Service
k8s/kafka.yaml          Deployment + Service (KRaft single node)
k8s/backend.yaml        Deployment(2 replicas, RollingUpdate 0/1) + Service + HPA(2–6, CPU 70%)
k8s/frontend.yaml       Deployment + Service(ClusterIP) + Ingress(/api → backend, / → frontend)
k8s/kustomization.yaml  ties them together, sets namespace
```

### Verified problems

**1. FATAL — the health probes will fail and the pods will be killed.**
```yaml
readinessProbe: { httpGet: { path: /actuator/health, port: 8080 } }
livenessProbe:  { httpGet: { path: /actuator/health, port: 8080 } }
```
but `SecurityConfig` permits only `/api/auth/{register,login,forgot-password,reset-password}` and requires `authenticated()` for **everything else, including `/actuator/health`**. So the probe gets **401** → readiness never passes → the Service has no endpoints → **every request 502**; liveness fails → the kubelet **restarts the container in a loop**. The fix is one line:
```java
.requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
```
(The same bug affects the Dockerfile `HEALTHCHECK`, which is why the backend container is permanently `unhealthy`.)

**2. `APP_USERNAME` is referenced by properties but absent from the ConfigMap/Secret** → `${APP_USERNAME:revertpay}` falls back to the default; harmless, but the intent is unclear.

**3. Secrets are committed in plaintext `stringData`** — "replace_me" placeholders in git. Acceptable as a template *only if* it's clearly a template; ideally use `SealedSecret`/`ExternalSecret` or document "kubectl create secret".

**4. Two backends, two schedulers, no leader election.** `replicas: 2` + `@Scheduled` in both → doubled scheduler work (correct outcome thanks to row locks, wasted queries and lock contention). Needs ShedLock or a CronJob.

**5. `ddl-auto=update` in a `StatefulSet` with `replicas: 2`** → both pods run schema migration concurrently at startup. Hibernate's `update` is not safe under concurrency; it can produce duplicate-column errors on a fresh install. This is a real reason to have Flyway with a lock (Flyway uses a lock table).

**6. `HPA` on CPU with `requests: 250m, limits: 1000m`** — HPA targets 70% of *request* (175m), so it scales up readily. Fine, but with a 1 GiB memory limit and an unindexed `calculateBalance` loading aggregate scans, CPU is not the constraint — DB time is. HPA won't help a database-bound app.

**7. Ingress routes `/api` → backend and `/` → frontend.** So the frontend must call **relative** `/api/...` — which it does (`services/api.js`). ✅ That's the one deployment detail the frontend got right by design.

**8. No `NetworkPolicy`, no `resources` on postgres/redis/kafka, no PodDisruptionBudget, no `securityContext` (`runAsNonRoot`, `readOnlyRootFilesystem`).** Standard production hardening, absent.

### K8s concepts to define
- **Pod / Deployment / StatefulSet.** Pods are ephemeral; a Deployment manages stateless replicas (RandomPodName); a StatefulSet gives stable identity + per-pod PVCs (postgres needs this).
- **Service / ClusterIP.** `backend` Service gives one DNS name over 2 pods. `postgres` needs a *headless* Service (`clusterIP: None`) for a StatefulSet — **the manifest declares `serviceName: postgres` but the Service is not headless**, which is technically incorrect for a StatefulSet's stable network identity (it still works for a single replica).
- **Ingress.** L7 HTTP routing into the cluster; requires an ingress controller (nginx) that isn't installed here.
- **Probes.** readiness gates traffic; liveness triggers restart; startup (absent here) protects a slow boot — relevant because Spring Boot + Hibernate schema update can take >20 s, and the `initialDelaySeconds` values (20/30) are the crude substitute.
- **ConfigMap vs Secret.** Secrets are only base64 in etcd by default, not encrypted at rest unless configured; RBAC + encryption-provider is the real protection.
- **HPA.** Scales replicas on metrics; needs `metrics-server`.
- **Limits vs requests.** requests = scheduling guarantee; limits = hard cap (CPU throttles, memory OOMKills).

---

## 13.5 Testing — what exists, and the one structural gap

### Inventory (verified)
34 `@Test` methods across 14 classes; **7 `@SpringBootTest`** (need a real DB); 4 pure-Mockito unit test classes; 2 fully commented-out test files (`EscrowRepositoryTest`, `UserRepositoryTest`).

| Test | Style | What it proves |
|---|---|---|
| `EscrowTransitionServiceTest` | pure unit, exhaustive | all 81 from/to pairs; exactly the legal ones pass |
| `EscrowSchedulerTest` | Mockito | scheduler triggers release, skips when empty, **continues after one failure** |
| `EscrowConfirmationFlowTest` | Mockito + `@InjectMocks` | confirm/fund happy paths |
| `EscrowAutoReleaseTest` | `@SpringBootTest` + `TransactionTemplate` | overdue SHIPPED releases once |
| `EscrowAutoReleaseConcurrencyTest` | `@SpringBootTest` + executor | confirm vs auto-release → one payment |
| `EscrowConcurrentReleaseTest` | `@SpringBootTest` + executor | N concurrent releases → one ledger pair |
| `LedgerIntegrityTest` | `@SpringBootTest` | one debit + one credit, equal amounts |
| `LedgerServiceRollbackTest` | `@SpringBootTest` | rollback removes entries |
| `ResourceOwnershipServiceTest` | Mockito | buyer/seller/stranger ownership matrix |
| `PasswordEncoderTest` | pure unit | Argon2 salts are unique, verify works |
| `RedisLockServiceTest` | Mockito (mock Redis) | acquire/release semantics |
| `EscrowEventConsumerTest` | Mockito | dedupe: first consume writes, second skips |

### The gap: no test profile, no Testcontainers
`testcontainers` and `spring-boot-testcontainers` are **dependencies**, but:
- `backend/src/test/resources/` **does not exist** — no `application-test.properties`.
- Zero `@Container` / `PostgreSQLContainer` / `KafkaContainer` annotations.
- Zero `@ActiveProfiles`.

Therefore the 7 `@SpringBootTest` classes use `src/main/resources/application.properties`, requiring `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET` as **environment variables**. On a clean machine (and in the CI job that just runs `mvn test` with no services), the context fails to start → **the backend CI job fails**. The dependency is declared for a pattern that was never implemented.

**The fix (this is a great "what would you do next" answer):**
```java
@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class EscrowAutoReleaseTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    // @ServiceConnection auto-wires spring.datasource.* from the container
}
```
plus a `src/test/resources/application-test.properties` with `spring.kafka.listener.auto-startup=false`, a dummy `jwt.secret`, and `spring.mail.host=localhost`. Then CI needs no services block and the tests are hermetic.

Also missing: `EscrowController`/`AuthController` **slice tests** (`@WebMvcTest`) — there is no test that asserts HTTP status codes, so the 500-instead-of-409/404/401 problems in Phase 3 are **invisible to the test suite**. That's the single most valuable test to add.

Also: **JaCoCo gate at 70% line coverage** on `verify` (`jacoco-check`). Note `mvn test` does *not* trigger `verify`, and CI runs `mvn test` — so **the coverage gate never runs in CI**.

---

## 13.6 CI/CD — verified pipeline

```yaml
on: push: branches ["**"] ; pull_request: branches ["main"]
jobs:
  backend:  setup-java 25 (temurin, maven cache) → mvn -f backend/pom.xml test → upload jacoco artifact
  frontend: setup-node 22 (npm cache) → npm ci → npm run lint → npm run build
  docker:   needs [backend, frontend] → docker build backend → docker build frontend
```
Issues:
1. Backend job has **no Postgres/Redis/Kafka services** and no test profile → context startup failure.
2. `docker` job builds `frontend/Dockerfile`, which **doesn't exist** → guaranteed red.
3. `mvn test` ≠ `mvn verify` → the JaCoCo 70% gate is skipped; the uploaded report is informational only.
4. `on: push: ["**"]` also builds docs/README branches.
5. No image push/registry, no tag, no deploy job — it's a *build* pipeline, not CI/CD. Say "CI, not CD".
6. No `concurrency` group to cancel superseded runs.

---

## 13.7 The version note you should be ready for

`pom.xml` declares `spring-boot-starter-parent: 4.1.1` and `<java.version>25</java.version>`, and the security handlers import `tools.jackson.databind.ObjectMapper` — **Jackson 3's package** (Jackson 2 was `com.fasterxml.jackson`). `User` still imports `com.fasterxml.jackson.annotation.JsonIgnore` (Jackson 3 keeps the annotations package for compatibility). If an interviewer asks about versions, the safe, true answer is: *"Spring Boot 4 on Java 25 with Jackson 3 — very new; the app builds and the code reflects the Jackson 3 package move in the security handlers."* If your environment can't resolve 4.1.1, that's a real build risk worth flagging rather than hiding.

---

## 13.8 One-paragraph answers for each technology

**Redis** — *"Dependency, config, and a `RedisLockService` using `SET NX PX` with a UUID owner and a Lua compare-and-delete, plus a `RateLimitService` fixed-window counter. Both are unit-tested and neither is called from a request path, and the cache manager is enabled with no `@Cacheable` anywhere. So: implemented as a demonstration of the pattern, disconnected from the running system, and I can explain the fencing-token and `INCR`/`EXPIRE` atomicity problems in both."*

**Kafka** — *"Producer, consumer, topic/DLT declarations, a DLT error handler, a `processed_event` dedupe table, and a transactional-outbox poller using `FOR UPDATE SKIP LOCKED`. The outbox is never written and the producer has no callers, so the pipeline is inert; also the event schema uses UUIDs where the domain uses Longs, and there's no JSON serializer configured. What I can defend is the design: outbox in the same transaction, `SKIP LOCKED` claim, `acks=all` + idempotent producer, at-least-once delivery, idempotent consumer."*

**Docker** — *"A two-stage backend image: Maven build, Spring Boot layered-jar extraction, JRE-alpine runtime, non-root user, container-aware heap at 75% of the limit, curl healthcheck. The frontend Dockerfile is missing even though compose and CI reference it, so the frontend image doesn't build — that's the top of my infra backlog, and it needs an nginx SPA fallback plus a `/api` proxy."*

**Kubernetes** — *"Namespace, ConfigMap, Secret, Postgres StatefulSet with a 5Gi PVC, Redis, single-node KRaft Kafka, a 2-replica backend with a rolling update strategy and an HPA, frontend + Ingress. The blocker is that `/actuator/health` isn't in the `permitAll` list, so both probes get 401 and the pods are killed — a one-line fix. Beyond that: no leader election for the schedulers, no migrations under a lock, no NetworkPolicy."*

**CI** — *"Three jobs: backend `mvn test` with a Maven cache, frontend `npm ci` + lint + build, then Docker builds. It's currently red for two concrete reasons: no test profile or Testcontainers wiring, so the Spring contexts can't start without a live database; and the Docker job builds a frontend Dockerfile that doesn't exist. It's also a build pipeline, not a delivery one — no registry push, no deploy, and the JaCoCo gate doesn't run because CI stops at `test`, not `verify`."*

---

## Phase 13 completion checklist

- [ ] I can state the verified status of Redis, Kafka, Docker, K8s, CI in one sentence each.
- [ ] I can explain `SET NX PX` + Lua compare-and-delete and why the Lua script is necessary.
- [ ] I can explain fencing tokens and the TTL-expiry flaw.
- [ ] I can name the `INCR`/`EXPIRE` atomicity bug and the fixed-window burst problem.
- [ ] I can explain the outbox pattern, `SKIP LOCKED`, `acks=all`, and idempotent consume.
- [ ] I can list all 5 reasons the Kafka pipeline can't work today.
- [ ] I can explain every line of the backend Dockerfile's technique choices.
- [ ] I know the frontend Dockerfile is missing and what nginx needs (`try_files` + `/api` proxy).
- [ ] I know `/actuator/health` returns 401 and why that kills the K8s pods.
- [ ] I can explain why `mvn test` fails on a clean machine and the Testcontainers fix.
- [ ] I can explain why HPA doesn't help a DB-bound app.

**Next:** [[Phase 14 - Defence Interview]] → then [[Revision Sheet]] and [[Weakness Register]]
