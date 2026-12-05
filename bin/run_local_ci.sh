#!/usr/bin/env bash
# Runs the verification of the working line locally: the light rig of the integration tests with the health wait that a daemon which just
# opened its chain needs, the unit suite, the light family, and the coverage of the unit suite that the ci sends to Codacy. A change meets
# this before it pushes. It needs Docker, a java 21, and the library of monero-c that MONERO_C_LIBRARY names or the build of the sibling
# checkout of monero-c. The integration family is the light one: the classes that need the wallet rpc servers of the other rig fail
# on this rig, which bin/setup_test_environment.sh starts, whose compose owns the port of the node.
#
#   MONERO_C_LIBRARY        the library that the tests load
#   JAVA_HOME               the java 21 that runs them
#   KEEP_RIG                set to keep the rig running after the suites, which a following run reuses
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

# the java and the library
if [ -z "${JAVA_HOME:-}" ]; then
    if /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
        export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
    elif [ -x /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java ]; then
        export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
    elif [ -x /usr/lib/jvm/java-21-openjdk/bin/java ]; then
        export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
    fi
fi
if [ -z "${MONERO_C_LIBRARY:-}" ]; then
    for candidate in ../monero-c/build/libmonero_c.dylib ../monero-c/build/libmonero_c.so; do
        if [ -f "$candidate" ]; then export MONERO_C_LIBRARY="$(cd "$(dirname "$candidate")" && pwd)/$(basename "$candidate")"; break; fi
    done
fi
test -n "${MONERO_C_LIBRARY:-}" && test -f "$MONERO_C_LIBRARY" || { echo "no library: set MONERO_C_LIBRARY" >&2; exit 1; }
export MONERO_C_TEST_DAEMON_URI=${MONERO_C_TEST_DAEMON_URI:-http://127.0.0.1:18081}
export MONERO_KOTLIN_TEST_LWS_URI=${MONERO_KOTLIN_TEST_LWS_URI:-http://127.0.0.1:8443}

# the rig: the node and the lws of the light integration tests. the wait has two parts, since a daemon that has not opened its chain yet
# answers the height of nothing and one whose chain is still settling reads a height that moves: the height reads twice the same before
# the tests mine on it, and the lws answers a request of any shape
export COMPOSE_FILE=src/test/integration/docker-compose.yml
docker compose up -d node lws
daemon_answers() {
    curl -fsS -m 5 -X POST "$MONERO_C_TEST_DAEMON_URI/json_rpc" -d '{"jsonrpc":"2.0","id":"0","method":"get_block_count"}' 2>/dev/null | grep -q '"count"'
}
for _ in $(seq 1 60); do daemon_answers && break; sleep 2; done
daemon_answers || { echo "the daemon never answered on $MONERO_C_TEST_DAEMON_URI" >&2; exit 1; }
settled=""
for _ in $(seq 1 30); do
    height=$(curl -fsS -m 5 -X POST "$MONERO_C_TEST_DAEMON_URI/json_rpc" -d '{"jsonrpc":"2.0","id":"0","method":"get_block_count"}' 2>/dev/null | grep -o '"count":[0-9]*' | head -1)
    [ -n "$height" ] && [ "$height" = "$settled" ] && break
    settled="$height"
    sleep 2
done
for _ in $(seq 1 60); do
    code=$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$MONERO_KOTLIN_TEST_LWS_URI/" 2>/dev/null || true)
    [ -n "$code" ] && [ "$code" != "000" ] && break
    sleep 2
done
[ -n "$code" ] && [ "$code" != "000" ] || { echo "the lws never answered on $MONERO_KOTLIN_TEST_LWS_URI" >&2; exit 1; }
echo "the rig is up: the daemon at $settled, the lws answering $code"

# the suites, whose counts the xml holds and never the word of the build alone
counts() {
    python3 - "$1" <<'PY'
import glob, sys, xml.etree.ElementTree as ET
tests = failures = skipped = 0
for path in glob.glob(f'build/test-results/{sys.argv[1]}/TEST-*.xml'):
    root = ET.parse(path).getroot()
    failures += int(root.get('failures', 0)) + int(root.get('errors', 0))
    tests += int(root.get('tests', 0))
    skipped += int(root.get('skipped', 0))
print(f'{tests} tests, {failures} failures, {skipped} skipped')
PY
}
trap '[ -z "${KEEP_RIG:-}" ] && docker compose down >/dev/null 2>&1 || true' EXIT
./gradlew test --rerun
echo "local ci: the unit suite: $(counts test)"
# the family of this rig: the light classes, which the tag of the ci selects too. the classes that
# need the wallet rpc servers of the other rig fail on this rig and not skip, which the patterns leave out
./gradlew integrationTest --rerun \
    --tests "monero.wallet.MoneroWalletLight*" \
    --tests "monero.wallet.MoneroWalletSendIntegrationTest" \
    --tests "monero.wallet.ThawSweepRaceIntegrationTest"
echo "local ci: the light family: $(counts integrationTest)"

# the coverage of the unit suite, which is the report that the ci sends
./gradlew jacocoTestReport >/dev/null
echo "local ci: the coverage of the unit suite at build/reports/jacoco/test/jacocoTestReport.xml"
