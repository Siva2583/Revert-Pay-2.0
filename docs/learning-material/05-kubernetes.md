# Part 5: Kubernetes

## 5.1 Why Orchestration?
**The Story:** Your backend crashes at 3:00 AM on a bare VM and stays dead until morning. Kubernetes restarts crashed containers, scales replicas on traffic spikes, and rolls out updates with zero downtime.

## 5.2–5.5 Core Objects Mapped to `k8s/`
- `k8s/namespace.yaml`: Isolates all resources in `revertpay`.
- `k8s/configmap.yaml` & `k8s/secret.yaml`: Non-secret config vs base64-encoded secrets (`secretKeyRef`).
- `k8s/postgres.yaml`: `StatefulSet` + `PersistentVolumeClaim` (5Gi) + `pg_isready` probes.
- `k8s/redis.yaml` & `k8s/kafka.yaml`: In-cluster Redis and single-node KRaft Kafka.
- `k8s/backend.yaml`: `Deployment` (2 replicas), `Service` (`ClusterIP`), `HorizontalPodAutoscaler` (2–6 pods at 70% CPU).
- `k8s/frontend.yaml`: `ClusterIP` Service + `Ingress` routing `/api` -> `backend:8080` and `/` -> `frontend:80`.

## 5.6 Health & Lifecycle
- **Readiness probe (`/actuator/health`):** Controls whether the pod receives traffic.
- **Liveness probe (`/actuator/health`):** Controls whether K8s restarts the pod. Never make liveness depend on Postgres, or a DB blip causes a cluster-wide restart storm.

## 5.7 Resources & `OOMKilled`
`k8s/backend.yaml` sets `requests: 512Mi` and `limits: 1Gi`. Paired with `-XX:MaxRAMPercentage=75.0`, the JVM stays under 1Gi and avoids `OOMKilled` (exit 137).

## 5.8–5.10 Rollouts, Local Lab & `kubectl` Playbook
- `kubectl apply -k k8s/`
- `kubectl get pods -n revertpay`
- `kubectl describe pod <name> -n revertpay`
- `kubectl logs -f <name> -n revertpay`
- `kubectl rollout undo deployment/backend -n revertpay`
