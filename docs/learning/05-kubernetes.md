# Part 5: Kubernetes

Your backend crashes at 3:00 AM. If it's running as a bare `java -jar` on a VM, it stays dead until you wake up. And during a flash sale, 1 instance melts under traffic. Kubernetes (K8s) is a **self-healing orchestrator** that restarts dead containers, scales replicas, and routes traffic zero-downtime.

## 1. Objects Mapped to `k8s/`
| Object | File | What It Does |
|---|---|---|
| **Namespace** | `k8s/namespace.yaml` | Isolates all RevertPay resources in `revertpay` |
| **ConfigMap** | `k8s/configmap.yaml` | Non-secret env vars (`DB_URL`, `REDIS_HOST`, `KAFKA_BOOTSTRAP_SERVERS`) |
| **Secret** | `k8s/secret.yaml` | Sensitive creds (`DB_PASSWORD`, `JWT_SECRET`) injected via `secretKeyRef` |
| **StatefulSet + PVC** | `k8s/postgres.yaml` | Stable network ID + persistent 5Gi disk for Postgres |
| **Deployment + Service** | `k8s/backend.yaml`, `k8s/redis.yaml`, `k8s/kafka.yaml` | Manages stateless pods + internal DNS (`backend:8080`) |
| **ClusterIP vs LoadBalancer** | `k8s/frontend.yaml` | `ClusterIP` is internal-only; `Ingress` routes `/` -> `frontend` and `/api` -> `backend` |
| **HPA** | `k8s/backend.yaml` | Auto-scales `backend` from 2 to 6 pods when CPU > 70% |

## 2. Readiness vs Liveness Probes
- **Readiness probe (`/actuator/health`):** "Should this pod receive traffic?" If it fails, K8s removes the pod from the Service endpoints (no 502s during startup!).
- **Liveness probe (`/actuator/health`):** "Is this pod deadlocked?" If it fails, K8s **restarts** the container.
- **The Trap:** If your liveness probe checks Postgres and Postgres blips for 10 seconds, K8s restarts *every* backend pod simultaneously—causing a **restart storm**. Keep liveness lightweight!

## 3. Rolling Updates & Zero Downtime
`k8s/backend.yaml` sets `maxUnavailable: 0, maxSurge: 1`. K8s boots 1 new pod, waits for its **readiness probe** to pass, and *only then* terminates an old pod.

## 4. Why Postgres Is a StatefulSet (and Why Prod DBs Often Aren't in K8s)
Deployments treat pods as cattle (ephemeral). Databases need stable storage (`PersistentVolumeClaim`) and ordered startup (`StatefulSet`). In production, teams often use managed RDS/Cloud SQL instead of self-hosting Postgres in K8s to avoid managing backups, failover, and storage IOPS.

## 5. Requests vs Limits & `OOMKilled`
- `requests: memory: 512Mi` -> Scheduler guarantees at least 512Mi.
- `limits: memory: 1Gi` -> Kernel kills the pod (`OOMKilled`, exit 137) if it exceeds 1Gi.
Combined with `-XX:MaxRAMPercentage=75.0` from Part 2, the JVM caps its heap at ~750Mi, leaving 250Mi for metaspace/threads.

## 6. Break It on Purpose
Using `minikube` or `kind`:
```bash
kubectl apply -k k8s/
kubectl delete pod -l app=backend -n revertpay
kubectl get pods -n revertpay -w
```
**Observe:** K8s immediately spawns a replacement pod to maintain `replicas: 2`.

## 7. `kubectl` Debugging Cheatsheet
| Command | What It Does |
|---|---|
| `kubectl get pods -n revertpay` | List pods and status |
| `kubectl describe pod <name> -n revertpay` | See events, probe failures, `OOMKilled` |
| `kubectl logs -f <name> -n revertpay` | Stream container logs |
| `kubectl port-forward svc/backend 8080:8080 -n revertpay` | Access internal service locally |
| `kubectl rollout undo deployment/backend -n revertpay` | Instant rollback |

## 8. 8 Interview Questions on Kubernetes
1. **Readiness vs Liveness probe?** Readiness controls traffic routing; Liveness controls container restarts.
2. **Why can a DB-dependent liveness probe cause an outage?** A brief DB blip restarts all app pods at once.
3. **Deployment vs StatefulSet?** Deployment is for stateless pods; StatefulSet gives stable identities and persistent volumes.
4. **ClusterIP vs LoadBalancer vs Ingress?** ClusterIP is internal; LoadBalancer exposes a cloud LB; Ingress routes HTTP paths (`/` vs `/api`).
5. **What happens when a pod exceeds its memory limit?** `OOMKilled` (exit code 137).
6. **How does HPA work?** Polls metrics-server (e.g. CPU > 70%) and adjusts `replicas`.
7. **How does K8s achieve zero-downtime deploys?** RollingUpdate with `maxUnavailable: 0` + readiness probes.
8. **ConfigMap vs Secret?** ConfigMap is plain config; Secret is for sensitive values (base64-encoded, can be encrypted at rest with KMS).
