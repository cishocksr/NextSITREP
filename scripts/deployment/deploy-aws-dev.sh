#!/usr/bin/env bash
# Owner-operated on the dedicated Development host. No Git update or traffic switch.
set -euo pipefail
umask 077
cd /opt/nextsitrep/app
exec python3 -IB scripts/deployment/release.py "$@"
