FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /source
COPY pom.xml ./
COPY common common
COPY auth-service auth-service
COPY wallet-service wallet-service
COPY bank-simulator bank-simulator
COPY notification-service notification-service
ARG SERVICE
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -q -pl ${SERVICE} -am package -DskipTests
RUN cp ${SERVICE}/target/${SERVICE}-1.0.0-SNAPSHOT.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S wallet && adduser -S wallet -G wallet
USER wallet
WORKDIR /app
COPY --from=build --chown=wallet:wallet /app.jar app.jar
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=30 CMD wget -q -O /dev/null http://localhost:8080/actuator/health/readiness || exit 1
ENTRYPOINT ["java","-XX:MaxRAMPercentage=65","-jar","app.jar"]
