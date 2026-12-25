# syntax=docker/dockerfile:1
FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /source
COPY .mvn/ .mvn/
COPY --chmod=755 mvnw ./mvnw
COPY pom.xml .
COPY src/main/ src/main/
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    ./mvnw -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:25-jre-noble AS runtime
WORKDIR /app
COPY --chmod=755 docker/healthcheck.sh /app/healthcheck.sh
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/application.jar"]

FROM runtime AS ledger
COPY --from=build /source/target/idemp-ledgr-0.1.0-SNAPSHOT.jar /app/application.jar
EXPOSE 8080

FROM runtime AS bank
COPY --from=build /source/target/idemp-ledgr-0.1.0-SNAPSHOT-bank-simulator.jar /app/application.jar
EXPOSE 8081

FROM ghcr.io/shopify/toxiproxy:2.12.0 AS proxy
COPY docker/toxiproxy.json /toxiproxy.json
CMD ["-host", "0.0.0.0", "-config", "/toxiproxy.json"]

FROM prom/prometheus:v3.5.2 AS prometheus
COPY docker/prometheus.yml /etc/prometheus/prometheus.yml

FROM grafana/grafana:12.4.0 AS grafana
COPY monitoring/grafana/provisioning/ /etc/grafana/provisioning/
COPY monitoring/grafana/dashboards/ /var/lib/grafana/dashboards/

FROM grafana/k6:1.3.0 AS k6
COPY load/payments.js /scripts/payments.js
CMD ["run", "--quiet", "/scripts/payments.js"]
