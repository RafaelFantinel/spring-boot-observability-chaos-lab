#!/usr/bin/env bash
# Continuous traffic generator so dashboards have data during chaos runs.
# Usage: ./chaos/load.sh [requests_per_second] (default 5)
set -euo pipefail

APP=${APP_URL:-http://localhost:8080}
RPS=${1:-5}
SLEEP=$(awk "BEGIN {print 1/${RPS}}")

echo "Sending ~${RPS} req/s to ${APP}/api/orders (Ctrl+C to stop)"
while true; do
  curl -s -o /dev/null -w "%{http_code} %{time_total}s\n" \
    -X POST "${APP}/api/orders" \
    -H 'Content-Type: application/json' \
    -H "X-Correlation-Id: load-$(date +%s%N)" \
    -d '{"item":"chaos-widget","amount":42.00}' &
  sleep "${SLEEP}"
done
