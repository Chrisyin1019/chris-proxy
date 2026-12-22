#!/usr/bin/env bash
set -euo pipefail
umask 077
project_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mkdir -p "$project_dir/app/keys"
target="$project_dir/app/keys/chrisproxy-dev.keystore"
if [[ -e "$target" ]]; then
  echo "Project development key already exists."
  exit 0
fi
: "${CHRIS_PROXY_DEV_PASSWORD:?Set a development password in the environment first}"
keytool -genkeypair -noprompt -keystore "$target" \
  -storepass:env CHRIS_PROXY_DEV_PASSWORD -keypass:env CHRIS_PROXY_DEV_PASSWORD \
  -alias chrisproxy-dev -keyalg RSA -keysize 2048 -validity 3650 \
  -dname "CN=Local Development"
