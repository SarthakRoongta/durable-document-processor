#!/usr/bin/env python3
"""Prove recovery and deduplication against a disposable demo deployment."""
import argparse
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.error
import urllib.request
import uuid


DOCUMENT = b"one durable result\n"
REQUEST_COUNT = 8


def run(command, *, check=True):
    return subprocess.run(
        command, check=check, text=True, capture_output=True, timeout=25
    ).stdout.strip()


def wait_for(label, predicate, timeout=65):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        result = predicate()
        if result:
            return result
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {label}")


def request(base_url, path, *, key=None, body=None):
    headers = {}
    if key is not None:
        headers = {"Idempotency-Key": key, "Content-Type": "text/plain; charset=utf-8"}
    req = urllib.request.Request(f"{base_url}{path}", data=body, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=8) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)


class Runtime:
    def __init__(self, args):
        self.kind = args.runtime == "kubernetes"
        if self.kind:
            if not args.context or not args.context.startswith("kind-"):
                raise ValueError("Use a disposable kind context")
            if not args.namespace or not args.namespace.startswith("document-recovery-"):
                raise ValueError("Use the namespace created by the demo script")
            self.command = ["kubectl", "--context", args.context, "-n", args.namespace]
        else:
            if not args.project or not args.project.startswith("document-recovery-"):
                raise ValueError("Use the Compose project created by the demo script")
            self.command = ["docker", "compose", "--project-name", args.project]

    def worker(self):
        if self.kind:
            pods = json.loads(run(self.command + ["get", "pod", "-l", "app=worker", "-o", "json"]))
            active = [pod for pod in pods["items"] if not pod["metadata"].get("deletionTimestamp")]
            if len(active) != 1 or not active[0]["status"].get("containerStatuses"):
                return None
            pod = active[0]
            state = pod["status"]["containerStatuses"][0]
            return {
                "identity": pod["metadata"]["uid"],
                "name": pod["metadata"]["name"],
                "restartCount": state["restartCount"],
                "previousExitCode": state.get("lastState", {}).get("terminated", {}).get("exitCode"),
                "ready": state.get("ready", False),
            }

        container = run(self.command + ["ps", "-a", "-q", "worker"])
        if not container:
            return None
        status = json.loads(run(["docker", "inspect", container]))[0]
        return {
            "identity": container,
            "name": status["Name"],
            "restartCount": status["RestartCount"],
            "ready": status["State"]["Running"],
        }

    def kill_worker(self, worker):
        # The Java process is a child of the container entrypoint, so SIGKILL
        # works within the container PID namespace and bypasses shutdown hooks.
        if self.kind:
            command = self.command + ["exec", worker["name"], "-c", "worker", "--"]
        else:
            command = self.command + ["exec", "-T", "worker"]
        run(command + ["sh", "-c", 'kill -KILL "$(cat /tmp/processor.pid)"'], check=False)

    def counts(self, job_id):
        checked_id = str(uuid.UUID(job_id))
        statement = (
            "SELECT (SELECT count(*) FROM document_jobs WHERE id = '{id}'), "
            "(SELECT count(*) FROM document_results WHERE job_id = '{id}');"
        ).format(id=checked_id)
        if self.kind:
            command = self.command + ["exec", "postgres-0", "--"]
        else:
            command = self.command + ["exec", "-T", "postgres"]
        result = run(command + ["psql", "-U", "documents", "-d", "documents", "-At", "-c", statement])
        return tuple(map(int, result.split("|")))


def demonstrate(args):
    runtime = Runtime(args)
    base = args.base_url.rstrip("/")
    key = f"crash-demo-{uuid.uuid4().hex}"

    def api_ready():
        try:
            return request(base, "/actuator/health/readiness")[0] == 200
        except (urllib.error.URLError, TimeoutError, ConnectionResetError):
            return False

    wait_for("API readiness", api_ready)
    original = wait_for("worker readiness", lambda: state if (state := runtime.worker()) and state["ready"] else None)
    with concurrent.futures.ThreadPoolExecutor(max_workers=REQUEST_COUNT) as pool:
        submissions = list(pool.map(
            lambda _: request(base, "/jobs", key=key, body=DOCUMENT), range(REQUEST_COUNT)
        ))
    statuses = sorted(status for status, _ in submissions)
    if statuses != [200] * (REQUEST_COUNT - 1) + [202]:
        raise RuntimeError(f"Unexpected submission statuses: {statuses}")
    ids = {body["id"] for _, body in submissions}
    if len(ids) != 1:
        raise RuntimeError(f"Duplicate submissions created {len(ids)} jobs")
    job_id, = ids
    path = f"/jobs/{job_id}"
    print(f"{REQUEST_COUNT} concurrent submissions returned job {job_id}", flush=True)

    def first_claim():
        status, job = request(base, path)
        if status == 200 and job["status"] == "PROCESSING" and job["attempts"] == 1:
            return job if job["result"] is None else None
        if status == 200 and (job["attempts"] > 1 or job["status"] in {"SUCCEEDED", "FAILED"}):
            raise RuntimeError(f"Job advanced before the crash: {job['status']} on attempt {job['attempts']}")
        return None

    wait_for("first worker claim with no output", first_claim)
    if runtime.counts(job_id) != (1, 0):
        raise RuntimeError("The job must have zero persisted outputs before the crash")
    print("Attempt 1 holds a lease and has written zero outputs. Sending SIGKILL.", flush=True)
    killed_at = time.monotonic()
    runtime.kill_worker(original)

    def restarted():
        current = runtime.worker()
        if not current or current["identity"] != original["identity"]:
            return None
        if not current["ready"] or current["restartCount"] <= original["restartCount"]:
            return None
        if runtime.kind and current["previousExitCode"] != 137:
            raise RuntimeError(f"Expected Kubernetes exit code 137, got {current['previousExitCode']}")
        return current

    recovered = wait_for("worker container restart", restarted)

    def finished():
        status, job = request(base, path)
        if status == 200 and job["status"] == "FAILED":
            raise RuntimeError(f"Job failed after worker restart: {job['errorCode']}")
        return job if status == 200 and job["status"] == "SUCCEEDED" else None

    completed = wait_for("successful retry", finished)
    elapsed_ms = round((time.monotonic() - killed_at) * 1000)
    expected_result = {
        "text": DOCUMENT.decode(), "wordCount": 3,
        "characterCount": len(DOCUMENT), "pageCount": None,
    }
    if completed["attempts"] != 2 or completed["result"] != expected_result:
        raise RuntimeError("Expected one correct result from attempt 2")
    if completed["inputSha256"] != hashlib.sha256(DOCUMENT).hexdigest():
        raise RuntimeError("Result is associated with the wrong input")
    replay_status, replay = request(base, "/jobs", key=key, body=DOCUMENT)
    if replay_status != 200 or replay != completed:
        raise RuntimeError("A post-recovery replay changed the job or its output")
    conflict, _ = request(base, "/jobs", key=key, body=b"different document")
    if conflict != 409:
        raise RuntimeError("Reusing the key with different bytes must return 409")
    jobs, results = runtime.counts(job_id)
    if (jobs, results) != (1, 1):
        raise RuntimeError(f"Expected one job and one stored result, found {(jobs, results)}")

    return {
        "runtime": args.runtime,
        "jobId": job_id,
        "concurrentSubmissions": REQUEST_COUNT,
        "jobCount": jobs,
        "attempts": completed["attempts"],
        "resultCountBeforeKill": 0,
        "resultCountAfterRecoveryAndReplay": results,
        "workerRestartsObserved": recovered["restartCount"] - original["restartCount"],
        "workerExitCode": recovered.get("previousExitCode"),
        "conflictingReplayStatus": conflict,
        "recoveryMilliseconds": elapsed_ms,
        "revision": os.environ.get("GITHUB_SHA"),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", choices=("compose", "kubernetes"))
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--context")
    parser.add_argument("--namespace")
    parser.add_argument("--project")
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    report = json.dumps(demonstrate(args), indent=2)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(report + "\n", encoding="utf-8")
    print(report)


if __name__ == "__main__":
    main()
