#!/bin/sh
# Run the TDB2/QuadRocks benchmark for one store in a Docker container with a hard memory limit.
#
# Usage: benchmark-limited-memory.sh <store> <products> <container memory> <heap>
#   e.g. benchmark-limited-memory.sh QuadRocks-bulk 1000000 4g 1500m
#   <store> is one of TDB2, TDB2-bulk, QuadRocks, QuadRocks-bulk; use the bulk ones for large data:
#   TDB2 loaded in ordinary transactions grows without bound until it is compacted.
#
# Run from the project directory, after:
#   mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
#
# The data goes to the Docker volume "quadrocksbench" and is deleted when the run ends.
# The run is killed if the data passes LIMIT_MB (default 20000).

STORE=$1; PRODUCTS=$2; MEM=$3; HEAP=$4
PROJECT=$(pwd)
M2=${M2:-$HOME/.m2}
LIMIT_MB=${LIMIT_MB:-20000}

docker volume create quadrocksbench > /dev/null
docker run --rm --name quadrocksbench-$STORE --memory=$MEM --memory-swap=$MEM \
  -v quadrocksbench:/data \
  -v $M2:$M2:ro \
  -v $PROJECT/target:$PROJECT/target:ro \
  eclipse-temurin:25-jdk \
  sh -c "java --enable-native-access=ALL-UNNAMED -Xmx$HEAP -Dbench.warmups=1 -Dbench.runs=3 \
     -cp $PROJECT/target/classes:$PROJECT/target/test-classes:\$(cat $PROJECT/target/cp.txt) \
     com.atomgraph.quadrocks.bench.Benchmark $PRODUCTS /data/$STORE-$PRODUCTS $STORE > /tmp/log 2>&1 &
     JAVA=\$!
     while kill -0 \$JAVA 2>/dev/null; do
       USED=\$(du -sm /data | cut -f1)
       if [ \$USED -gt $LIMIT_MB ]; then echo \"KILLED: data reached \$USED MB\"; kill -9 \$JAVA; break; fi
       sleep 5
     done
     wait \$JAVA; echo exit=\$?
     grep -v WARNING /tmp/log | tail -30
     echo memory.peak=\$(cat /sys/fs/cgroup/memory.peak) \$(grep -E '^oom_kill' /sys/fs/cgroup/memory.events)
     rm -rf /data/$STORE-$PRODUCTS"
