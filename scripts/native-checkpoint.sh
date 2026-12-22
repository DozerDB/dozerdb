#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
scripts/maven.sh -pl core -am package -DskipTests
scripts/browser.sh install --frozen-lockfile
CI=true scripts/browser.sh build
scripts/browser-jar.sh
scripts/maven.sh --checkout-repository -pl plugin -am install -DskipTests
python3 scripts/check-jars.py
