# RevertPay 2.0

RevertPay 2.0 is a full-stack escrow and double-entry ledger platform built with Spring Boot (Java 25), PostgreSQL 16, Redis, Apache Kafka, and React (Vite).

## Architecture

```mermaid
flowchart LR
    UI[React Frontend] -->|/api| API[Spring Boot API]
    API -->|JPA + Locks| PG[(PostgreSQL 16)]
    API -->|Lua Locks / Rate Limit / Cache| RD[(Redis 7)]
    API -->|Same DB Tx| OB[(outbox_event)]
    OB -->|SELECT FOR UPDATE SKIP LOCKED| PUB[OutboxPublisher]
    PUB -->|revertpay.escrow.events| KF[(Kafka)]
    KF --> CON[EscrowEventConsumer]
    CON -->|Idempotent| AL[(audit_log)]
```

## Escrow State Machine

```mermaid
stateDiagram-v2
    [*] --> PAYMENT_INITIATED
    PAYMENT_INITIATED --> CREATED
    PAYMENT_INITIATED --> CANCELLED
    PAYMENT_INITIATED --> EXPIRED
    CREATED --> FUNDED
    FUNDED --> SHIPPED
    SHIPPED --> RELEASED
    SHIPPED --> UNDER_REVIEW
    UNDER_REVIEW --> RELEASED
    UNDER_REVIEW --> REFUNDED
```

## Key Engineering Decisions

- **Redis Distributed Locks on top of DB Locks:** `RedisLockService` uses a Lua compare-and-delete script (`setIfAbsent` with TTL) to serialize concurrent escrow transitions across multiple backend replicas before hitting PostgreSQL row locks.
- **Transactional Outbox Pattern:** Escrow state changes write to `outbox_event` in the same database transaction. `OutboxPublisher` polls with `FOR UPDATE SKIP LOCKED` and publishes to Kafka with `acks=all` and idempotence enabled, while `EscrowEventConsumer` deduplicates via `processed_event` before writing `audit_log`.

## Running Locally with Docker Compose

1. Copy `.env.example` to `.env` and fill in your values.
2. Start the full stack:
   ```bash
   docker compose up --build
   ```
3. Access the frontend at `http://localhost:3000` and the backend at `http://localhost:8080`.

## Running Tests

- **Backend:**
  ```bash
  mvn -f backend/pom.xml test
  ```
- **Frontend:**
  ```bash
  cd frontend && npm ci && npm run lint && npm run build
  ```

## Kubernetes Deployment

```bash
kubectl apply -k k8s/
```

## API Overview

- `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/forgot-password`, `POST /api/auth/reset-password`
- `POST /api/escrows`, `POST /api/escrows/{id}/fund`, `POST /api/escrows/{id}/ship`, `POST /api/escrows/{id}/release`
- `POST /api/disputes`, `POST /api/disputes/{id}/resolve`
- `GET /actuator/health`
