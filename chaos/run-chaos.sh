#!/usr/bin/env bash
# Chaos scenarios against the payment dependency via Toxiproxy.
# Usage: ./chaos/run-chaos.sh {latency|timeout|down|reset|status}
set -euo pipefail

TOXIPROXY=${TOXIPROXY_URL:-http://localhost:8474}
PROXY=payment

usage() {
  cat <<EOF
Usage: $0 <scenario>

Scenarios:
  latency   Add 2.5s (+/-500ms jitter) latency to payment calls.
            App read timeout is 3s -> part of the traffic starts failing (503).
  timeout   Payment connections hang and are cut after 100ms (hard failure).
  down      Disable the proxy entirely (connection refused).
  reset     Remove all toxics and re-enable the proxy.
  status    Show current proxy and toxics.
EOF
  exit 1
}

require_toxiproxy() {
  if ! curl -sf "${TOXIPROXY}/proxies" > /dev/null; then
    echo "ERROR: Toxiproxy API not reachable at ${TOXIPROXY}. Is docker compose up?" >&2
    exit 1
  fi
}

[ $# -eq 1 ] || usage
require_toxiproxy

case "$1" in
  latency)
    curl -sf -X POST "${TOXIPROXY}/proxies/${PROXY}/toxics" \
      -H 'Content-Type: application/json' \
      -d '{"name":"payment-latency","type":"latency","stream":"downstream","attributes":{"latency":2500,"jitter":500}}' > /dev/null
    echo "Latency toxic applied: 2500ms +/- 500ms on ${PROXY}."
    ;;
  timeout)
    curl -sf -X POST "${TOXIPROXY}/proxies/${PROXY}/toxics" \
      -H 'Content-Type: application/json' \
      -d '{"name":"payment-timeout","type":"timeout","stream":"downstream","attributes":{"timeout":100}}' > /dev/null
    echo "Timeout toxic applied: connections dropped after 100ms on ${PROXY}."
    ;;
  down)
    curl -sf -X POST "${TOXIPROXY}/proxies/${PROXY}" \
      -H 'Content-Type: application/json' \
      -d '{"enabled":false}' > /dev/null
    echo "Proxy ${PROXY} disabled (connection refused)."
    ;;
  reset)
    for toxic in $(curl -sf "${TOXIPROXY}/proxies/${PROXY}/toxics" | grep -o '"name":"[^"]*"' | cut -d'"' -f4); do
      curl -sf -X DELETE "${TOXIPROXY}/proxies/${PROXY}/toxics/${toxic}" > /dev/null
      echo "Removed toxic: ${toxic}"
    done
    curl -sf -X POST "${TOXIPROXY}/proxies/${PROXY}" \
      -H 'Content-Type: application/json' \
      -d '{"enabled":true}' > /dev/null
    echo "Proxy ${PROXY} re-enabled. Steady state restored."
    ;;
  status)
    curl -sf "${TOXIPROXY}/proxies/${PROXY}"
    echo
    ;;
  *)
    usage
    ;;
esac
