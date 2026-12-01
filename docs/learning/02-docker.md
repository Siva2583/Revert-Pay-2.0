# 02 — Docker: reproducible RevertPay environments

> “It works on my laptop” means the application and its environment were tested as a single accidental bundle. A teammate's JDK, PostgreSQL version, environment variables, filesystem, and startup order differ. Docker packages a controlled runtime boundary; it does not make software correct or databases highly available.

## Reality check

The repository has `backend/pom.xml`, `backend/src/main/resources/application.properties`, `.env.example`, and `.gitignore` rules excluding `.env`. The application expects `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`, `APP_PASSWORD`, and mail settings. No backend Dockerfile, `.dockerignore`, or Compose file exists in the inspected checkout. Consequently there is no existing Dockerfile to explain instruction-by-instruction and no verified local service/port mapping. Everything below that creates container assets is explicitly a proposed lab design, not a description of current infrastructure.

## Image, container, layers, build context

An **image** is an immutable, layered filesystem plus metadata; a **container** is a running process with an isolated view of that filesystem, network namespace, and resource controls. A **registry** stores and distributes images. A Dockerfile is a recipe. The build context is the set of files sent to the builder; a careless root context can upload `.git`, frontend `node_modules`, build outputs, and secrets even if the Dockerfile never copies them. Image layers are cached by instruction and inputs: stable dependency resolution should happen before frequently changing source copies.

Proposed `backend/Dockerfile` for this Maven project (Java 25 is declared in `backend/pom.xml`; choose a JDK 25 image available in your environment and pin a digest for production):

```dockerfile
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package
FROM eclipse-temurin:25-jre
WORKDIR /app
RUN useradd --system --uid 10001 appuser
COPY --from=build /workspace/target/*.jar /app/app.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/app.jar"]
```

The first stage contains Maven and compiler but the runtime stage contains only a JRE and executable jar. Copying `pom.xml` before source allows dependency cache reuse when only Java files change. `dependency:go-offline` may not resolve every dynamically selected plugin artifact; validate the actual build. The wildcard assumes one packaged jar; ensure there is no original/non-executable jar ambiguity. Spring Boot layered jars can improve cache reuse further, but need deliberate extraction/buildpack configuration. Build and test first; do not treat this sample as a verified production image.

Add a proposed `backend/.dockerignore`:

```text
.git
**/target
.env
.env.*
!.env.example
*.log
```

If building from repository root, also exclude `frontend/node_modules`, frontend build output, and unnecessary docs/assets. Never bake passwords or JWT signing secrets into `ARG`, `ENV`, layers, or the image. Environment variables are convenient configuration, not a complete secret-management system; use deployment secret injection and limit visibility.

## Runtime safety: identity, health, memory

Non-root execution limits damage from a process compromise. A read-only root filesystem is useful where the app writes no files; provide explicit writable tmp volumes if required. A Docker `HEALTHCHECK` can report a health state, but the engine does not universally restart an unhealthy container by itself—restart policy reacts to process exit. A health endpoint must be implemented/configured; this repository currently has no Actuator dependency or health endpoint evidenced in the inspected POM.

The JVM runs inside a memory limit. Modern JVMs are container-aware, but total process memory is more than heap: metaspace, thread stacks, direct buffers, JIT, native libraries, and agent overhead count. If a container limit is 512 MiB, setting `-Xmx512m` leaves no room for those allocations and risks OOMKilled. Set heap with headroom, observe real resident memory, and use container-aware flags such as `-XX:MaxRAMPercentage` only with measured limits. Kubernetes/Docker OOM kill is not a Java `OutOfMemoryError` guarantee; the kernel may terminate the process without Java handling it.

## Compose laboratory: proposed services

The repository has no compose assets, so this experiment adds PostgreSQL only. It is intentionally not a claim that Redis/Kafka are configured in RevertPay. RevertPay uses `${DB_URL}` rather than a default; in Compose, the host should be `db`, not `localhost`, because containers resolve one another by service name.

```yaml
services:
  db:
    image: postgres:17
    environment:
      POSTGRES_DB: revertpay
      POSTGRES_USER: revertpay
      POSTGRES_PASSWORD: local-only-change-me
    ports:
      - "5432:5432"
    volumes:
      - postgres-data:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U revertpay -d revertpay"]
      interval: 5s
      timeout: 3s
      retries: 10
volumes:
  postgres-data:
```

`ports` publishes a host port; it is not required for container-to-container traffic. A named volume persists database files beyond container recreation. `depends_on` controls startup order, not readiness unless a Compose implementation supports and is configured with `condition: service_healthy`; even then applications should retry transient connection failures. A health check says a probe succeeded, not that migrations/business setup completed. Restart policies help recover exited processes but can create restart loops if configuration is permanently wrong.

For the backend, supply `DB_URL=jdbc:postgresql://db:5432/revertpay`, matching credentials, `JWT_SECRET`, and required `APP_PASSWORD`/mail variables. Do not commit real secrets. The application's `spring.jpa.hibernate.ddl-auto=update` is present in `application.properties`; schema evolution should move toward reviewed migrations before production rather than relying on automatic schema mutation.

## Windows PowerShell experiments

Prerequisites: Docker Desktop running, PowerShell at repository root, and a safe disposable database. These commands use the proposed `compose.yaml`; create it only for the lab. First validate config and start DB: `docker compose config`, then `docker compose up -d db`; observe `docker compose ps` and `docker compose logs db`. Expected: `db` becomes healthy and PostgreSQL listens on host port 5432. If another local PostgreSQL owns that port, change host mapping (e.g. `5433:5432`) while keep container URL port 5432. Recovery: `docker compose down` stops containers but retains named volume.

> [!WARNING]
> `docker compose down -v` deletes the named database volume and its data. Use only for disposable lab data after confirming you do not need it. Never copy this cleanup command into a production runbook.

Inspect/restart: `docker compose restart db`; `docker compose logs -f db`; `docker inspect (docker compose ps -q db)`; `docker stats`. Stop PostgreSQL during an app operation with `docker compose stop db`; expected: DB-dependent requests fail, timeout, or return the application's mapped error; correctness must not be claimed from a network error. Start it with `docker compose start db`. Restart backend (once you have built/defined it): `docker compose kill backend` may abruptly terminate in-flight requests; `docker compose up -d backend` recreates it. If service name is absent, Compose reports that no such service exists—that is the current repo state until you add one.

To inspect a container: `docker ps`, `docker ps -a`, `docker logs <name>`, `docker logs -f <name>`, `docker exec -it <name> sh`, `docker inspect <name>`, `docker stats`. `docker compose down` removes containers/network but retains named volumes; `docker compose config` renders the merged configuration and can expose interpolated values, so avoid sharing its output if secrets are present. Containers exit immediately when their main process finishes or crashes; inspect exit code/logs rather than repeatedly restarting. On Linux/macOS the same commands work in a shell; substitute `$(docker compose ps -q db)` for PowerShell's `(...)` where needed.

Break healthcheck safely by changing its probe command to a deliberately false check in a disposable file and recreate the service. Observe `unhealthy`; do not assume this means container restarted. Restore the original and `docker compose up -d --force-recreate db`. For data-loss observation, create disposable data, explicitly confirm volume name using `docker volume ls`, then only on the lab: `docker compose down -v`; recreate and observe fresh DB. Recovery is impossible for deleted data without a backup—this is the lesson, not a recommended routine.

## Troubleshooting reasoning

- `docker compose up --build` builds and starts; `-d` detaches. Use foreground mode when diagnosing startup logs.
- `docker compose restart` reuses the existing container/config; it does not rebuild changed image content.
- `docker exec` requires a running container; exited containers need logs/inspect, not exec.
- A host's `localhost` from inside the backend container means that backend container itself. Use service DNS (`db`) for Compose networking.
- Connection refused means no listener/rejected port; timeout suggests routing/firewall/readiness; authentication failure suggests credentials. Capture exact exception and database logs.
- A service can be “running” while app initialization fails; inspect health/logs and test the endpoint.

## Trade-offs

Containers standardize userspace and packaging, not the host kernel, CPU architecture, clock, or external services. Compose is excellent for a developer's multi-container environment, not a production orchestrator. Pin image versions/digests, scan dependencies, minimize privileges, provide backups, and rotate secrets. A small image is useful, but not at the cost of unmaintainable debugging or missing required CA certificates/timezone data.

## Interview preparation: eight questions

1. **Image vs container?** Image is the immutable template; container is an isolated process instantiated from it. RevertPay's jar plus JRE image can be identical across environments while DB credentials differ at runtime.
2. **Why multi-stage build?** Keep compiler/Maven out of runtime image, reducing size and attack surface; cache dependencies separately from source.
3. **Why `.dockerignore`?** It limits build context and prevents accidental secrets, git history, and node modules from entering/cacheing in image layers.
4. **Why does `localhost` fail between Compose services?** Each container has its own network namespace; service DNS name resolves to peer container.
5. **Does `depends_on` mean PostgreSQL is ready?** Not by default; readiness health checks and application retry are needed.
6. **Why non-root?** It narrows privilege if the process is compromised; filesystem permissions must be designed accordingly.
7. **What causes OOMKilled despite JVM heap headroom?** Total native/process memory exceeds container cgroup limit, or heap itself exceeds it; inspect container metrics and kernel/Kubernetes reason.
8. **Does an unhealthy Docker healthcheck restart a container?** Not automatically in general; health status and process restart policy are distinct.

## Chapter assessment

1. Why does Compose backend config use host `db` rather than `localhost`?
2. What is the build context and what should not enter it?
3. Explain why `-Xmx` should be below the container memory limit.
4. Why is startup ordering not readiness?
5. What does a named volume change about container lifecycle?
6. Code reading: which environment variables does `application.properties` require for JDBC?
7. Code reading: what schema strategy is configured today?
8. Code reading: what does `.gitignore` say about `.env`?
9. Practical: diagnose a container that exits immediately without restarting blindly.
10. Practical: design a safe disposable DB experiment and cleanup plan.

<details><summary>Assessment answers</summary>

1. Compose DNS resolves service names; `localhost` points to the current container.
2. Files sent to the builder; exclude credentials, `.git`, build outputs, and unrelated frontend dependencies.
3. Native heap, metaspace, stacks and direct memory also consume cgroup memory.
4. A process can be started before it accepts connections or completes initialization.
5. Data persists when container is removed/recreated, until the volume itself is deleted.
6. `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`.
7. `spring.jpa.hibernate.ddl-auto=update`.
8. `.env` and `.env.*` are ignored, with `.env.example` allowed.
9. `docker ps -a`, inspect exit code, read logs, then fix the failing command/configuration.
10. Use an explicitly named local volume, verify data is disposable, avoid `down -v` on valuable data, and explain backup limitations.

</details>
