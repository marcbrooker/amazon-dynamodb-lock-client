#!/usr/bin/env bash
# Runs the checks in docs/verification.md.
#
#   scripts/check.sh            # --quick
#   scripts/check.sh --quick    # unit tests + simulation (300 seeds) + scenarios       ~2 min
#   scripts/check.sh --full     # quick + integration and contract tests (Docker) + Fray + sim mutants
#                               # + TLC (model and inductive invariant) + model mutants + trace validation + TLAPS   ~35 min
#   scripts/check.sh --all      # full + PIT mutation coverage                          ~55 min
#
# Needs JDK 11 for the original build (PowerMock does not run on newer JDKs) and JDK 24+ for verification/.
# TLA+ tools: TLA_JARS holds tla2tools.jar and CommunityModules-deps.jar (default ~/.local/opt/tla); TLAPM_HOME the
# tlapm release (default ~/.local/opt/tla/tlapm; run in Docker if this glibc is too old).
# Set JDK11_HOME and JDK25_HOME (and MAVEN_HOME if mvn is not on PATH), or put them at ~/.local/opt/{jdk11,jdk25,maven}.
set -euo pipefail

mode=${1:---quick}
root=$(cd "$(dirname "$0")/.." && pwd)
jdk11=${JDK11_HOME:-$HOME/.local/opt/jdk11}
jdk25=${JDK25_HOME:-$HOME/.local/opt/jdk25}
seeds=${SIM_SEEDS:-300}
if ! command -v mvn > /dev/null; then
    export PATH=${MAVEN_HOME:-$HOME/.local/opt/maven}/bin:$PATH
fi
logs=$(mktemp -d "${TMPDIR:-/tmp}/lock-check.XXXXXX")

step() {
    local name=$1; shift
    local start=$SECONDS
    printf '%-34s ' "$name"
    if "$@" > "$logs/$name.log" 2>&1; then
        echo "ok ($((SECONDS - start))s)"
    else
        echo "FAILED ($((SECONDS - start))s), log: $logs/$name.log"
        tail -30 "$logs/$name.log"
        exit 1
    fi
}

with11() { (cd "$root" && JAVA_HOME=$jdk11 PATH=$jdk11/bin:$PATH "$@"); }
with25() { (cd "$root/verification" && JAVA_HOME=$jdk25 PATH=$jdk25/bin:$PATH "$@"); }

tlajars=${TLA_JARS:-$HOME/.local/opt/tla}
tlc() {
    local out="$logs/tlc-$1.out"
    (cd "$root/verification/tla" && "$jdk25/bin/java" -XX:+UseParallelGC -cp "$tlajars/tla2tools.jar" tlc2.TLC \
        -workers auto -deadlock -config "$1" MCLockProtocol > "$out" 2>&1) || true
    tail -5 "$out"
    grep -q "No error has been found" "$out"
}

ddb_local_up() {
    docker rm -f lock-check-ddblocal > /dev/null 2>&1 || true
    docker run -d --name lock-check-ddblocal -p 127.0.0.1:8000:8000 amazon/dynamodb-local:1.21.0 > /dev/null
    sleep 5
}
ddb_local_down() { docker rm -f lock-check-ddblocal > /dev/null 2>&1 || true; }

step unit-tests                with11 mvn -B -q clean test
step simulation                with25 mvn -B -q test -Dsim.seeds="$seeds" \
    -Dtest='LockSimTest,BugScenarioTest,LeaseTimingTest'

if [[ $mode == --full || $mode == --all ]]; then
    step integration-tests     with11 mvn -B -q clean verify -Pintegration-tests
    ddb_local_up
    trap ddb_local_down EXIT
    step contract-tests        with25 mvn -B -q test -Dtest=FakeContractTest -Dsim.groups=contract -Dsim.excludedGroups=
    ddb_local_down
    step fray                  with25 mvn -B -q test -Pfray
    step sim-mutants           python3 "$root/scripts/sim_mutants.py" --java-home "$jdk25" --seeds "$seeds"
    step tlc-model-and-inv     tlc SmallInv.cfg
    step tla-model-mutants     python3 "$root/scripts/tla_mutants.py" --java-home "$jdk25"
    step trace-validation      with25 mvn -B -q test -Dtest=TraceValidationTest -Dsim.groups=trace -Dsim.excludedGroups= \
        -Dtla.jars="$tlajars"
    step tlaps                 "$root/scripts/tlaps.sh"
fi

if [[ $mode == --all ]]; then
    step pit                   with25 mvn -B -q test-compile org.pitest:pitest-maven:mutationCoverage \
        -DtargetTests='com.amazonaws.services.dynamodbv2.LockSimTest,com.amazonaws.services.dynamodbv2.BugScenarioTest,com.amazonaws.services.dynamodbv2.LeaseTimingTest'
    echo "PIT report: $root/verification/target/pit-reports/index.html"
fi
echo "all checks passed; logs in $logs"
