#!/bin/bash
# The Berlin SPARQL Benchmark, explore use case, against a Fuseki server, for TDB2 and for QuadRocks.
#
# Usage: bsbm.sh <bsbmtools directory> <work directory>
#
#   <bsbmtools directory>  BSBM tools 0.2 (https://sourceforge.net/projects/bsbmtools/), in which
#                          a dataset has been generated, for example for 25 million triples:
#                              ./generate -pc 70812 -s nt -fn dataset
#   <work directory>       for the databases and the results
#
# Run from the project directory, after:
#   mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
#
# For each store: bulk load; statistics for the optimizer (without them BSBM query 5 runs for many
# minutes in either store); a qualification run that records the results of every query; then 50
# warm-up and 500 measured query mixes with 1 client and with 8. At the end the results of the two
# stores are compared with the BSBM qualification tool. STORES="QuadRocks" limits the run to one store.
set -u
BSBM=$(cd "$1" && pwd)
mkdir -p "$2/empty"
WORK=$(cd "$2" && pwd)
PROJECT=$(pwd)
CP=$PROJECT/target/classes:$PROJECT/target/test-classes:$(cat $PROJECT/target/cp.txt)
BCP=".:lib/bsbm.jar:lib/jdom.jar:lib/log4j-1.2.12.jar:lib/ssj.jar"
PORT=${PORT:-3399}
JAVA="java --enable-native-access=ALL-UNNAMED -Xmx${HEAP:-8g}"

cat > $WORK/quadrocks.ttl <<TTL
PREFIX fuseki: <http://jena.apache.org/fuseki#>
PREFIX quadrocks:   <https://w3id.org/atomgraph/quadrocks#>
<#service> a fuseki:Service ; fuseki:name "bsbm" ;
    fuseki:endpoint [ fuseki:operation fuseki:query ] ;
    fuseki:endpoint [ fuseki:operation fuseki:query ; fuseki:name "sparql" ] ;
    fuseki:dataset <#dataset> .
<#dataset> a quadrocks:Dataset ; quadrocks:location "$WORK/QuadRocks" .
TTL

for STORE in ${STORES:-TDB2 QuadRocks}; do
  echo "=== $STORE"
  # Loads only if the database is empty; there are no queries in the empty directory.
  $JAVA -cp $CP com.atomgraph.quadrocks.bench.QueryFilesBenchmark $STORE $WORK/$STORE http://example/ $WORK/empty $BSBM/dataset.nt 2>&1 | grep "loaded"
  [ -f $WORK/$STORE.statistics ] || { $JAVA -cp $CP com.atomgraph.quadrocks.bench.GatherStatistics $STORE $WORK/$STORE 2>&1 | grep statistics && touch $WORK/$STORE.statistics; }

  if [ $STORE = TDB2 ]; then ARGS="--tdb2 --loc $WORK/TDB2 /bsbm"; else ARGS="--conf $WORK/quadrocks.ttl"; fi
  $JAVA -cp $CP org.apache.jena.fuseki.main.cmds.FusekiServerCmd --port $PORT --timeout=120000 $ARGS > $WORK/fuseki-$STORE.log 2>&1 &
  FUSEKI=$!
  until curl -s -o /dev/null "http://localhost:$PORT/bsbm/sparql?query=ASK%7B%7D"; do
    sleep 1
    kill -0 $FUSEKI 2>/dev/null || { echo "Fuseki did not start"; tail -5 $WORK/fuseki-$STORE.log; exit 1; }
  done

  cd $BSBM
  java -Xmx1g -cp $BCP benchmark.testdriver.TestDriver -t 130000 -q -qf $WORK/$STORE.qual -runs 50 -w 0 -o $WORK/$STORE-qual.xml http://localhost:$PORT/bsbm/sparql > /dev/null 2>&1
  for CLIENTS in 1 8; do
    MT=""; [ $CLIENTS -gt 1 ] && MT="-mt $CLIENTS"
    java -Xmx1g -cp $BCP benchmark.testdriver.TestDriver -t 130000 -runs 500 -w 50 $MT -o $WORK/$STORE-$CLIENTS.xml http://localhost:$PORT/bsbm/sparql > $WORK/$STORE-$CLIENTS.txt 2>&1
    echo "[$STORE, $CLIENTS client(s)] $(grep -E 'QMpH' $WORK/$STORE-$CLIENTS.txt | tr -s ' ' | paste -sd' ' -)"
  done
  cd $PROJECT
  kill $FUSEKI; wait $FUSEKI 2>/dev/null
  du -sm $WORK/$STORE | sed "s/^/size in MB: /"
done

if [ -f $WORK/TDB2.qual ] && [ -f $WORK/QuadRocks.qual ]; then
  cd $BSBM && java -Xmx1g -cp $BCP benchmark.qualification.Qualification $WORK/TDB2.qual $WORK/QuadRocks.qual > /dev/null 2>&1
  echo "Results compared (query types with identical results / compared): $(grep -c 'ratio:100%' qual.log) / $(grep -c 'correct/total ratio' qual.log)"
fi
