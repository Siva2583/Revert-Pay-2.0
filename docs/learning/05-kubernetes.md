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

## Scheduling, namespaces and configuration discipline

A cluster scheduler places pods based partly on CPU/memory requests, node capacity, affinity and taints/tolerations. A request is the resource reservation/scheduling signal; it is not necessarily a hard cap. A limit constrains usage, with CPU usually throttled and memory overage commonly resulting in process termination. If backend requests are set too low, nodes can be overcommitted and latency rises; if too high, pods remain Pending despite available actual usage. Resource settings should be derived from load tests and observed distributions, not copied as universal constants.

Namespaces divide names and policy scope, not hard security boundaries by themselves. NetworkPolicy may restrict pod connectivity if the cluster CNI enforces it. ServiceAccounts determine pod API identity; a backend that does not need Kubernetes API access should not receive broad permissions. RBAC should grant least privilege. Image pull secrets, admission policy, TLS and secret encryption need explicit handling. A Kubernetes Secret is base64 encoded in manifests by default, not encrypted merely by encoding; restrict RBAC and configure encryption at rest in the control plane.

ConfigMap and Secret environment variables are generally read when a container starts; changing the object does not necessarily update an existing process environment. A projected volume can update files eventually, but the application must reload them. Rotation therefore needs a rollout/reload mechanism. Avoid putting secrets into command arguments, shell histories, events, crash dumps, or rendered manifests committed to Git.

## Service routing and graceful termination

A ClusterIP Service selects pods by labels and exposes a stable virtual address. The endpoints list reflects readiness. A selector typo can yield a healthy Deployment with a Service that has no endpoints; inspect `kubectl get endpointslices` or the corresponding endpoint resource. Ingress routes HTTP through a controller, but controller-specific annotations and TLS management are implementation-specific. LoadBalancer availability depends on the cluster provider; a local cluster may need a tunnel or port-forward.

During pod termination, Kubernetes marks it terminating and eventually sends a termination signal. Endpoint removal and application shutdown are not instantaneous in every network path. Configure `terminationGracePeriodSeconds`, application graceful shutdown, and a `preStop` hook only when justified; a long sleep is not a substitute for connection draining. The app should stop accepting new work, allow bounded in-flight transactions to finish, close pools, and exit before forced termination. A client may still experience a dropped response after DB commit, so request idempotency remains important.

## Rollout safety and migration choreography

A rolling update can have old and new pods simultaneously. Readiness removes a pod from new routing but does not stop already-running requests. `maxUnavailable: 0` plus `maxSurge: 1` can preserve capacity but requires cluster resources for the extra pod. If the new image never becomes ready, rollout can stall; use progress deadlines and inspect events, image pull errors and probe logs. Rollback restores a prior pod template, not necessarily a compatible database schema or side effects already performed.

Use expand-and-contract migrations. For an example new ledger column: add it nullable/default-compatible; deploy code that can read both old/new representation and write the new field; backfill existing records in bounded batches; verify; deploy code that no longer needs old representation; only later drop old schema. For enum/state changes, old pods may not understand new values during a rolling deployment. Coordinate data writes with version compatibility, not only DDL ordering. The repository currently uses Hibernate `ddl-auto=update`; production migration tooling and migration files are not present in the inspected tree.

A Deployment rollback cannot undo a committed escrow release or Kafka event. Application rollback is code rollback, not business-state rollback. Financial correction requires compensating entries and an audit trail. Release plans should include schema compatibility, event schema compatibility, idempotency behavior and a recovery owner.

## PostgreSQL placement and managed services

A PVC claims storage through the cluster's storage class, but durability depends on the storage provider, replication, snapshots and failure domains. A StatefulSet can recreate a database pod with stable identity and reattach a claim; it does not ensure a correct primary/replica topology, promote a replica safely, protect backups, or restore a consistent point in time. Backups must be tested by restoring into an isolated environment. Persistent disk alone cannot recover accidental deletes or logical corruption.

Managed PostgreSQL is often more reasonable for a student project intended to demonstrate application engineering: it provides a managed patch/backup/failover surface while the application still needs schema migrations, connection limits, TLS, credentials, observability and restore verification. Avoid running a production database in the same small cluster without expertise in storage, operators, failure domains and recovery objectives. A Deployment with three backend pods and one PostgreSQL PVC is not a highly available system.

## HPA and database connection math

If each backend pod has a pool maximum of 20 and HPA scales to 10 replicas, the theoretical backend pool budget alone is 200 connections, before jobs, migrations, monitoring and administrative clients. PostgreSQL `max_connections` is finite and each connection costs resources. Set pool limits with maximum replica count in mind, use a connection proxy when appropriate, and cap HPA scale based on downstream capacity. Autoscaling on CPU can worsen a DB bottleneck: adding pods creates more concurrent queries, increases lock contention, and makes CPU look busier.

HPA metrics are sampled and scaling takes time. It cannot react instantly to a sudden burst and can oscillate if thresholds/behavior are poorly tuned. Queue-based systems may scale on lag, but that requires appropriate metrics adapter and partition capacity. More consumer replicas than partitions cannot increase parallelism. Rate limiting, backpressure and bounded queues protect dependencies while scaling catches up.

## Pod-level incident triage

1. Verify cluster context and namespace before any mutation.
2. `kubectl get deployment,replicaset,pod,svc -n <namespace>` to compare desired and observed state.
3. `kubectl describe pod` for scheduling, image pull, probe and OOM events.
4. `kubectl logs --previous` after restart; correlate app logs with deployment revision.
5. Check readiness endpoints/service endpoints and network policies before assuming application code is broken.
6. Check resource metrics and DB connection pool/latency before scaling replicas.
7. Inspect rollout history and recent image/config changes; rollback only if rollback is compatible with DB and event schemas.
8. Preserve evidence and communicate customer impact; don't repeatedly delete pods as a debugging strategy.

`kubectl top` depends on metrics-server and can lag. It is useful for a snapshot, not a full profiler. Events expire; capture them during incidents. `kubectl exec` may fail for distroless images; add proper diagnostics/ephemeral debug containers under controlled policy rather than permanently shipping an unnecessary shell.

## Safer local experiments and cleanup

Before experiments, verify `kubectl config current-context` and namespace; use a uniquely named local cluster. Kind/Minikube resources are not the same as a production context. Avoid commands such as `kubectl delete namespace default` or broad label selectors. When a rollout is broken, inspect before undoing; `rollout undo` may restore an old image but not secret/config changes if those are separate objects. After each lab, restore manifests from version control and verify the expected replica count and ready endpoints.

A resource-pressure exercise should use a disposable workload with a tiny memory limit rather than the real backend database or shared cluster. Observe `Last State: Terminated`, reason `OOMKilled`, and restart count; then remove the test workload. Do not create node-wide pressure as a student exercise. A liveness-probe experiment should be brief and local; a bad liveness check can create an intentional restart loop. Restore it immediately, then verify recovery through readiness and rollout status.

## Assessment: reason from desired state

When a pod is Pending, likely causes include insufficient requested resources, node selector/affinity mismatch, unbound PVC, or taints; a restart loop instead suggests process exit, liveness failure, or OOM. `ImagePullBackOff` points to image name/tag/registry authentication/network. `CrashLoopBackOff` is a backoff state, not a root cause. `Ready 0/1` suggests readiness failure and may mean it receives no Service traffic even though the container runs. These conditions have different evidence and fixes; treating all of them as “Kubernetes is broken” misses the useful diagnosis.

## Why Kubernetes does not remove distributed-systems problems

A Service can distribute requests to any ready replica. It does not know that two HTTP requests represent the same business intent. A Deployment can replace a pod while an old network connection is still completing. A readiness transition can happen after a client request has already reached the pod. A node can disappear after the database committed but before the response arrived. Therefore at-least-once request delivery is normal in failure conditions, not an edge case Kubernetes can “solve.” Durable idempotency keys, transaction boundaries and database constraints remain necessary.

Likewise, pod rescheduling does not imply a background job runs once. If every replica starts the same scheduler, each may trigger the same expiry scan. The current repository has scheduled escrow-related code; when scaling it, examine scheduler coordination and database claiming semantics directly. A leader-election or distributed scheduler can reduce duplicate work, but each job must remain safe if duplicated or interrupted. A Kubernetes CronJob can also retry jobs; configure concurrency policy and idempotency rather than assuming a single execution.

## More interview depth

**Why separate startup probe from liveness?** A slow but healthy application should receive time to initialize without liveness killing it before it can start. Once startup succeeds, liveness can detect a later stuck process. Readiness separately decides traffic eligibility throughout. **Can a readiness probe block a rollout?** Yes: new replicas never become ready, and progress deadline may be exceeded. That protects traffic from an unready version but requires operators to inspect why.

**What does `maxUnavailable: 0` guarantee?** It tells the Deployment controller not to intentionally reduce available replicas below the desired count during the rolling update, assuming availability is computed through readiness. It cannot guarantee the cluster has resources for surge pods, that existing pods remain healthy, or that dependencies can handle doubled load.

**How do you deploy schema changes with old/new pods?** Expand schema first, make new code compatible with old representation, roll out, backfill and verify, then contract only after old code is gone and rollback window is understood. A database rollback is not always safe or possible; forward-fix and backup restoration are separate strategies.

**Why can a pod be Running but unavailable?** Container process is alive, but readiness may fail, the Service selector may be wrong, or networking may be blocked. Running is a lifecycle phase, not proof of user request success.

**How do you limit blast radius?** Namespaces plus RBAC/network policy/resource quotas, least-privilege service accounts, progressive rollout, bounded resource requests, and safe dependency timeouts all help. None replaces application-level authorization or database controls.

## Configuration examples: service and secret references

A backend Service typically selects pods with the same stable label declared in the Deployment template and exposes the application port inside the cluster. The selector must match exactly. An illustrative service is:

```yaml
apiVersion: v1
kind: Service
metadata:
  name: revertpay-backend
spec:
  selector:
    app: revertpay-backend
  ports:
    - name: http
      port: 80
      targetPort: http
  type: ClusterIP
```

This routes only to ready endpoints and is internal by default. External HTTP access needs an Ingress controller or load balancer appropriate to the cluster. Do not expose PostgreSQL publicly just to make local debugging convenient.

A Secret reference can inject configuration values by key, but the Secret object must be created and protected separately. Do not paste base64 “encoded” secrets into committed YAML and call them encrypted. For local labs, create a throwaway Secret and delete it after confirming cluster context; production should use a managed secret workflow and rotation policy. The application currently reads datasource and JWT environment placeholders from properties, but exact deployment variable names must align with Spring property binding and be verified at startup.

A valid manifest should be rendered and reviewed before apply. Use `kubectl diff -f ...` where supported, and inspect the namespace/context. Apply a narrow file rather than a broad directory containing unknown resources. Observe the rollout until ready, then verify service endpoints and execute a harmless health request. Rollback plans should include both application revision and configuration/schema consequences.

## Chapter wrap-up: availability is a measured outcome

A production readiness review should include deployment health, stable Service endpoints, realistic resource requests, graceful termination, dependency timeout behavior, PostgreSQL capacity, backup/restore evidence, schema migration compatibility, and alerts that reach an owner. Replica count alone is not an availability objective. Define recovery time and recovery point expectations, then test the mechanisms that meet them. For this repository, those deployment controls are future work: no Kubernetes resources or container build are present, and the course's YAML is an instructional starting point requiring validation against the chosen cluster and actual application health endpoints.

## Final Kubernetes principle

Kubernetes provides process orchestration and traffic eligibility signals. It can replace a failed pod, but the request that pod was handling may have an ambiguous outcome. Preserve operation identity across retries, make state transitions atomic, and keep health signaling truthful. When an incident occurs, inspect the reconciliation state and the application/database state separately; “pod healthy” and “escrow correct” are different assertions.

For a student portfolio, a local cluster deployment is evidence of learning and repeatability, not proof of production operations. Say what cluster you ran, what failure you injected, and what the observed controller did; avoid claims such as highly available unless storage, database failover and recovery have actually been exercised.

## Cluster reliability versus application reliability

Node failure can evict several pods at once; three replicas placed on one node are not three independent failure domains. Anti-affinity or topology spread constraints can distribute replicas, but may leave pods Pending if the cluster lacks capacity. PodDisruptionBudgets can limit voluntary disruptions during maintenance, but do not prevent involuntary node failures and should not be used to block urgent repair indefinitely. Availability planning includes zones, spare capacity, dependency placement and controlled maintenance.

A readiness probe that checks only whether the JVM answers may route traffic before the database pool is initialized. A readiness probe that checks every dependency can mark all pods unavailable during a downstream outage. Define readiness based on the pod's ability to serve its class of requests and the fallback policy. Consider separate health endpoints/health groups for liveness and readiness, and ensure probe timeouts/frequencies do not create a thundering herd against PostgreSQL.

HPA and rollout interact: a rollout creates surge pods while HPA may also increase desired replicas. Budget node resources and database connections for the combined maximum. Capacity tests should include the deployment transition, not only steady-state replica count. For RevertPay, a release path remains protected by database invariants during the period when old/new pods coexist; deployment mechanics cannot replace that protection.

A pod's green status is one signal; reconcile it with endpoint readiness, request success, DB health and business invariants.
