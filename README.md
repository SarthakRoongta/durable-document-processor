# Durable Document Processor

A Spring Boot API and worker extract text from UTF-8 documents and PDFs. PostgreSQL stores the queue, leases, and results so a worker can die after claiming a job and a replacement can finish it. The recovery demo sends eight concurrent submissions, kills the worker during its first attempt, replays the request after recovery, and counts the result rows directly in PostgreSQL.

## Verified recovery

Both demos passed on GitHub Actions for revision `073c277`. Each run submitted eight concurrent copies of the same document and got one job ID. The worker died with zero outputs committed, recovered on the second attempt, and returned the same result on replay. PostgreSQL held exactly one result row after recovery and replay. Reusing the key with different bytes returned HTTP 409.

| Runtime | Worker restarts | Attempts | Results after replay | Recovery time |
| --- | ---: | ---: | ---: | ---: |
| Docker Compose | 1 | 2 | 1 | 7.87 s |
| Kubernetes (kind) | 1 | 2 | 1 | 8.09 s |

Recovery time measures the interval from issuing SIGKILL to observing success for this test document. Kubernetes reported exit code 137 for the killed worker. All eight Java and PostgreSQL tests passed in the same run. [Passing workflow and JSON reports](https://github.com/SarthakRoongta/durable-document-processor/actions/runs/48859683026)

## Recovery guarantee

1. A unique idempotency key binds the request to a content type and SHA-256 digest. An identical replay returns the original job. A changed request with the same key returns HTTP 409.
2. Workers claim available jobs with `FOR UPDATE SKIP LOCKED`. Each claim increments an attempt number and sets a lease using the database clock.
3. An expired claim is eligible for another worker. A commit checks the attempt number and active lease, so a late worker cannot overwrite a newer attempt.
4. A transaction marks the job complete and inserts its result. The result table has a primary key on the job ID. A failed insert rolls the status update back.
5. The worker rejects malformed documents and retires jobs after the final allowed attempt. The database guarantees one committed result per successful job. Processing itself can run again after a crash.

```mermaid
sequenceDiagram
    participant Client
    participant API as Spring Boot API
    participant DB as PostgreSQL
    participant W1 as First worker
    participant W2 as Restarted worker

    Client->>API: Submit and replay the same document
    API->>DB: Insert once using the idempotency key
    DB-->>Client: Return the same job ID through the API
    W1->>DB: Claim attempt 1
    Note over W1,DB: SIGKILL before any result is written
    W2->>DB: Reclaim after lease expiration
    W2->>DB: Commit attempt 2 and one result in a transaction
    Client->>API: Replay after recovery
    API-->>Client: Return the original job and its single result
```

## Run the crash demo

Docker Compose requires Docker, the Compose plugin, and Python 3.10 or later.

```sh
bash scripts/compose-demo.sh
cat recovery-results/compose.json
```

The Kubernetes demo requires Docker, kind, kubectl, and Python 3.10 or later.

```sh
kind create cluster --name document-recovery
bash scripts/kind-demo.sh
cat recovery-results/kubernetes.json
kind delete cluster --name document-recovery
```

The scripts use synthetic input and disposable resources. The Kubernetes run confirms the same worker pod restarted and its previous container exited with code 137. Both runs check that the result count goes from zero before the kill to exactly one after recovery and replay. The JSON report includes attempts, restart count, the conflict response, and measured recovery time. [Workflow history](https://github.com/SarthakRoongta/durable-document-processor/actions/workflows/recovery.yml)

The demo sets an eight-second lease and pauses first attempts so there is time to observe the crash. The normal deployment uses a 30-second lease and no artificial delay. Use `API_PORT=18081` if the default port is busy.

## Try the API

```sh
docker compose up --build -d
curl -sS   -H 'Idempotency-Key: sample-001'   -H 'Content-Type: text/plain; charset=utf-8'   --data-binary 'One durable result.'   http://127.0.0.1:18080/jobs
curl -sS http://127.0.0.1:18080/jobs/JOB_ID
docker compose down
```

Replace `JOB_ID` with the returned ID. Use `Content-Type: application/pdf` and `--data-binary @document.pdf` for a PDF. The API accepts up to 1 MiB and the worker extracts text from PDFs with up to 100 pages. Results include text and word, character, and PDF page counts. Image-only PDFs require OCR outside this service.

| Request | Response |
| --- | --- |
| New document and idempotency key | `202 Accepted` with a job ID and `Location` |
| Same document with the same key | `200 OK` with the existing job |
| Different document with the same key | `409 Conflict` |
| Read a known job | `200 OK` with status and the result after success |

The deployment is intended for a local demo and the API binds to loopback in Compose. Use synthetic files. Extending it to multiple users would require authentication, tenant-scoped keys and storage, and a document retention policy. Set leases longer than normal processing time. An attempt that outlives its lease can be retried, and an expired attempt cannot commit.

## Tests

`mvn verify` runs the document extraction tests with Java 21. Set `TEST_DATABASE_URL` to a dedicated PostgreSQL test database to also run integration tests for concurrent submissions, stale workers, transaction rollback, and exhausted attempts. These tests clear the jobs and results tables between cases. The GitHub workflow provisions its own test database and runs both container recovery demos.
