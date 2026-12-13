FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY . .
RUN ./mvnw --batch-mode --no-transfer-progress -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S flowforge && adduser -S -G flowforge flowforge
COPY --from=build /build/core/target/flowforge-core-*.jar /app/flowforge-core.jar
USER flowforge
ENTRYPOINT ["java", "-jar", "/app/flowforge-core.jar"]
