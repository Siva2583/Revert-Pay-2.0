# RevertPay 2.0 Engineering Learning Guide

Welcome! This guide teaches **Testing, Docker, Redis, Kafka, and Kubernetes** using the real **RevertPay 2.0** codebase on this branch—no textbook fluff, just failure stories, real code, and hands-on experiments.

## Reading Order & Time Estimates

| Part | File | Topic | Est. Time |
|---|---|---|---|
| **0** | [00-big-picture.md](00-big-picture.md) | The Big Picture: Tracing "Release Escrow" End-to-End | 10 min |
| **1** | [01-testing.md](01-testing.md) | Testing: JUnit 5, Mockito, Testcontainers, Slices, Concurrency | 25 min |
| **2** | [02-docker.md](02-docker.md) | Docker & Compose: Multi-stage, Non-root, Healthchecks | 20 min |
| **3** | [03-redis.md](03-redis.md) | Redis: Lua Distributed Locks, Rate Limiting, Safe Caching | 25 min |
| **4** | [04-kafka.md](04-kafka.md) | Kafka: Transactional Outbox, `SKIP LOCKED`, Idempotent Consumer | 30 min |
| **5** | [05-kubernetes.md](05-kubernetes.md) | Kubernetes: Pods, Probes, StatefulSets, HPA, Ingress | 25 min |
| **6** | [06-putting-it-together.md](06-putting-it-together.md) | Incident Drills, 2-Week Study Plan, Resume & Interview Pitch | 20 min |
