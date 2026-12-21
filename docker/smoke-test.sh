#!/usr/bin/env bash
## Licensed under the terms of http://www.apache.org/licenses/LICENSE-2.0

## Smoke test of the QuadRocks Fuseki image, and the same workload on TDB2 for comparison.
##
## The workload is that of an application that keeps one document per named graph and writes one
## document per request: each document is written with a Graph Store PUT, and a SPARQL update follows
## it (the document's modification time, and the document added to a container graph). Requests are
## sent one at a time. Then the counts are queried, the server is restarted and the counts are queried
## again, and the size of the database on disk is measured.
##
## Then datasets are added and deleted with Fuseki's admin operation (/$/datasets), as an application
## that keeps a dataset per tenant does, with the "tdb2" template made a QuadRocks dataset: a deleted
## dataset's database is removed with it, as Fuseki does for TDB2, so a dataset added again with the
## same name is empty; the dataset of the configuration file, which Fuseki did not create, keeps its
## database when it is deleted.
##
## Usage: docker/smoke-test.sh [QUADROCKS_IMAGE]
## Environment:
##   DOCS=3000                              documents written
##   TDB2_IMAGE=atomgraph/fuseki:6.1.0      the TDB2 server to compare with ("" to skip)
##   PORT=13030                             host port for the server under test
##   JAVA_OPTIONS=-Xmx1g                    for both servers
##   RUN_ID=qrsmoke-PID                     prefix of the names of the containers and volumes
##   GITHUB_STEP_SUMMARY                    if set, the results are appended to it

set -euo pipefail

QUADROCKS_IMAGE="${1:-quadrocks-fuseki:smoke}"
TDB2_IMAGE="${TDB2_IMAGE-atomgraph/fuseki:6.1.0}"
DOCS="${DOCS:-3000}"
PORT="${PORT:-13030}"
JAVA_OPTIONS="${JAVA_OPTIONS:--Xmx1g}"
BATCH=500
RUN_ID="${RUN_ID:-qrsmoke-$$}"
BASE="http://localhost:${PORT}/ds"
WORK="$(mktemp -d)"

CONTAINERS=()
VOLUMES=()

cleanup() {
    for c in ${CONTAINERS[@]+"${CONTAINERS[@]}"} ; do docker rm -f "$c" >/dev/null 2>&1 || true ; done
    for v in ${VOLUMES[@]+"${VOLUMES[@]}"} ; do docker volume rm -f "$v" >/dev/null 2>&1 || true ; done
    rm -rf "$WORK"
}
trap cleanup EXIT

log() { echo "[$(date +%H:%M:%S)] $*" ; }

wait_ready() { # container
    for _ in $(seq 1 120) ; do
        if curl -sf -o /dev/null "http://localhost:${PORT}/\$/ping" ; then return 0 ; fi
        if [ "$(docker inspect -f '{{.State.Running}}' "$1")" != "true" ] ; then break ; fi
        sleep 1
    done
    echo "Server in $1 did not start" >&2
    docker logs "$1" >&2 || true
    return 1
}

# Writes the curl configuration for documents $1..$2: a PUT of the document, then a SPARQL update.
write_batch() { # from to file
    local i prev
    : > "$3"
    for i in $(seq "$1" "$2") ; do
        prev=$(( i > 1 ? i - 1 : 1 ))
        cat >> "$3" <<EOF
url = "${BASE}/data?graph=http://example.org/docs/${i}/"
request = "PUT"
header = "Content-Type: text/turtle"
data-binary = "PREFIX dct: <http://purl.org/dc/terms/>\\nPREFIX foaf: <http://xmlns.com/foaf/0.1/>\\nPREFIX sioc: <http://rdfs.org/sioc/ns#>\\nPREFIX schema: <https://schema.org/>\\nPREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\\n<http://example.org/docs/${i}/> a foaf:Document ; dct:title 'Document ${i}' ; dct:created '2026-01-01T00:00:00Z'^^xsd:dateTime ; sioc:has_container <http://example.org/docs/> ; foaf:primaryTopic <http://example.org/docs/${i}/#this> .\\n<http://example.org/docs/${i}/#this> a schema:Thing ; schema:name 'Thing ${i}' ; schema:identifier '${i}' ; schema:position ${i} ; schema:description 'A thing described by document ${i}, with a sentence of text as most records have.' ; schema:isRelatedTo <http://example.org/docs/${prev}/#this> ; schema:url <https://example.com/things/${i}> .\\n"
output = "/dev/null"
write-out = "%{http_code}\\n"
next
url = "${BASE}/update"
request = "POST"
data-urlencode = "update=PREFIX dct: <http://purl.org/dc/terms/> PREFIX sioc: <http://rdfs.org/sioc/ns#> DELETE { GRAPH <http://example.org/docs/${i}/> { <http://example.org/docs/${i}/> dct:modified ?m } } INSERT { GRAPH <http://example.org/docs/${i}/> { <http://example.org/docs/${i}/> dct:modified ?now } GRAPH <http://example.org/docs/> { <http://example.org/docs/> sioc:container_of <http://example.org/docs/${i}/> } } WHERE { BIND(NOW() AS ?now) OPTIONAL { GRAPH <http://example.org/docs/${i}/> { <http://example.org/docs/${i}/> dct:modified ?m } } }"
output = "/dev/null"
write-out = "%{http_code}\\n"
next
EOF
    done
    # No request after the last one.
    sed -i.bak '$d' "$3" && rm -f "$3.bak"
}

count() { # SPARQL SELECT with one variable ?c
    curl -sf "${BASE}/sparql" -H 'Accept: text/csv' --data-urlencode "query=$1" | tail -n 1 | tr -d '\r'
}

counts() {
    echo "$(count 'SELECT (COUNT(DISTINCT ?g) AS ?c) { GRAPH ?g { } }') graphs, $(count 'SELECT (COUNT(*) AS ?c) { GRAPH ?g { ?s ?p ?o } }') quads"
}

disk_kb() { # volume image
    docker run --rm --entrypoint du -v "$1:/fuseki/databases" "$2" -sk /fuseki/databases | cut -f1
}

mb() { awk -v kb="$1" 'BEGIN { printf "%.1f MB", kb / 1024 }' ; }

# Each document: 12 triples from the PUT, 1 from the update, and 1 in the container graph.
EXPECTED="$(( DOCS + 1 )) graphs, $(( DOCS * 14 )) quads"

run_workload() { # label image args...
    local label="$1" image="$2" ; shift 2
    local name="${RUN_ID}-${label}" vol="${RUN_ID}-${label}-db"
    CONTAINERS+=("$name") ; VOLUMES+=("$vol")
    docker volume create "$vol" >/dev/null
    docker run -d --name "$name" -p "${PORT}:3030" -e JAVA_OPTIONS="$JAVA_OPTIONS" \
        -v "$vol:/fuseki/databases" "$image" "$@" >/dev/null
    wait_ready "$name"

    log "$label: writing $DOCS documents, a PUT and an update each, one request at a time"
    local start=$SECONDS from to statuses
    for (( from = 1 ; from <= DOCS ; from += BATCH )) ; do
        to=$(( from + BATCH - 1 < DOCS ? from + BATCH - 1 : DOCS ))
        write_batch "$from" "$to" "$WORK/batch.cfg"
        statuses="$(curl -s -K "$WORK/batch.cfg")"
        if echo "$statuses" | grep -v -q -E '^20[0-9]$' ; then
            echo "$label: a request failed:" >&2 ; echo "$statuses" | sort | uniq -c >&2
            docker logs --tail 50 "$name" >&2
            return 1
        fi
    done
    local secs=$(( SECONDS - start ))
    log "$label: $(( DOCS * 2 )) requests in ${secs}s"

    local before after
    before="$(counts)"
    log "$label: $before"
    [ "$before" = "$EXPECTED" ] || { echo "$label: expected $EXPECTED" >&2 ; return 1 ; }

    log "$label: restarting"
    docker restart "$name" >/dev/null
    wait_ready "$name"
    after="$(counts)"
    log "$label: after restart: $after"
    [ "$after" = "$EXPECTED" ] || { echo "$label: after restart, expected $EXPECTED" >&2 ; return 1 ; }

    docker stop "$name" >/dev/null
    local kb ; kb="$(disk_kb "$vol" "$image")"
    log "$label: database on disk: $(mb "$kb")"
    eval "SECS_${label}=$secs KB_${label}=$kb"
}

# The admin operation's area (FUSEKI_BASE) is put in the databases volume, which the image's user owns.
ADMIN_BASE=/fuseki/databases/run

admin_status() { # method path [curl args...]
    local method="$1" path="$2" ; shift 2
    curl -s -o /dev/null -w '%{http_code}' -X "$method" "http://localhost:${PORT}${path}" "$@"
}

expect() { # what actual expected
    [ "$2" = "$3" ] || { echo "admin: $1: got $2, expected $3" >&2 ; docker logs --tail 50 "$ADMIN_NAME" >&2 ; return 1 ; }
}

admin_write() { # update endpoint; prints 2xx on success
    admin_status POST "$1" --data-urlencode 'update=INSERT DATA { <http://example.org/s> <http://example.org/p> 1 }' | sed -E 's/^20[0-9]$/2xx/'
}

in_container() { # shell command
    docker exec "$ADMIN_NAME" sh -c "$1"
}

run_admin() { # image
    local image="$1" vol="${RUN_ID}-admin-db"
    ADMIN_NAME="${RUN_ID}-admin"
    CONTAINERS+=("$ADMIN_NAME") ; VOLUMES+=("$vol")
    docker volume create "$vol" >/dev/null
    # The "tdb2" template makes a QuadRocks dataset, stored where Fuseki stores a TDB2 one. The admin
    # operation is open to any client here; by default it is only for localhost.
    docker run --rm -i --entrypoint sh -v "$vol:/fuseki/databases" "$image" -c "
        mkdir -p $ADMIN_BASE/templates &&
        cat > $ADMIN_BASE/templates/config-tdb2 &&
        printf '[main]\n[urls]\n/** = anon\n' > $ADMIN_BASE/shiro.ini" <<'TEMPLATE'
PREFIX fuseki:    <http://jena.apache.org/fuseki#>
PREFIX quadrocks: <https://w3id.org/atomgraph/quadrocks#>
<#service> a fuseki:Service ;
    fuseki:name "{NAME}" ;
    fuseki:endpoint [ fuseki:operation fuseki:query ;  fuseki:name "sparql" ] ;
    fuseki:endpoint [ fuseki:operation fuseki:update ; fuseki:name "update" ] ;
    fuseki:endpoint [ fuseki:operation fuseki:query ] ;
    fuseki:endpoint [ fuseki:operation fuseki:update ] ;
    fuseki:endpoint [ fuseki:operation fuseki:gsp-rw ] ;
    fuseki:dataset <#dataset> .
<#dataset> a quadrocks:Dataset ;
    quadrocks:location "{FUSEKI_BASE}/databases/{NAME}" .
TEMPLATE
    docker run -d --name "$ADMIN_NAME" -p "${PORT}:3030" -e JAVA_OPTIONS="$JAVA_OPTIONS" -e FUSEKI_BASE="$ADMIN_BASE" \
        -v "$vol:/fuseki/databases" "$image" --config config.ttl >/dev/null
    wait_ready "$ADMIN_NAME"

    local tenant db="$ADMIN_BASE/databases"
    log "admin: adding, writing to and deleting datasets"
    for tenant in tenant1 tenant2 ; do
        expect "add $tenant" "$(admin_status POST '/$/datasets' --data "dbName=${tenant}&dbType=tdb2")" 200
        expect "write $tenant" "$(admin_write "/${tenant}/update")" 2xx
    done
    in_container "test -f $db/tenant1/CURRENT && test -f $db/tenant2/CURRENT" || { echo "admin: no databases" >&2 ; return 1 ; }

    expect "delete tenant1" "$(admin_status DELETE '/$/datasets/tenant1')" 200
    in_container "test ! -e $db/tenant1" || { echo "admin: the database of tenant1 is still there" >&2 ; return 1 ; }
    in_container "test -f $db/tenant2/CURRENT" || { echo "admin: the database of tenant2 is gone" >&2 ; return 1 ; }
    expect "add tenant1 again" "$(admin_status POST '/$/datasets' --data 'dbName=tenant1&dbType=tdb2')" 200
    local quads
    quads="$(curl -sf "http://localhost:${PORT}/tenant1" -H 'Accept: text/csv' --data-urlencode 'query=SELECT (COUNT(*) AS ?c) { ?s ?p ?o }' | tail -n 1 | tr -d '\r')"
    expect "triples of tenant1 added again" "$quads" 0

    # The dataset of the configuration file: Fuseki did not create it, so its database stays.
    expect "write ds" "$(admin_write '/ds/update')" 2xx
    expect "delete ds" "$(admin_status DELETE '/$/datasets/ds')" 200
    in_container "test -f /fuseki/databases/ds/CURRENT" || { echo "admin: the database of ds is gone" >&2 ; return 1 ; }

    expect "delete tenant1" "$(admin_status DELETE '/$/datasets/tenant1')" 200
    expect "delete tenant2" "$(admin_status DELETE '/$/datasets/tenant2')" 200
    in_container "test ! -e $db/tenant1 && test ! -e $db/tenant2" || { echo "admin: databases left behind" >&2 ; return 1 ; }
    log "admin: a deleted dataset's database is removed with it; the configuration file's is kept"
    docker rm -f "$ADMIN_NAME" >/dev/null
}

log "Workload: $DOCS documents; expected $EXPECTED"

run_workload quadrocks "$QUADROCKS_IMAGE" --config config.ttl
run_admin "$QUADROCKS_IMAGE"

if [ -n "$TDB2_IMAGE" ] ; then
    run_workload tdb2 "$TDB2_IMAGE" --tdb2 --update --loc databases /ds
    log "tdb2: compacting"
    docker run --rm --entrypoint sh -v "${RUN_ID}-tdb2-db:/fuseki/databases" "$TDB2_IMAGE" \
        -c '"$JAVA_HOME/bin/java" -cp "$FUSEKI_DIR/$FUSEKI_JAR" tdb2.tdbcompact --loc databases --deleteOld' >/dev/null
    KB_tdb2_compacted="$(disk_kb "${RUN_ID}-tdb2-db" "$TDB2_IMAGE")"
    log "tdb2: database on disk after compaction: $(mb "$KB_tdb2_compacted")"
fi

{
    echo "### Smoke test: $DOCS documents, one PUT and one update each"
    echo
    echo "Each store: $(( DOCS * 2 )) requests sent one at a time, counts checked ($EXPECTED), restart, counts checked again."
    echo
    echo "Datasets added and deleted with Fuseki's admin operation: a deleted dataset's QuadRocks database is removed with it, as Fuseki does for TDB2."
    echo
    echo "| Store | Image | Time to write | Size on disk |"
    echo "|---|---|---|---|"
    echo "| QuadRocks | \`$QUADROCKS_IMAGE\` | ${SECS_quadrocks}s | $(mb "$KB_quadrocks") |"
    if [ -n "$TDB2_IMAGE" ] ; then
        echo "| TDB2, as written | \`$TDB2_IMAGE\` | ${SECS_tdb2}s | $(mb "$KB_tdb2") |"
        echo "| TDB2, compacted | \`$TDB2_IMAGE\` | | $(mb "$KB_tdb2_compacted") |"
    fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
