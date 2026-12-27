# syntax=docker/dockerfile:1
# The whole demo in one container, because Render's free plan cannot connect several private services.
# Build it from the project root: docker build -f deploy/render/Dockerfile .
FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /source
COPY .mvn/ .mvn/
COPY --chmod=755 mvnw ./mvnw
COPY pom.xml .
COPY src/main/ src/main/
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    ./mvnw -B -ntp -Dmaven.test.skip=true package
# Unpacked applications start faster than single JAR files.
RUN java -Djarmode=tools -jar target/idemp-ledgr-0.1.0-SNAPSHOT.jar extract --destination /apps/ledger \
 && java -Djarmode=tools -jar target/idemp-ledgr-0.1.0-SNAPSHOT-bank-simulator.jar extract --destination /apps/bank \
 && mv /apps/ledger/*.jar /apps/ledger/app.jar && mv /apps/bank/*.jar /apps/bank/app.jar

FROM ghcr.io/shopify/toxiproxy:2.12.0 AS proxy
FROM eclipse-temurin:25-jre-noble AS java

FROM postgres:18-trixie
RUN command -v openssl || (apt-get update && apt-get install -y --no-install-recommends openssl && rm -rf /var/lib/apt/lists/*)
COPY --from=java /opt/java/openjdk /opt/java
COPY --from=proxy /toxiproxy /usr/local/bin/toxiproxy
COPY --from=build --chown=postgres:postgres /apps /apps
COPY --chmod=755 deploy/render/start.sh /apps/start.sh
COPY deploy/render/toxiproxy.json /apps/toxiproxy.json
ENV PATH=/opt/java/bin:/usr/lib/postgresql/18/bin:$PATH PGDATA=/apps/data
USER postgres
# Prepares the empty database and Java's startup caches now, so the small server has less to do later.
RUN /apps/start.sh prepare
EXPOSE 10000
ENTRYPOINT ["/apps/start.sh"]
