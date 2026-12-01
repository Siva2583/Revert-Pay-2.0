# 05 — Kubernetes: keeping the service available without confusing availability with correctness

Your RevertPay backend runs on one server. It crashes at 3 AM; nobody notices until customers complain. Traffic later grows beyond one instance. Kubernetes provides a control loop for scheduling containers, replacing failed pods, routing to ready replicas, and scaling declared workloads. It does not repair a broken release transaction, back up a database automatically, or make a single database highly available.

> [!TIP]
> REALITY CHECK: There is no `k8s/` directory, Dockerfile, Compose manifest, Actuator dependency, or Kubernetes deployment configuration in the inspected repository. The YAML and commands below are proposed teaching examples and are not deployable RevertPay manifests as-is.

## Architecture and reconciliation

```text
kubectl apply desired state
          |
          v
 API server <---- controllers observe current state
   |                    |
 scheduler assigns pod  controller creates/replaces replicas
   |                    |
 worker node: kubelet -> container runtime -> container process
```

The API server authenticates and stores cluster objects. The scheduler selects a node for unscheduled pods based on resources/constraints. Controllers compare desired and observed state and take corrective action. Kubelet on each worker node reconciles assigned pods with the API. The container runtime starts containers. A Deployment says “maintain N replicas of this template”; it is not a script that runs once. Declarative configuration makes desired state reviewable, but secrets, policies, storage, and external dependencies still need management.

## Objects and RevertPay mapping

A **Pod** is the smallest schedulable unit and may restart; it is not a durable identity. A **Deployment** manages stateless backend replicas through a ReplicaSet; a ReplicaSet maintains pod count. A **Service** gives stable virtual discovery and routes to ready endpoints: ClusterIP is internal, LoadBalancer asks the environment for external exposure. **Ingress** configures HTTP routing/TLS through an ingress controller; an Ingress object alone does not install that controller.

A **ConfigMap** holds non-secret configuration; a **Secret** carries sensitive values but needs encryption/access controls and is not safe merely because it is called Secret. A **StatefulSet** supplies stable pod identity/ordered operations and storage associations for stateful workloads. **PersistentVolume (PV)** represents storage; **PersistentVolumeClaim (PVC)** requests it. **HPA** changes desired replicas based on metrics (commonly CPU); metrics server and sensible resource requests are prerequisites. A backend is usually stateless if sessions/files are externalized; PostgreSQL is stateful and needs durable storage, backup and recovery design.

Proposed Deployment excerpt (image, env names, health paths and port must be made real first):

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: revertpay-backend
spec:
  replicas: 3
  selector:
    matchLabels:
      app: revertpay-backend
  template:
    metadata:
      labels:
        app: revertpay-backend
    spec:
      containers:
        - name: backend
          image: revertpay/backend:dev
          ports:
            - name: http
              containerPort: 8080
          resources:
            requests:
              cpu: 250m
              memory: 512Mi
            limits:
              cpu: "1"
              memory: 768Mi
          readinessProbe:
            httpGet:
              path: /actuator/health/readiness
              port: http
            periodSeconds: 5
          livenessProbe:
            httpGet:
              path: /actuator/health/liveness
              port: http
            periodSeconds: 10
          startupProbe:
            httpGet:
              path: /actuator/health
              port: http
            failureThreshold: 30
            periodSeconds: 5
```

This is illustrative and currently fails because the repository does not show Actuator or those health groups. Add and configure the dependency/health groups before using paths; do not point probes at an invented endpoint. Inject DB/JWT credentials from environment/Secret references, not YAML literals.

## Probes: traffic vs restart

Readiness means “send new traffic here.” A failed readiness probe removes the pod from Service endpoints but need not restart it. Liveness means “this process is irrecoverably unhealthy; restart it.” Startup probe gives slow initialization time before liveness checks begin. If liveness checks PostgreSQL directly, a temporary DB outage makes every pod look dead; Kubernetes restarts them into the same outage, creating a restart storm and losing useful recovery capacity. Readiness may include dependency state if the application should stop taking work, but distinguish shallow process health from dependency readiness. Health endpoint design should not overload an already stressed DB with frequent probes.

## Rolling release and schema compatibility

A Deployment RollingUpdate replaces old pods gradually; `maxSurge` permits extra pods during update and `maxUnavailable` bounds unavailable replicas. Check `kubectl rollout status`, `rollout history`, and `rollout undo`. Multiple replicas do not guarantee zero downtime: readiness must be truthful, old pods need graceful shutdown/draining, clients need retries, and the app must tolerate mixed versions.

Database migrations must be backward compatible across the overlap: expand schema (add nullable/new column), deploy code that supports old/new, backfill, then contract later. A new pod may run beside old code during rollout. Avoid Hibernate `ddl-auto=update` as a production deployment plan; this repository currently configures it in `backend/src/main/resources/application.properties`. Sessions should be externalized or stateless (JWT is present in source), and in-flight transactions need bounded graceful termination.

## Database, resources and scale

A PostgreSQL pod with a PVC is still not automatically a robust production database: storage failure, backups, point-in-time recovery, upgrades, replication/failover, monitoring and restore drills matter. Managed PostgreSQL is often a better student-project production choice. If self-hosting, StatefulSet is only a workload primitive; an operator and operational expertise are needed.

CPU requests guide scheduling; CPU limits can throttle. Memory limit breach can terminate process as `OOMKilled`. JVM memory includes heap and native usage; reserve headroom under limit. HPA scales replicas based on observed metrics, but more pods increase DB connections and contention. Autoscaling must account for connection-pool multiplication and downstream capacity. More replicas also mean two pods can handle one escrow simultaneously: database row locks, unique constraints, and idempotency remain necessary. An in-process lock is not distributed coordination.

## Minikube/Kind experiments (proposed)

Prerequisites: Docker runtime, Minikube or Kind, kubectl, and an image built/loaded into that local cluster. There is no image or manifest in this repository yet. After creating a valid image and manifests, use `kubectl apply -f k8s/`, `kubectl get pods -w`, and `kubectl get services`. For Minikube, `minikube image load revertpay/backend:dev`; for Kind, use `kind load docker-image revertpay/backend:dev --name <cluster>`. Check local cluster instructions for the chosen cluster name.

Delete one backend pod with `kubectl delete pod <pod-name>` and observe Deployment create a replacement; expected pod name changes and desired replica count returns. Scale using `kubectl scale deployment/revertpay-backend --replicas=5`; inspect with `kubectl get pods -o wide`. Temporarily make readiness path invalid in a disposable manifest, `kubectl apply -f ...`, inspect Service endpoints and `kubectl describe pod`; pod should remain running but not receive Service traffic. Restore path and rollout.

For liveness failure, use a local-only deliberately invalid probe, observe restart count rise (`kubectl get pods`), then restore immediately. A readiness failure should not restart; liveness failure should. Observe deployment update with `kubectl rollout status deployment/revertpay-backend`, history with `kubectl rollout history deployment/revertpay-backend`, and roll back only the lab using `kubectl rollout undo deployment/revertpay-backend`. Inspect events via `kubectl describe pod` and logs via `kubectl logs <pod> --previous` after a restart. Avoid memory pressure experiments on shared clusters; in a disposable local cluster set an intentionally tiny memory limit and observe `OOMKilled`, then restore resource limits. Clean up with `kubectl delete -f k8s/`; confirm target context before deletion (`kubectl config current-context`).

## Debugging commands

`kubectl get pods/services/deployments -o wide` shows state; `describe` shows events and probe failures; `logs` and `logs -f` show current/streamed output; `logs --previous` gets prior crashed container; `exec -it` opens a process shell (if image includes tools); `port-forward service/...` exposes a local debug port; `apply` reconciles manifests; `delete` removes resources (controllers may recreate pods); `scale` changes replicas; `rollout status/history/undo` inspect and recover deployments; `top` requires metrics-server. Always inspect namespace and context before acting. Never paste secret manifests into tickets/logs.

## Trade-offs and interview preparation: eight questions

1. **What does Kubernetes reconcile?** Desired declared object state against observed cluster state; a Deployment controller recreates missing replicas.
2. **Readiness vs liveness?** Readiness controls traffic eligibility; liveness triggers restart. Confusing them can restart healthy apps during dependency outages.
3. **Does three replicas mean zero downtime?** No—probes, graceful shutdown, compatibility, capacity, routing and client retries all matter.
4. **Why not run PostgreSQL as ordinary Deployment?** Pod identity/storage semantics and failover/backup requirements differ; StatefulSet helps identity but does not supply database HA.
5. **Why can HPA worsen DB incidents?** More pods can multiply connection pools and increase DB load.
6. **What is OOMKilled?** Kernel/container memory enforcement terminated a process; inspect limit and total JVM/native usage.
7. **Why still use DB lock with replicas?** Scheduling can send duplicates to separate pods; PostgreSQL serializes durable state changes.
8. **What makes rolling migration safe?** Expand/contract compatibility across old and new app versions, with recoverable backfills.

## Chapter assessment

1. Why does a Deployment not make PostgreSQL highly available?
2. What happens to traffic on readiness failure versus liveness failure?
3. Why is a bad liveness check on DB dangerous?
4. Why can scaling increase database pressure?
5. Explain expand-and-contract migrations.
6. Code reading: does this repo have a `k8s/` directory?
7. Code reading: what schema auto-management setting is configured?
8. Code reading: is Actuator dependency present in `pom.xml`?
9. Practical: delete a local pod and explain its replacement controller.
10. Practical: design a safe readiness failure experiment and restore plan.

<details><summary>Assessment answers</summary>

1. Deployment supervises backend pods; database durability, replication, backup and failover are separate concerns.
2. Readiness removes traffic; liveness causes restart after configured failures.
3. A DB outage can make all pods restart repeatedly, worsening recovery.
4. More pools/connections and work compete for DB capacity.
5. Add compatible schema first, deploy dual-compatible code, backfill, then remove old schema in a later release.
6. No `k8s/` directory exists in inspected tree.
7. `spring.jpa.hibernate.ddl-auto=update`.
8. No Actuator dependency was found in the inspected POM.
9. Deployment/ReplicaSet sees fewer replicas and creates replacement pod.
10. Change readiness path only in disposable local manifest; inspect endpoints/events; restore valid path and wait ready.

</details>
