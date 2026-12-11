#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

cluster="${KIND_CLUSTER:-document-recovery}"
context="kind-$cluster"
namespace="document-recovery-$(date +%s)-$$"
port="${API_PORT:-18080}"
mkdir -p recovery-results
forward_pid=""

cleanup() {
    status=$?
    if [[ -n "$forward_pid" ]]; then
        kill "$forward_pid" 2>/dev/null || true
    fi
    if (( status != 0 )); then
        kubectl --context "$context" -n "$namespace" get pods -o wide >&2 || true
        kubectl --context "$context" -n "$namespace" logs deployment/worker --tail=100 >&2 || true
        kubectl --context "$context" -n "$namespace" logs deployment/worker --previous --tail=100 >&2 || true
        cat recovery-results/kind-port-forward.log >&2 || true
    fi
    kubectl --context "$context" delete namespace "$namespace" --wait=false || true
    exit "$status"
}

docker build --target "${BUILD_TARGET:-application}" --tag durable-document-processor:local .
kind load docker-image durable-document-processor:local --name "$cluster"
kubectl --context "$context" create namespace "$namespace"
trap cleanup EXIT
kube=(kubectl --context "$context" -n "$namespace")
"${kube[@]}" apply -f k8s/application.yaml
"${kube[@]}" set env deployment/worker PROCESSOR_DEMO_FIRST_ATTEMPT_DELAY=45s PROCESSOR_LEASE=8s
"${kube[@]}" rollout status statefulset/postgres --timeout=150s
"${kube[@]}" rollout status deployment/api --timeout=180s
"${kube[@]}" rollout status deployment/worker --timeout=180s
"${kube[@]}" port-forward --address 127.0.0.1 service/api "$port:8080" \
    > recovery-results/kind-port-forward.log 2>&1 &
forward_pid=$!
python3 scripts/recovery_demo.py kubernetes \
    --context "$context" --namespace "$namespace" \
    --base-url "http://127.0.0.1:$port" \
    --report recovery-results/kubernetes.json
