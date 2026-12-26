#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")/.."
if (( EUID == 0 )); then
    echo "Run as ruccola, without sudo. The installer will request sudo separately." >&2
    exit 1
fi
[[ "$(uname -sm)" == "Linux x86_64" ]] || { echo "Requires Debian 13 amd64"; exit 1; }
git diff --quiet && git diff --cached --quiet || {
    echo "Tracked files changed locally. Deploy from a clean checkout." >&2
    exit 1
}
exec 9>"$(git rev-parse --git-path gluttony-deploy.lock)"
flock -n 9 || { echo "Deployment already running"; exit 1; }

export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
if [[ ! -x "$JAVA_HOME/bin/javac" ]]; then
    sudo apt-get update
    sudo apt-get install -y openjdk-21-jdk-headless ca-certificates curl
fi

revision=$(git rev-parse HEAD)
echo "Building $revision"
./gradlew --no-daemon --max-workers=1 --no-parallel \
    '-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=224m -XX:ActiveProcessorCount=1 -XX:+UseSerialGC' \
    :rest-api:distribution -PtargetPlatform=linux-x64
[[ "$(git rev-parse HEAD)" == "$revision" ]] || { echo "Checkout changed during build"; exit 1; }

release=$(mktemp -d "$PWD/rest-api/build/release.XXXXXXXX")
trap 'rm -rf -- "$release"' EXIT
tar -xzf rest-api/build/distributions/gluttony-linux-x64.tar.gz -C "$release"
sudo bash "$release/deploy/install.sh" install
echo "Deployed $revision"
