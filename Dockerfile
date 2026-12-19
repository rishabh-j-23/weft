# syntax=docker/dockerfile:1

# ---- build stage -----------------------------------------------------------
# The reactor is built in one Maven invocation so weft-demo packages the starter
# and core modules from this tree (no local install step needed).
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY weft-core/pom.xml weft-core/
COPY weft-spring-boot-starter/pom.xml weft-spring-boot-starter/
COPY weft-spring-security-starter/pom.xml weft-spring-security-starter/
COPY weft-demo/pom.xml weft-demo/
COPY weft-core/src weft-core/src
COPY weft-spring-boot-starter/src weft-spring-boot-starter/src
COPY weft-spring-security-starter/src weft-spring-security-starter/src
COPY weft-demo/src weft-demo/src
RUN mvn -B -q -DskipTests -pl weft-demo -am package

# ---- runtime stage ---------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S weft && adduser -S weft -G weft
WORKDIR /app
COPY --from=build /build/weft-demo/target/weft-demo-*.jar app.jar
USER weft
EXPOSE 8088
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
# exec form would not expand JAVA_OPTS, so use sh -c; the JVM replaces the shell via exec.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
