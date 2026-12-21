#!/bin/sh
## Licensed under the terms of http://www.apache.org/licenses/LICENSE-2.0

## As the entrypoint of Apache Jena's Fuseki image, with QuadRocks and RocksDB on the classpath.
## RocksDB is a native library: native access is enabled for the classpath.

## env | sort
exec "$JAVA_HOME/bin/java" $JAVA_OPTIONS --enable-native-access=ALL-UNNAMED \
    -cp "${FUSEKI_DIR}/${FUSEKI_JAR}:${FUSEKI_DIR}/lib/*" \
    org.apache.jena.fuseki.main.cmds.FusekiServerCmd "$@"
