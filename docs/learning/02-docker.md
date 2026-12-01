# Part 2: Docker & Compose

It worked on your laptop, then crashed on your teammate's machine because they had Java 17 instead of Java 25. Docker packages your app **and** its exact runtime into a portable image.

## 1. Images, Containers, and Layers
Think of an **Image** as a class, and a **Container** as a running instance (`new Image()`). Every instruction in `backend/Dockerfile` creates a cached **layer**:
- **Multi-stage build:** Stage 1 (`maven:3.9.9-eclipse-temurin-25`) compiles the code. Stage 2 (`eclipse-temurin:25-jre-alpine`) copies *only* the extracted JAR—shrinking the image from ~600MB to ~200MB.
- **Layered JARs:** `java -Djarmode=tools -jar target/*.jar extract --layers --destination extracted` separates `dependencies/` (rarely change) from `application/` (changes every commit), making rebuilds super fast.

## 2. Non-Root, HEALTHCHECK, and Container-Aware JVM
- **Non-root (`USER appuser`):** If an attacker exploits a vulnerability in your app, they don't get `root` inside the container.
- **HEALTHCHECK:** Polls `http://localhost:8080/actuator/health` so Docker/Compose knows when Spring Boot is actually ready, not just when the PID started.
- **The "JVM thinks it has the whole machine" story:** On older JVMs, if a container had a 512MB limit on a 64GB host, the JVM saw 64GB and allocated a huge heap until the Linux kernel killed it (`OOMKilled`). `-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0` forces the JVM to respect container cgroup limits.

## 3. Docker Compose as Mini Production
In `docker-compose.yml`, `postgres`, `redis`, `kafka`, `backend`, and `frontend` share a private DNS network (`postgres:5432`, `redis:6379`, `kafka:9092`).
- **Why `condition: service_healthy` matters:** "Container started" only means PID 1 launched. Postgres still needs 3–5 seconds to accept connections. Without `service_healthy`, `backend` crashes on startup.

## 4. `.dockerignore` and Leaking `.env`
Without `.dockerignore`, `COPY . .` copies `target/`, `node_modules/`, and `.env` into the image. If you push that image to Docker Hub, your `JWT_SECRET` and `DB_PASSWORD` are now public.

> **What breaks without this:** Slow 5-minute builds, bloated 1GB images, and leaked credentials in image layers.

## 5. Break It on Purpose
Run the stack, then kill Postgres mid-run:
```bash
docker compose up -d
docker compose kill postgres
docker compose logs -f backend
```
**Observe:** `backend` logs connection errors and `/actuator/health` flips to `DOWN`. Bring Postgres back with `docker compose start postgres` and watch HikariCP recover.

## 6. Debugging Cheatsheet
| Command | What It Does |
|---|---|
| `docker compose logs -f backend` | Stream backend logs |
| `docker compose exec backend sh` | Open a shell inside the running container |
| `docker inspect revertpay-backend` | Check health status, IP, env vars, exit code |
| `docker ps -a` | See exited containers (exit code `137` = OOMKilled, `1` = app crash) |

## 7. 8 Interview Questions on Docker
1. **Image vs Container?** Image is an immutable template; container is a runnable instance with a thin writable layer.
2. **Why multi-stage builds?** Keeps compilers/build tools out of the final production image.
3. **Why `USER appuser`?** Principle of least privilege—limits blast radius on RCE.
4. **`CMD` vs `ENTRYPOINT`?** `ENTRYPOINT` defines the executable; `CMD` provides default arguments.
5. **Why `service_healthy` instead of `depends_on` alone?** `depends_on` only waits for container start, not service readiness.
6. **What does exit code 137 mean?** `SIGKILL` (128 + 9), usually `OOMKilled` by the kernel.
7. **Why layered JARs?** Caches `dependencies/` separately from `application/` classes.
8. **How do containers talk to each other in Compose?** Via service names over the Compose bridge network.
