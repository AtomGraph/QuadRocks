## Licensed under the terms of http://www.apache.org/licenses/LICENSE-2.0

## Apache Jena Fuseki with QuadRocks storage.
##
## Follows the reduced-footprint Fuseki Dockerfile of Apache Jena (as atomgraph/fuseki does):
## same user, directories, port, environment and entrypoint arguments. The difference is the
## classpath: the QuadRocks jar and rocksdbjni are added beside the Fuseki server jar, so that
## a dataset can be of type quadrocks:Dataset in a configuration file.

ARG JAVA_VERSION=25
ARG MAVEN_VERSION=3.9
ARG ALPINE_VERSION=3.22
ARG JENA_VERSION=6.3.0

# Internal, passed between stages.
ARG FUSEKI_DIR=/fuseki
ARG FUSEKI_JAR=jena-fuseki-server-${JENA_VERSION}.jar
ARG JAVA_MINIMAL=/opt/java-minimal

## ---- Stage: build the QuadRocks jar from this source tree.
## The jar is the same for every platform: build it once, on the build machine.
FROM --platform=$BUILDPLATFORM maven:${MAVEN_VERSION}-eclipse-temurin-${JAVA_VERSION} AS quadrocks

WORKDIR /src
COPY pom.xml .
COPY src/main src/main

# No tests here: CI runs them. The Jena test data is not unpacked and no sources jar is made.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp package -Dmaven.test.skip=true -Dmdep.skip=true -Dmaven.source.skip=true && \
    mvn -B -ntp dependency:copy-dependencies -DincludeScope=runtime -DincludeArtifactIds=rocksdbjni -DoutputDirectory=/out && \
    cp "target/quadrocks-$(mvn -B -q help:evaluate -Dexpression=project.version -DforceStdout).jar" /out/quadrocks.jar

# rocksdbjni carries native libraries for every platform; the image is Alpine (musl) on x86-64 or ARM64.
RUN apt-get update -q && apt-get install -y -q --no-install-recommends zip unzip && \
    cd /out && \
    ROCKSDB_JAR="$(ls rocksdbjni-*.jar)" && \
    zip -q -d "$ROCKSDB_JAR" $(unzip -Z1 "$ROCKSDB_JAR" | grep -E '^librocksdbjni-' | grep -v -E '^librocksdbjni-(linux64|linux-aarch64)-musl\.so$') && \
    unzip -Z1 "$ROCKSDB_JAR" | grep '^librocksdbjni-'

## ---- Stage: download Fuseki and build java.
FROM eclipse-temurin:${JAVA_VERSION}-alpine AS base

ARG JAVA_MINIMAL
ARG JENA_VERSION
ARG FUSEKI_DIR
ARG FUSEKI_JAR
ARG REPO=https://repo1.maven.org/maven2
ARG JAR_URL=${REPO}/org/apache/jena/jena-fuseki-server/${JENA_VERSION}/${FUSEKI_JAR}

RUN [ "${JENA_VERSION}" != "" ] || { echo -e '\n**** Set JENA_VERSION ****\n' ; exit 1 ; }
RUN echo && echo "==== Docker build for Apache Jena Fuseki ${JENA_VERSION} with QuadRocks ====" && echo

# Alpine: For objcopy used in jlink
RUN apk add --no-cache curl binutils

## -- Fuseki installed and runs in /fuseki.
WORKDIR $FUSEKI_DIR

## -- Download the jar file, with check of the SHA1 checksum.
COPY docker/download.sh .
RUN chmod a+x download.sh && ./download.sh --chksum sha1 "$JAR_URL" && rm download.sh "${FUSEKI_JAR}.sha1"

## -- QuadRocks and RocksDB, on the classpath beside the server jar.
COPY --from=quadrocks /out lib

## -- Make reduced Java JDK

ARG JDEPS_EXTRA="jdk.crypto.cryptoki,jdk.crypto.ec"
RUN \
  JDEPS="$(jdeps --multi-release base --print-module-deps --ignore-missing-deps ${FUSEKI_JAR} lib/*.jar)"  && \
  jlink \
        --compress zip-9 --strip-debug --no-header-files --no-man-pages \
        --output "${JAVA_MINIMAL}" \
        --add-modules "${JDEPS},${JDEPS_EXTRA}"

ADD docker/entrypoint.sh .
ADD docker/log4j2.properties .
# An example configuration: one QuadRocks dataset at /ds, stored in databases/ds.
ADD docker/config.ttl .

## ---- Stage: Build runtime
FROM alpine:${ALPINE_VERSION}

## Import ARGs
ARG JENA_VERSION
ARG JAVA_MINIMAL
ARG FUSEKI_DIR
ARG FUSEKI_JAR

# RocksDB's native library links the C++ runtime.
RUN apk add --no-cache libstdc++

COPY --from=base /opt/java-minimal /opt/java-minimal
COPY --from=base /fuseki /fuseki

WORKDIR $FUSEKI_DIR

ARG LOGS=${FUSEKI_DIR}/logs
ARG DATA=${FUSEKI_DIR}/databases

ARG JENA_USER=fuseki
ARG JENA_GROUP=$JENA_USER
ARG JENA_GID=1000
ARG JENA_UID=1000

# Run as this user
# -H : no home directory
# -D : no password
RUN addgroup -g "${JENA_GID}" "${JENA_GROUP}" && \
    adduser "${JENA_USER}" -G "${JENA_GROUP}" -s /bin/ash -u "${JENA_UID}" -H -D

RUN mkdir --parents "${FUSEKI_DIR}" && \
    chown -R $JENA_USER ${FUSEKI_DIR}

USER $JENA_USER

RUN \
    mkdir -p $LOGS && \
    mkdir -p $DATA && \
    chmod a+x entrypoint.sh

## Default environment variables.
ENV \
    JAVA_HOME=${JAVA_MINIMAL}           \
    JAVA_OPTIONS="-Xmx4096m -Xms4096m"  \
    JENA_VERSION=${JENA_VERSION}        \
    FUSEKI_JAR="${FUSEKI_JAR}"          \
    FUSEKI_DIR="${FUSEKI_DIR}"

EXPOSE 3030

ENTRYPOINT ["./entrypoint.sh" ]
CMD []
