FROM maven:3.9.11-eclipse-temurin-21-alpine AS builder
WORKDIR /src
COPY pom.xml .
COPY src/ src/
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /src/target/trade-service.jar app.jar
USER 10001
ENTRYPOINT ["java", "-jar", "app.jar"]
