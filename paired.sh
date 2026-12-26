#!/usr/bin/env bash
# Launch from a disposable checkout with Java 21 and Docker. Controls are local to this checkout.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
if [[ $# != 1 ]]; then
  echo "usage: ./paired.sh start|ready|reset|restart|legacy-day|feed-empty|feed-default|feed-large|feed-change|feed-malformed|feed-offline|feed-duplicate|mixed-mail|advance-hour|drain|mail|facts|stop" >&2
  exit 2
fi
case "$1" in
  start)
    ./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/paired-classpath
    exec "${JAVA_HOME:?Set JAVA_HOME to Java 21}/bin/java" \
      -cp "target/test-classes:target/classes:$(cat target/paired-classpath)" \
      com.tunjicus.utsdpm.paired.PairedLauncherKt
    ;;
  ready|restart|reset|legacy-day|feed-empty|feed-default|feed-large|feed-change|feed-malformed|feed-offline|feed-duplicate|mixed-mail|advance-hour|drain|mail|facts|stop)
    exec python3 - "$1" <<'PY'
import json, socket, sys
with socket.socket(socket.AF_UNIX) as client:
    client.settimeout(90)
    client.connect("target/paired.sock")
    client.sendall((sys.argv[1] + "\n").encode())
    print(json.dumps(json.load(client.makefile())))
PY
    ;;
  *) echo "Unknown paired command" >&2; exit 2 ;;
esac
