#!/bin/sh
set -u

PORT="${IPERF3_PORT:-5201}"
STOP_REQUESTED=0
CHILD_PID=""

handle_signal() {
    STOP_REQUESTED=1
    echo "[$(date -Iseconds)] Shutdown signal received, stopping iperf3..."
    if [ -n "$CHILD_PID" ] && kill -0 "$CHILD_PID" 2>/dev/null; then
        kill -TERM "$CHILD_PID" 2>/dev/null || true
    fi
}

trap handle_signal TERM INT

while [ "$STOP_REQUESTED" -eq 0 ]; do
    echo "[$(date -Iseconds)] Starting iperf3 server on port $PORT..."
    iperf3 -s -p "$PORT" "$@" &
    CHILD_PID=$!
    wait "$CHILD_PID"
    EXIT_CODE=$?
    CHILD_PID=""

    if [ "$STOP_REQUESTED" -ne 0 ]; then
        break
    fi

    echo "[$(date -Iseconds)] iperf3 exited unexpectedly (code $EXIT_CODE). Restarting in 1s..."
    sleep 1
done

echo "[$(date -Iseconds)] iperf3 supervisor stopped cleanly."
