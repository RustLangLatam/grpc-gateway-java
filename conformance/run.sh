#!/usr/bin/env bash
# Runs the integration suite of Go grpc-gateway (examples/internal/integration) against this Java
# gateway: Go's example gRPC server on :9090, the Java gateway on :8088 instead of Go's.
# Needs: go, git, and `mvn install` already run in the repository root.
set -euo pipefail

GO_REF="${GO_REF:-4f818d5e}"   # grpc-gateway commit the suite was checked against
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$ROOT/conformance/target"
GO="$WORK/grpc-gateway"
mkdir -p "$WORK"

if [ ! -d "$GO" ]; then
  git clone -q https://github.com/grpc-ecosystem/grpc-gateway.git "$GO"
fi
git -C "$GO" checkout -q "$GO_REF"
# Let the Java gateway own :8088: skip Go's gateway when JAVA_GATEWAY is set (idempotent patch).
grep -q JAVA_GATEWAY "$GO/examples/internal/integration/main_test.go" || sed -i \
  's|\t\tif err := runGateway(ctx, ":8088"); err != nil {|\t\tif os.Getenv("JAVA_GATEWAY") != "" {\n\t\t\treturn\n\t\t}\n&|' \
  "$GO/examples/internal/integration/main_test.go"

cd "$ROOT"
mvn -q -pl grpc-gateway-examples dependency:build-classpath -Dmdep.outputFile="$WORK/cp.txt"
PROTOBUF_VERSION=$(mvn -q help:evaluate -Dexpression=protobuf.version -DforceStdout)
mvn -q dependency:copy -Dartifact="com.google.protobuf:protoc:$PROTOBUF_VERSION:exe:linux-x86_64" -DoutputDirectory="$WORK"
PROTOC="$WORK/protoc-$PROTOBUF_VERSION-linux-x86_64.exe"
chmod +x "$PROTOC"

# google/api + well-known protos come from the jars already on the classpath.
INC="$WORK/include"
mkdir -p "$INC"
for jar in $(tr ':' '\n' < "$WORK/cp.txt" | grep -E 'proto-google-common-protos|protobuf-java-[0-9]'); do
  unzip -qo "$jar" 'google/*.proto' 'google/*/*.proto' 'google/*/*/*.proto' -d "$INC" 2>/dev/null || true
done
(cd "$GO" && "$PROTOC" -I . -I "$INC" --include_imports --descriptor_set_out="$WORK/go-examples.pb" \
  $(find examples/internal/proto examples/internal/helloworld -name '*.proto' | sort))

# Known gaps per adapter. Servlet and JDK handlers cannot see an idle client disconnect, so they do
# not cancel the upstream call in TestExcessBody (see README, Go Conformance). Netty has no gap.
declare -A KNOWN_FAILURES=([servlet]="TestExcessBody" [netty]="")
STATUS=0
for ADAPTER in ${ADAPTERS:-servlet netty}; do
  java -cp "$(cat "$WORK/cp.txt"):grpc-gateway-examples/target/classes" conformance/ConformanceGateway.java \
    "$WORK/go-examples.pb" "$GO/examples/internal/proto/examplepb/standalone_echo_service.yaml" "$ADAPTER" \
    > "$WORK/gateway-$ADAPTER.log" 2>&1 &
  GATEWAY=$!
  for _ in $(seq 1 60); do curl -s localhost:8088/healthz -o /dev/null && break; sleep 1; done

  LOG="$WORK/go-test-$ADAPTER.log"
  (cd "$GO" && JAVA_GATEWAY=1 go test ./examples/internal/integration/ -count=1 -v > "$LOG" 2>&1) || true
  kill $GATEWAY; wait $GATEWAY 2>/dev/null || true

  PASSED=$(grep -cE '^--- PASS' "$LOG" || true)
  FAILED=$(grep -E '^--- FAIL' "$LOG" | awk '{print $3}' || true)
  echo "$ADAPTER: passed $PASSED, failed $(echo "$FAILED" | grep -c . || true)  ($LOG)"
  UNEXPECTED=$(echo "$FAILED" | grep -vxF -f <(tr ' ' '\n' <<< "${KNOWN_FAILURES[$ADAPTER]}") || true)
  if [ "$PASSED" -eq 0 ] || [ -n "$UNEXPECTED" ]; then
    echo "  unexpected failures: ${UNEXPECTED:-suite did not run}"; tail -20 "$LOG"; STATUS=1
  fi
done

# Services Go's suite does not cover (Go has no server for them): every binding against an echo server.
java -cp "$(cat "$WORK/cp.txt"):grpc-gateway-examples/target/classes" conformance/GoExamples.java \
  "$WORK/go-examples.pb" 2>"$WORK/go-examples.log" || STATUS=1
exit $STATUS
