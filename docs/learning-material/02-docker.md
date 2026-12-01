# Part 2: Docker

## 2.1 What Containers Really Are (Processes, Namespaces, cgroups) vs VMs
**The Story:** "It works on my machine!"—famous last words before a demo crashes because the server has Java 17 and your laptop has Java 25.
**The Mental Model:** A VM is a **whole house** (own OS, slow boot, GBs of RAM). A container is an **apartment** (shares the host Linux kernel, boots in milliseconds, isolated rooms).
- **Namespaces** isolate what a process can *see* (PIDs, network, filesystem).
- **cgroups** limit what a process can *use* (CPU, RAM).

## 2.2 Images, Layers, Caching, Registries
An **image** is a read-only stack of filesystem layers; a **container** is a running instance with a thin writable layer on top. Docker caches each `Dockerfile` line as a layer—if `pom.xml` hasn't changed, `mvn dependency:go-offline` is cached and skipped!

## 2.3 Writing a Dockerfile Properly (`backend/Dockerfile`)
```dockerfile
FROM maven:3.9.9-eclipse-temurin-25 AS build
WORKDIR /app
COPY backend/pom.xml ./pom.xml
RUN mvn dependency:go-offline -B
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
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 CMD curl -f http://localhost:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "org.springframework.boot.loader.launch.JarLauncher"]
```
- **Multi-stage + Layered JARs:** Keeps Maven out of the runtime image and caches `dependencies/` separately from `application/`.
- **Non-root (`USER appuser`):** Limits blast radius if compromised.
- **Container-aware JVM:** `-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0` prevents the JVM from allocating host-sized heaps and getting `OOMKilled`.

## 2.4 Networking and Volumes
`docker-compose.yml` creates a bridge network where containers resolve each other by service name (`postgres:5432`, `redis:6379`, `kafka:9092`). Named volumes (`postgres_data`, `redis_data`) persist data across container restarts.

## 2.5 Docker Compose in Depth
`depends_on` with `condition: service_healthy` ensures `backend` waits until Postgres, Redis, and Kafka actually pass their healthchecks—not just until PID 1 starts.

## 2.6 Debugging Containers
- `docker compose logs -f backend` (stream logs)
- `docker compose exec backend sh` (shell inside container)
- `docker inspect revertpay-backend` (env vars, IP, exit code: `137` = OOMKilled, `1` = app crash)

## 2.7 Security Basics
`backend/.dockerignore` and `frontend/.dockerignore` exclude `target/`, `node_modules/`, and `.env` so secrets never leak into image layers.

### Lab: Break It on Purpose
Run `docker compose up -d`, then `docker compose kill postgres`. Watch `docker compose logs -f backend` fail healthchecks, then run `docker compose start postgres` to observe recovery.

### Interview Prep
1. **Why multi-stage builds?** Smaller attack surface and image size by excluding build tools.
2. **Why `MaxRAMPercentage=75.0`?** Prevents JVM from exceeding container cgroup memory limits (`OOMKilled`).
3. **Why `service_healthy`?** Container start != service ready to accept connections.
