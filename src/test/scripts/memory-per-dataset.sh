#!/usr/bin/env bash
## Licensed under the terms of http://www.apache.org/licenses/LICENSE-2.0

## Resident memory of a QuadRocks Fuseki server as datasets are added to it, as an application that
## keeps a dataset per tenant does: each is added with Fuseki's admin operation (the "tdb2" template
## made a QuadRocks dataset), written with 5 updates of 1,000 triples, and left idle. Prints the
## resident memory of the Java process after every STEP datasets, 10 seconds after the last write.
##
## Usage: src/test/scripts/memory-per-dataset.sh IMAGE [DATASETS [STEP]]
##   e.g. src/test/scripts/memory-per-dataset.sh quadrocks-fuseki 200 50
## Environment: PORT=13932, JAVA_OPTIONS=-Xmx1g. To see the memory outside the heap, fix the heap:
##   JAVA_OPTIONS="-Xms3g -Xmx3g -XX:+AlwaysPreTouch" (PERFORMANCE.md, Many datasets in one server)

set -euo pipefail
IMAGE="$1" ; DATASETS="${2:-200}" ; STEP="${3:-50}"
PORT="${PORT:-13932}" ; JAVA_OPTIONS="${JAVA_OPTIONS:--Xmx1g}"
NAME="qrmemory-$$" ; VOL="qrmemory-$$-db" ; BASE=/fuseki/databases/run
WORK="$(mktemp -d)"
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true ; docker volume rm -f "$VOL" >/dev/null 2>&1 || true ; rm -rf "$WORK" ; }
trap cleanup EXIT

docker volume create "$VOL" >/dev/null
# The admin area is in the databases volume, which the image's user owns; the admin operation is
# open to any client (by default it is only for localhost).
docker run --rm -i --entrypoint sh -v "$VOL:/fuseki/databases" "$IMAGE" -c "
    mkdir -p $BASE/templates && cat > $BASE/templates/config-tdb2 &&
    printf '[main]\n[urls]\n/** = anon\n' > $BASE/shiro.ini" <<'TEMPLATE'
PREFIX fuseki:    <http://jena.apache.org/fuseki#>
PREFIX quadrocks: <https://w3id.org/atomgraph/quadrocks#>
<#service> a fuseki:Service ;
    fuseki:name "{NAME}" ;
    fuseki:endpoint [ fuseki:operation fuseki:query ] ;
    fuseki:endpoint [ fuseki:operation fuseki:update ; fuseki:name "update" ] ;
    fuseki:dataset <#dataset> .
<#dataset> a quadrocks:Dataset ;
    quadrocks:location "{FUSEKI_BASE}/databases/{NAME}" .
TEMPLATE
docker run -d --name "$NAME" -p "$PORT:3030" -e JAVA_OPTIONS="$JAVA_OPTIONS" -e FUSEKI_BASE="$BASE" \
    -v "$VOL:/fuseki/databases" "$IMAGE" >/dev/null
for _ in $(seq 1 60) ; do curl -sf -o /dev/null "http://localhost:$PORT/\$/ping" && break ; sleep 1 ; done

for r in 1 2 3 4 5 ; do
    { printf 'INSERT DATA { GRAPH <http://example.org/g%s> {\n' "$r"
      for k in $(seq 1 1000) ; do
          printf '<http://example.org/s%s-%s> <http://example.org/p> "A literal of some length, %s-%s, as most are." .\n' "$r" "$k" "$r" "$k"
      done
      printf '} }\n' ; } > "$WORK/update$r.rq"
done

rss_mb() { docker exec "$NAME" sh -c 'grep VmRSS /proc/1/status' | awk '{ printf "%d", $2 / 1024 }' ; }

echo "Datasets RSS(MB)"
echo "0 $(rss_mb)"
n=0
while [ "$n" -lt "$DATASETS" ] ; do
    n=$(( n + 1 ))
    curl -sS -f -o /dev/null --data "dbName=t$n&dbType=tdb2" "http://localhost:$PORT/\$/datasets"
    for r in 1 2 3 4 5 ; do
        curl -sS -f -o /dev/null --data-urlencode "update@$WORK/update$r.rq" "http://localhost:$PORT/t$n/update"
    done
    if [ $(( n % STEP )) -eq 0 ] ; then
        sleep 10
        echo "$n $(rss_mb)"
    fi
done
