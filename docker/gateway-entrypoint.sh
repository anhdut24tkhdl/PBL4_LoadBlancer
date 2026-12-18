#!/usr/bin/env bash
set -euo pipefail

keystore="${GATEWAY_TLS_KEYSTORE:?Set GATEWAY_TLS_KEYSTORE}"
if [[ ! -f "$keystore" || ! -r "$keystore" ]]; then
    printf 'Keystore phải là tệp có thể đọc: %s\n' "$keystore" >&2
    exit 1
fi

exec java -cp classes Gateway.GatewayServer "$@"