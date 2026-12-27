<div align="center">

<img src="frontend/public/revertpay-logo.jxr" alt="RevertPay logo" width="88" height="88">

# RevertPay 2.0

### A full-stack escrow simulation built around clear state transitions, balanced ledgers, and durable events.

**React + Spring Boot + PostgreSQL + Redis + Kafka**

[API health](https://revertpay-demo-api.onrender.com/actuator/health) · [System flow](docs/assets/revertpay-system-flow.svg) · [Learning guide](docs/learning/README.md) · [Deployment guide](docs/deployment/oracle-vm.md)

</div>

> **Demo only — not a bank, payment processor, or production financial service.** All balances and transfers in this project are fictional simulations. Do not use real money, payment details, credentials, or sensitive customer data.

---

## Contents

- [Project overview](#project-overview)
- [System flow](#system-flow)
- [Escrow lifecycle](#escrow-lifecycle)
- [Ledger and demo balances](#ledger-and-demo-balances)
- [Features](#features)
- [Technology](#technology)
- [Run locally](#run-locally)
- [API map](#api-map)
- [Tests and CI](#tests-and-ci)
- [Deployment](#deployment)
- [Admin setup](#admin-setup)
- [Repository map](#repository-map)
- [Safety and limitations](#safety-and-limitations)

## Project overview

RevertPay demonstrates an end-to-end escrow workflow: a buyer initiates a request, both parties can review its progress, funds move into a holding account only after the buyer confirms, and delivery or a dispute determines the final release or refund.

The project brings together a React workspace, a Spring Boot REST API, PostgreSQL-backed escrow and ledger records, Redis-backed login rate limiting, and Kafka-based event delivery. It also includes Docker Compose environments, a Render Blueprint, a Caddy reverse-proxy deployment scaffold, Kubernetes manifests, automated checks, and hands-on engineering guides.

The goal is to make the important engineering ideas visible: **valid state transitions, authorization, idempotent requests, atomic ledger entries, asynchronous events, and traceable outcomes**.

## System flow

The diagram below follows the application from the people using it through storage and event delivery, then traces the escrow and ledger flows. Its motion is decorative; the complete system is also readable as a static SVG.

<p align="center">
  <img src="docs/assets/revertpay-system-flow.svg" alt="Animated system diagram showing RevertPay users, frontend, backend, databases, Kafka notifications, escrow states, and double-entry ledger movements" width="100%">
</p>

An escrow-only lifecycle view is also available in [`docs/assets/revertpay-escrow-rail.svg`](docs/assets/revertpay-escrow-rail.svg).

### Event and notification path

1. A valid escrow transition and its outbox event are recorded together in PostgreSQL.
2. The outbox publisher sends pending events to the `revertpay.escrow.events` Kafka topic.
3. The consumer deduplicates events, writes audit information, and creates an in-app notification for the **other escrow participant**.
4. The frontend requests the user’s notification list and unread count from the API.

Kafka credentials and broker settings are environment configuration; keep them private and use credentials for the same Kafka cluster as the configured bootstrap server.

## Escrow lifecycle

| Current state | Action | Result |
|---|---|---|
| `PAYMENT_INITIATED` | Buyer confirms before the deadline | `CREATED` — now eligible for funding |
| `PAYMENT_INITIATED` | Buyer declines | `CANCELLED` — no transfer takes place |
| `PAYMENT_INITIATED` | Five-minute confirmation deadline passes | `EXPIRED` — no transfer takes place |
| `CREATED` | Buyer funds the escrow | `FUNDED` — buyer balance moves to escrow holding |
| `FUNDED` | Seller records shipment | `SHIPPED` |
| `SHIPPED` | Buyer confirms delivery or the automatic release deadline passes | `RELEASED` — escrow holding moves to seller |
| `SHIPPED` | Buyer raises a dispute | `UNDER_REVIEW` — the admin can resolve it |
| `UNDER_REVIEW` | Admin chooses an outcome | `RELEASED` to seller or `REFUNDED` to buyer |

The API provides the confirmation deadline as a timezone-aware value. The frontend displays a live countdown from that deadline; it does not decide whether an unconfirmed payment can be funded. **Funding is allowed only after the server transitions the escrow to `CREATED`.** The scheduler checks deadline-based work every five seconds.

## Ledger and demo balances

- Each simulated transfer records a debit and a matching credit using one reference ID.
- A transfer is performed transactionally and accounts are locked in a stable order to reduce conflicting writes.
- The escrow holding account separates buyer funding from later seller release or buyer refund.
- Displayed balances are derived from ledger entries rather than treated as independent mutable totals.
- Each eligible new user account receives **₹5,000 in fictional demo credits**. The demo funding account can be topped up when needed; the number of signups is not capped by a fixed seed balance.

These are educational ledger mechanics, not real funds, custody, settlement, or a guarantee of financial correctness for production use.

## Features

| Area | What is included |
|---|---|
| Authentication | Registration, login, JWT-based requests, password-reset endpoints, and a Redis-backed login rate limit |
| Roles and access | Buyer, seller, and admin workflows with role and resource-ownership checks |
| Escrow | Initiation, five-minute confirmation window, confirm/decline, funding, shipping, delivery confirmation, expiry, disputes, release, and refund |
| Ledger | Double-entry transfer records, account and balance lookup, escrow holding ledger, and admin holding-account summary |
| Notifications | In-app, per-user notifications delivered from escrow events; the actor is excluded and the other buyer/seller is notified |
| Reliability patterns | Idempotency keys, transactional outbox, Kafka event IDs, consumer deduplication, transaction boundaries, and database row locks |
| Operations | Actuator health endpoint, container health checks, local Compose stack, Render Blueprint, Caddy deployment scaffold, Kubernetes manifests |
| Learning material | Test, Docker, Redis, Kafka, Kubernetes, integration, and deployment guides in `docs/` |

## Technology

| Layer | Technology |
|---|---|
| Web client | React 19, Vite 8, JavaScript, Nginx for the container build |
| API | Java 25, Spring Boot 4.1, Spring Security, Spring Data JPA, Jakarta Validation |
| Persistence | PostgreSQL (local Compose uses PostgreSQL 16) |
| Cache / rate limiting | Redis 7 |
| Event transport | Apache Kafka (local Compose uses Kafka 3.9) |
| Build and packaging | Maven Wrapper, npm, multi-stage Dockerfiles, Docker Compose |
| Deployment scaffolds | Render Blueprint, Caddy, Kubernetes manifests |

## Run locally

### Requirements

- Docker Engine or Docker Desktop with the Docker Compose v2 plugin
- Git

The local Compose configuration supplies development-only defaults, so the quickest start is:

```bash
git clone https://github.com/Siva2583/Revert-Pay-2.0.git
cd Revert-Pay-2.0
docker compose up --build
```

Wait for the services to report healthy, then open:

- **Web app:** <http://localhost:3000>
- **API:** <http://localhost:8080>
- **API health:** <http://localhost:8080/actuator/health>

Register separate buyer and seller demo accounts to try the full workflow. An account is created with simulated funds; follow the server-returned statuses and countdown in the UI. Promote a controlled account to admin only through the trusted database process described below—there is no public Admin registration flow.

To stop the local stack while preserving its named data volumes:

```bash
docker compose down
```

> The plain `docker-compose.yml` file is for local development only. It publishes developer ports on the host. Do not use it on a public VM or expose PostgreSQL, Redis, Kafka, or the backend directly to the internet. The production-oriented Compose file keeps application services on private Docker networks and publishes the Caddy HTTPS edge only.

### Frontend checks / Vite development server

With the backend available on `http://localhost:8080`, the frontend can be run separately:

```bash
cd frontend
npm ci
npm run dev
```

Vite serves the UI locally and proxies `/api` requests to the backend. Available frontend checks:

```bash
npm run lint
npm run test:render
npm run build
```

`test:render` is a server-render smoke check, not a replacement for browser end-to-end testing.

## API map

All protected routes require a valid bearer token. Exact permissions are enforced by the API; this table is a navigation guide, not a substitute for authorization.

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
| `GET` | `/api/escrow/buyer` | List the authenticated buyer's escrows |
| `GET` | `/api/escrow/seller` | List the authenticated seller's escrows |
| `GET` | `/api/escrow/admin` | Admin escrow/dispute view |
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

Run the backend suite from the repository root with Java 25:

```bash
./mvnw -f backend/pom.xml test
```

On Windows PowerShell:

```powershell
.\mvnw.cmd -f backend/pom.xml test
```

The backend test suite covers areas including escrow transitions and expiry, idempotent initiation, ledger balance and rollback, concurrent release, Kafka consumer deduplication, authorization, login rate limiting, and registration roles. The GitHub Actions workflow also runs frontend lint/build checks and builds both Docker images.

Tests are software checks only; passing tests do not make this demo suitable for handling real money or sensitive data.

## Deployment

### Render demo

The [`render.yaml`](render.yaml) Blueprint describes the API and static frontend services. Deployment requires the appropriate private environment variables in Render; **never commit secret values or paste them into chat**. The current Blueprint has `autoDeploy: false`, so a Git push alone does not trigger a deploy—use Render's manual deploy controls and verify both services after changes.

The API health endpoint is available at:

<https://revertpay-demo-api.onrender.com/actuator/health>

A free host may sleep or take time to wake. An external uptime monitor checks endpoint availability only; it does not test the frontend, a full escrow flow, or notification delivery.

### Self-hosted Docker Compose

For the Caddy-fronted VM scaffold, see [`docs/deployment/oracle-vm.md`](docs/deployment/oracle-vm.md) and [`docker-compose.prod.yml`](docker-compose.prod.yml). The production Compose design exposes Caddy on ports 80/443; PostgreSQL, Redis, Kafka, and the backend remain private on Docker networks. Use only infrastructure you can keep free if possible, and do not open database, broker, cache, or backend ports to the public internet.

Kubernetes manifests are in [`k8s/`](k8s/); treat them as deployment scaffolding that still requires environment-specific configuration and validation.

## Admin setup

Public registration is for buyers and sellers only. To make an already registered, controlled account an admin, use the SQL editor for the **dedicated `revertpay-demo` database** (not a shared/default database), substituting an email you control:

```sql
UPDATE users
SET role = 'ADMIN'
WHERE lower(email) = lower('your-controlled-admin@example.com')
RETURNING id, email, role;
```

The statement promotes an existing account; it does not create an account or set its password. Sign out and sign back in after a role change so the session gets a fresh JWT. Never enable public Admin self-registration.

## Repository map

```text
.
├── backend/                 Spring Boot API, domain logic, and tests
├── frontend/                React + Vite application
├── deploy/                  Caddy reverse-proxy configuration
├── docs/
│   ├── assets/              Animated SVG architecture and escrow diagrams
│   ├── deployment/          VM deployment notes
│   ├── learning/            Step-by-step engineering guide
│   ├── learning-material/   Topic-based learning notes
│   └── course/              Extended course material and PDFs
├── k8s/                     Kubernetes manifests
├── docker-compose.yml       Local development stack
├── docker-compose.prod.yml  Private-network, Caddy-fronted stack
├── render.yaml              Render Blueprint
└── .github/workflows/       CI checks
```

## Safety and limitations

- RevertPay is an educational portfolio/demo simulation, **not production financial infrastructure**.
- Never enter real payment-card details, bank credentials, personal financial information, or sensitive customer data.
- Demo balances are fictional ledger credits. There is no actual payment processor, custody, bank settlement, or guarantee of funds.
- Put deployment secrets in the relevant provider's private environment settings. Keep them out of Git, screenshots, issue reports, and chat.
- Use the dedicated demo database. Do not point this application at shared or unrelated databases.
- Public URLs, free-tier availability, and provider limits can change; verify the service status before relying on a demo link.

---

<div align="center">

**Built to make the full lifecycle visible: request → confirmation → ledger movement → outcome → notification.**

</div>
