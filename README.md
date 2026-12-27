<div align="center">

<img src="revertpay-logo.png" alt="RevertPay logo" width="88" height="88">

# RevertPay 2.0

RevertPay 2.0 is a full-stack escrow and double-entry ledger platform built with Spring Boot (Java 25), PostgreSQL 16, Redis, Apache Kafka, and React (Vite).
### A full-stack escrow simulation built around clear state transitions, balanced ledgers, and durable events.

**React + Spring Boot + PostgreSQL + Redis + Kafka**

[API health](https://revertpay-demo-api.onrender.com/actuator/health) · [Animated system flow (SVG)](docs/assets/revertpay-system-flow.svg) · [Escrow flow (SVG)](docs/assets/revertpay-escrow-rail.svg) · [Learning guide](docs/learning/README.md) · [Deployment guide](docs/deployment/oracle-vm.md)

</div>

> **Demo only — not a bank, payment processor, or production financial service.** All balances and transfers in this project are fictional simulations. Do not use real money, payment details, credentials, or sensitive customer data.

---

## Contents

- [Project overview](#project-overview)
- [What this project demonstrates](#what-this-project-demonstrates)
- [System flow](#system-flow)
- [Escrow lifecycle](#escrow-lifecycle)
- [Ledger and demo balances](#ledger-and-demo-balances)
- [Roles and permissions](#roles-and-permissions)
- [Notifications and event delivery](#notifications-and-event-delivery)
- [Features](#features)
- [Technology](#technology)
- [Repository layout](#repository-layout)
- [Run locally with Docker Compose](#run-locally-with-docker-compose)
- [Run the frontend separately](#run-the-frontend-separately)
- [Run the backend separately](#run-the-backend-separately)
- [Configuration and environment variables](#configuration-and-environment-variables)
- [API map](#api-map)
- [Tests and CI](#tests-and-ci)
- [Troubleshooting](#troubleshooting)
- [Deployment](#deployment)
- [Admin setup](#admin-setup)
- [Safety and limitations](#safety-and-limitations)
- [Contributing](#contributing)

## Project overview

RevertPay is a learning and portfolio application for exploring an escrow-style workflow across a browser UI, REST API, relational database, ledger, and asynchronous event pipeline. A buyer initiates a request; the participants can review its progress; the buyer confirms before the confirmation deadline; only then can the buyer fund it. After shipment, delivery confirmation, an automatic release, or a dispute determines the final outcome.

The repository contains a React workspace, a Spring Boot API, PostgreSQL-backed escrow and ledger records, Redis-backed login rate limiting, and Kafka-based event delivery. It also includes local Docker Compose configuration, a Render Blueprint, a Caddy reverse-proxy deployment scaffold, Kubernetes manifests, automated checks, and engineering learning guides.

The project is designed to make important backend and full-stack concepts visible: **valid state transitions, server-side authorization, idempotent requests, transactional ledger entries, asynchronous events, participant notifications, and traceable outcomes**. It is an educational simulation, not a financial product.

### What this project demonstrates

- **Domain workflow:** explicit states and allowed transitions instead of arbitrary status changes.
- **Authorization:** role checks and resource-ownership checks for protected operations.
- **Ledger mechanics:** debit and credit entries written together, with balances derived from ledger history.
- **Request safety:** idempotency for escrow initiation and database transaction boundaries around changes.
- **Asynchronous processing:** an outbox publisher and Kafka consumer for event-driven audit and notifications.
- **Operational basics:** container health checks, health endpoint, local orchestration, deployment scaffolds, and automated checks.

## System flow

The animated SVG diagrams use moving light markers along the application and escrow routes. Open the SVG directly in a modern browser to see the animation; some previewers may show only a still frame.

<p align="center">
  <img src="docs/assets/revertpay-system-flow.svg" alt="Animated SVG system flow: light markers move from user actions through the React app, Spring Boot API, event pipeline, escrow state changes, and ledger movements" width="100%">
</p>

### Escrow lifecycle flow

<p align="center">
  <img src="docs/assets/revertpay-escrow-rail.svg" alt="Animated SVG escrow lifecycle: a moving marker follows payment initiation, confirmation, funding, shipment, release, dispute review, refund, and balanced ledger movements" width="100%">
</p>

- Full-system diagram source: [`docs/assets/revertpay-system-flow.svg`](docs/assets/revertpay-system-flow.svg)
- Escrow lifecycle diagram source: [`docs/assets/revertpay-escrow-rail.svg`](docs/assets/revertpay-escrow-rail.svg)

### How to read the flow

1. A buyer, seller, or administrator uses the React web workspace.
2. The frontend calls the Spring Boot REST API. The API authenticates requests and checks the caller's role and ownership of the affected resource.
3. PostgreSQL stores application records, escrow state, ledger movements, and outbox events. Redis supports login-attempt rate limiting.
4. An outbox publisher sends pending escrow events to Kafka. A consumer handles each event once for the supported processing path, records audit information, and creates participant notifications.
5. The escrow state determines the valid ledger movement: funding, release, or refund. The resulting entries are inspectable as a demo audit trail.

The diagram is an architecture overview, not a live observability view. The animation is illustrative and does not indicate that any hosted service is currently running or that a transaction is occurring.

## Escrow lifecycle

| Current state | Who / action | Result |
|---|---|---|
| `PAYMENT_INITIATED` | Buyer confirms before the deadline | `CREATED` — eligible for funding |
| `PAYMENT_INITIATED` | Buyer declines | `CANCELLED` — no transfer takes place |
| `PAYMENT_INITIATED` | Five-minute confirmation deadline passes | `EXPIRED` — no transfer takes place |
| `CREATED` | Buyer funds the escrow | `FUNDED` — buyer balance moves to escrow holding |
| `FUNDED` | Seller records shipment | `SHIPPED` |
| `SHIPPED` | Buyer confirms delivery, or automatic release is due | `RELEASED` — escrow holding moves to seller |
| `SHIPPED` | Buyer raises a dispute | `UNDER_REVIEW` — the dispute can be resolved by an admin |
| `UNDER_REVIEW` | Admin chooses an outcome | `RELEASED` to seller or `REFUNDED` to buyer |

The five-minute confirmation window starts when the request is initiated. The API supplies the deadline as a timezone-aware value; the frontend displays a countdown based on that server value. The countdown is informational: **the server, not the browser, decides whether confirmation or funding is allowed**. Funding is allowed only after the server has transitioned the escrow to `CREATED`. Deadline-based scheduler work is checked every five seconds.

### Typical buyer and seller journey

1. The buyer creates an escrow request for a seller.
2. The seller reviews the request and confirms participation where required by the workflow.
3. The buyer confirms the request before its five-minute deadline.
4. The buyer funds the confirmed escrow. This moves demo credits into the escrow holding account.
5. The seller records shipment.
6. The buyer confirms delivery, or the configured automatic-release deadline completes the release path.
7. If a dispute is raised, the escrow moves into review and an administrator records the decision.

A declined or expired initiation does not move funds. A dispute is not a payment reversal mechanism; it is a simulated workflow outcome within this demo.

## Ledger and demo balances

The application models a double-entry ledger for demonstration purposes:

- Every simulated transfer writes a debit and matching credit with the same reference ID.
- Funding moves value from the buyer's demo account to escrow holding.
- Release moves value from escrow holding to the seller's demo account.
- Refund moves value from escrow holding back to the buyer's demo account.
- Ledger transfers are performed transactionally. Account rows are locked in a stable order to reduce conflicting writes.
- Displayed balances are derived from ledger entries rather than maintained as separate, authoritative balance totals.
- Each eligible new user account receives **₹5,000 in fictional demo credits**. The demo funding source may be topped up when required; signups are not capped by a fixed total seed balance.

These mechanics illustrate ledger concepts only. They do not represent real funds, custody, settlement, banking, or production-grade financial correctness.

## Architecture
## Roles and permissions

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
| Role | Intended demo capabilities |
|---|---|
| Buyer | Initiate and review escrows, confirm or decline an initiation, fund an eligible escrow, confirm delivery, raise a dispute, and view their own account information and notifications. |
| Seller | Review assigned escrows, record shipment, respond to a dispute, and view their own account information and notifications. |
| Admin | Review the administrative escrow/dispute view and resolve disputes or inspect the demo holding-ledger summary. |

Public registration is for buyers and sellers; there is no public Admin registration flow. The API must enforce permissions even when a frontend page or button is hidden. Ownership checks prevent one participant from using another participant's protected resources.

## Notifications and event delivery

Escrow changes can create durable events that are processed asynchronously. The event path is:

1. The application saves the state change and its outbox event in the same PostgreSQL transaction.
2. The publisher retries pending outbox records and sends them to the `revertpay.escrow.events` Kafka topic.
3. The consumer deduplicates event IDs, writes audit information, and creates an in-app notification for the **other escrow participant** (buyer or seller). The actor is excluded; Admin notifications are not part of this notification scope.
4. The frontend fetches the authenticated user's notification list and unread count from the API and can mark an individual notification as read.

This path is asynchronous. A successful browser action does not by itself prove that Kafka processing or notification delivery has completed; verify the API response, database rows, or service logs when diagnosing event delivery. Kafka bootstrap settings and credentials must refer to the same cluster. Keep all broker credentials private and outside source control.

## Features

| Area | Included capabilities |
|---|---|
| Authentication | Buyer/seller registration, login, JWT-based API requests, password-reset endpoints, and Redis-backed login rate limiting |
| Roles and access | Buyer, seller, and admin workflows; role checks; resource-ownership checks; no public Admin registration |
| Escrow | Initiation, five-minute confirmation window, confirmation/decline, funding, shipping, delivery confirmation, expiry, dispute, response, release, and refund |
| Ledger | Double-entry transfer records, account and balance lookup, escrow holding ledger, and admin holding-account summary |
| Notifications | In-app notifications, unread count, per-user read state, event-driven delivery to the other buyer/seller participant |
| Reliability patterns | Idempotency key, transactional outbox, event IDs, consumer deduplication, database transaction boundaries, and row locks |
| Operations | Actuator health endpoint, container health checks, local Compose stack, Render Blueprint, Caddy deployment scaffold, and Kubernetes manifests |
| Learning resources | Test, Docker, Redis, Kafka, integration, Kubernetes, and deployment guides under `docs/` |

## Technology

| Layer | Technology |
|---|---|
| Web client | React 19, Vite 8, JavaScript, Nginx for the container build |
| API | Java 25, Spring Boot 4.1, Spring Security, Spring Data JPA, Jakarta Validation |
| Persistence | PostgreSQL (local Compose uses PostgreSQL 16) |
| Cache / rate limiting | Redis 7 |
| Event transport | Apache Kafka (local Compose uses Kafka 3.9) |
| Build and packaging | Maven Wrapper, npm, multi-stage Dockerfiles, Docker Compose |
| Deployment scaffolds | Render Blueprint, Caddy reverse proxy, Kubernetes manifests |

## Repository layout

```text
.
├── backend/                  Spring Boot API, domain logic, and tests
├── frontend/                 React + Vite application
├── deploy/                   Caddy reverse-proxy configuration
├── docs/
│   ├── assets/               Animated system and escrow diagrams
│   ├── deployment/           VM deployment notes
│   ├── learning/             Step-by-step engineering guides
│   ├── learning-material/    Topic-based learning notes
│   └── course/               Extended course material and PDFs
├── k8s/                      Kubernetes manifests
├── docker-compose.yml        Local development stack
├── docker-compose.prod.yml   Private-network, Caddy-fronted stack
├── render.yaml               Render Blueprint
└── .github/workflows/        CI checks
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
## Run locally with Docker Compose

### Requirements

- Git
- Docker Engine or Docker Desktop
- Docker Compose v2 plugin (`docker compose`, not the legacy standalone `docker-compose` command)

The local Compose configuration supplies development-only defaults. From a terminal:

```bash
git clone https://github.com/Siva2583/Revert-Pay-2.0.git
cd Revert-Pay-2.0
docker compose up --build
```

## Key Engineering Decisions
The first build can take several minutes while Docker downloads base images and builds the frontend and API. Once the services report healthy, open:

- **Redis Distributed Locks on top of DB Locks:** `RedisLockService` uses a Lua compare-and-delete script (`setIfAbsent` with TTL) to serialize concurrent escrow transitions across multiple backend replicas before hitting PostgreSQL row locks.
- **Transactional Outbox Pattern:** Escrow state changes write to `outbox_event` in the same database transaction. `OutboxPublisher` polls with `FOR UPDATE SKIP LOCKED` and publishes to Kafka with `acks=all` and idempotence enabled, while `EscrowEventConsumer` deduplicates via `processed_event` before writing `audit_log`.
- **Web app:** <http://localhost:3000>
- **API:** <http://localhost:8080>
- **API health:** <http://localhost:8080/actuator/health>

## Running Locally with Docker Compose
Register separate buyer and seller demo accounts to try the workflow. Use only fictional data. Promote a controlled account to Admin only through the trusted database process described in [Admin setup](#admin-setup); there is no public Admin registration flow.

1. Copy `.env.example` to `.env` and fill in your values.
2. Start the full stack:
   ```bash
   docker compose up --build
   ```
3. Access the frontend at `http://localhost:3000` and the backend at `http://localhost:8080`.
Useful local commands:

## Running Tests
```bash
# Start or rebuild the local services
docker compose up --build

- **Backend:**
  ```bash
  mvn -f backend/pom.xml test
  ```
- **Frontend:**
  ```bash
  cd frontend && npm ci && npm run lint && npm run build
  ```
# See service state
docker compose ps

## Kubernetes Deployment
# Follow service logs
docker compose logs -f backend

docker compose logs -f frontend

# Stop services while preserving named database/cache volumes
docker compose down
```

To also remove the local named volumes and reset local demo data, use `docker compose down --volumes`. This deletes local container data; do not run it if you need to preserve that data.

> **Network safety:** the plain `docker-compose.yml` is for local development and publishes developer ports on the host. Do not use it as a public-VM configuration. Never expose PostgreSQL, Redis, Kafka, or the backend directly to the public internet. The production-oriented Compose scaffold keeps application services on private Docker networks and publishes the Caddy HTTPS edge only.

## Run the frontend separately

Use this option when you want Vite's development server and hot reload. Start the backend and its dependencies first, then in another terminal:

```bash
cd frontend
npm ci
npm run dev
```

The development server prints its local URL when it starts. Vite proxies `/api` requests to the configured backend target; the browser should use the frontend's relative API routes rather than a separately exposed database or broker address.

Available frontend checks, run from `frontend/`:

```bash
kubectl apply -k k8s/
npm run lint
npm run test:render
npm run build
```

## API Overview
`test:render` is a server-render smoke check, not a replacement for browser-based end-to-end testing.

## Run the backend separately

The backend can be run using the repository's Maven Wrapper when a compatible Java installation and local PostgreSQL, Redis, and Kafka configuration are available. From the repository root:

```bash
./mvnw -f backend/pom.xml spring-boot:run
```

On Windows PowerShell:

```powershell
.\mvnw.cmd -f backend/pom.xml spring-boot:run
```

The backend reads its configuration from Spring properties and environment variables. Start with the local Compose setup if you do not already have the required dependencies configured. Do not put production credentials into a checked-in properties file or paste them into logs, issues, screenshots, or chat.

## Configuration and environment variables

The project uses environment-based configuration for service connections and deployment-specific settings. The exact names and defaults are defined in the Compose files, `render.yaml`, and backend configuration. Review those files before running a service outside the provided local setup.

Typical configuration categories include:

- PostgreSQL JDBC URL, database name, username, and password.
- Redis host, port, and connection settings for rate limiting.
- Kafka bootstrap server, topic/consumer settings, and broker authentication where enabled.
- JWT signing configuration and password-reset settings.
- Frontend API proxy target and CORS origins for the environment.
- Deployment hostnames and provider-specific health-check settings.

Use local-only values for local development. Set deployment values in the hosting provider's private environment settings or a secure secret manager. Never commit real secret values. When sharing configuration examples, replace credentials with placeholders such as `REPLACE_ME` and do not include live endpoints tied to private credentials.

## API map

All protected routes require a valid bearer token. This list is a navigation aid; actual authorization and resource ownership are enforced by the API.

| Method | Route | Purpose |
|---|---|---|
| `POST` | `/api/auth/register` | Register a buyer or seller account |
| `POST` | `/api/auth/login` | Authenticate and receive a JWT |
| `POST` | `/api/auth/forgot-password` | Request password-reset instructions |
| `POST` | `/api/auth/reset-password` | Complete a reset with a valid token |
| `GET` | `/api/me` | Read the authenticated user's profile |
| `GET` | `/api/accounts/{accountNumber}` | Look up an authorized account |
| `GET` | `/api/accounts/{accountNumber}/balance` | Calculate an account balance from ledger entries |
| `GET` | `/api/accounts/{accountNumber}/ledger` | Read an authorized account's ledger |
| `POST` | `/api/escrow/initiate` | Create an initiated escrow; requires an `Idempotency-Key` header |
| `GET` | `/api/escrow/buyer` | List escrows for the authenticated buyer |
| `GET` | `/api/escrow/seller` | List escrows for the authenticated seller |
| `GET` | `/api/escrow/admin` | Admin escrow and dispute view |
| `POST` | `/api/escrow/{id}/confirm` | Confirm an initiated escrow before its deadline |
| `POST` | `/api/escrow/{id}/cancel` | Decline an initiated escrow before its deadline |
| `POST` | `/api/escrow/{id}/fund` | Fund a confirmed (`CREATED`) escrow |
| `POST` | `/api/escrow/{id}/ship` | Seller records shipment |
| `POST` | `/api/escrow/{id}/confirm-delivery` | Buyer confirms delivery and releases funds |
| `POST` | `/api/escrow/{id}/dispute` | Raise a dispute |
| `POST` | `/api/escrow/{disputeId}/respond` | Provide a dispute response |
| `POST` | `/api/escrow/{disputeId}/resolve` | Admin resolves the dispute |
| `GET` | `/api/escrow/{id}/ledger-details` | Read authorized escrow ledger details |
| `GET` | `/api/notifications` | List notifications for the authenticated user |
| `GET` | `/api/notifications/unread-count` | Read the user's unread notification count |
| `PATCH` | `/api/notifications/{notificationId}/read` | Mark one of the user's notifications as read |
| `GET` | `/api/admin/ledger/holding` | Admin summary of the escrow holding ledger |
| `GET` | `/actuator/health` | Health probe |

## Tests and CI

Run the backend test suite from the repository root with a compatible Java 25 installation:

```bash
./mvnw -f backend/pom.xml test
```

On Windows PowerShell:

```powershell
.\mvnw.cmd -f backend/pom.xml test
```

Frontend checks run from the frontend directory:

```bash
cd frontend
npm ci
npm run lint
npm run test:render
npm run build
```

The backend tests cover areas including escrow transitions and expiry, idempotent initiation, ledger balance and rollback, concurrent release, Kafka consumer deduplication, authorization, login rate limiting, and registration roles. GitHub Actions also runs configured frontend checks and builds the Docker images.

These checks validate software behavior under their test conditions only. A passing test suite does not make this demo suitable for real-money transactions or sensitive data.

## Troubleshooting

### Compose services do not become healthy

Check service state and logs before restarting:

```bash
docker compose ps
docker compose logs --tail=200 backend
```

A first build may take time. Confirm Docker has enough disk and memory, and that required ports are not already occupied by another local service.

### The frontend loads but API requests fail

Confirm the backend is healthy at <http://localhost:8080/actuator/health>. Check the frontend's `/api` proxy configuration and backend logs. A page loading successfully does not confirm database, Kafka, or notification processing is healthy.

### Kafka events or notifications appear delayed

Check the backend logs, Kafka connection settings, and event consumer status. Confirm the configured credentials belong to the same Kafka cluster as the bootstrap server. Do not post broker credentials in logs or chat. The frontend notification list is not proof that the outbox publisher or consumer processed an event.

### A confirmation countdown looks wrong

The API-provided deadline is authoritative. Check the server response and timezone-aware timestamps rather than relying only on a screenshot or a stale page. Refresh the escrow from the API/UI and compare the current server-returned state and deadline.

### A test command cannot find Java or Maven

Use the included Maven Wrapper (`./mvnw` or `mvnw.cmd`) and install a compatible Java runtime. The wrapper supplies Maven; it does not install Java.

## Deployment

### Render demo

The [`render.yaml`](render.yaml) Blueprint describes the API and static frontend services. Deployment requires private environment values configured in Render. **Never commit secrets or paste them into chat.** The current Blueprint has `autoDeploy: false`, so a Git push alone does not trigger deployment; use Render's manual deploy controls and verify the frontend, API health, database connection, and event path after changes.

API health endpoint:

<https://revertpay-demo-api.onrender.com/actuator/health>

Free-tier availability, sleep behavior, quotas, and provider policies can change. A health endpoint or uptime monitor checks endpoint availability only; it does not demonstrate that the UI, escrow workflow, ledger, or notifications work end to end.

### Self-hosted Docker Compose

For the Caddy-fronted VM scaffold, see [`docs/deployment/oracle-vm.md`](docs/deployment/oracle-vm.md) and [`docker-compose.prod.yml`](docker-compose.prod.yml). The production Compose design publishes Caddy on ports 80/443; PostgreSQL, Redis, Kafka, and the backend remain on private Docker networks. Keep those internal services off public interfaces and do not open their ports in cloud firewall rules.

Prefer infrastructure that can be kept free when feasible. Provider free tiers and limits can change; verify costs, resource limits, and service availability in the provider dashboard before deploying.

### Kubernetes scaffold

Manifests are under [`k8s/`](k8s/). Treat them as deployment scaffolding, not a ready-to-run production chart. Review secrets, storage, ingress/TLS, resource requests, network policies, probes, and provider-specific configuration before using a cluster. Do not publish PostgreSQL, Redis, Kafka, or the backend directly to the internet.

## Admin setup

Public registration is for buyers and sellers only. To promote an already registered, controlled account, use the SQL editor for the **dedicated `revertpay-demo` database** (not a shared/default database), substituting an email you control:

```sql
UPDATE users
SET role = 'ADMIN'
WHERE lower(email) = lower('your-controlled-admin@example.com')
RETURNING id, email, role;
```

This statement promotes an existing account; it does not create an account or set its password. Confirm the returned row before continuing. Sign out and sign back in after a role change so the account receives a fresh JWT. Never enable public Admin self-registration. Do not run this against a shared, unrelated, or production database.

## Safety and limitations

- RevertPay is an educational portfolio/demo simulation, **not production financial infrastructure**.
- Never enter real payment-card details, bank credentials, personal financial information, or sensitive customer data.
- Demo balances are fictional ledger credits. There is no payment processor, custody, bank settlement, or guarantee of funds.
- Put deployment secrets in the relevant provider's private environment settings or a secret manager. Keep them out of Git, screenshots, issue reports, and chat.
- Use a dedicated demo database. Do not point this application at shared or unrelated databases.
- Do not expose PostgreSQL, Redis, Kafka, or backend application ports publicly. For the existing VM scaffold, publish HTTPS via Caddy only.
- A health response, passing test, running container, or animated diagram is not evidence of production readiness or end-to-end financial correctness.
- Public URLs, free-tier availability, and provider limits can change; verify service status and costs before relying on a demo link.

## Contributing

For a focused change, include a short description of the behavior being changed and the checks you ran. For workflow changes, consider the relevant roles, allowed state transitions, idempotency behavior, ledger balancing, notifications to the other participant, and failure/rollback cases.

Before sharing a change, run the relevant frontend or backend checks described in [Tests and CI](#tests-and-ci). Do not include real credentials, customer records, or other sensitive data in test fixtures, screenshots, issue reports, or commits.

---

<div align="center">

**Built to make the full lifecycle visible: request → confirmation → ledger movement → outcome → notification.**

- `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/forgot-password`, `POST /api/auth/reset-password`
- `POST /api/escrows`, `POST /api/escrows/{id}/fund`, `POST /api/escrows/{id}/ship`, `POST /api/escrows/{id}/release`
- `POST /api/disputes`, `POST /api/disputes/{id}/resolve`
- `GET /actuator/health`
</div>
