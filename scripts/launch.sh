#!/bin/sh
# Keep Java as a child so the demo can send SIGKILL inside the PID namespace.
java -jar /app/document-processor.jar "$@" &
child=$!
trap 'kill -TERM "$child" 2>/dev/null || true' TERM INT
printf '%s\n' "$child" > /tmp/processor.pid
wait "$child"
status=$?
if kill -0 "$child" 2>/dev/null; then
    wait "$child"
    status=$?
fi
exit "$status"
