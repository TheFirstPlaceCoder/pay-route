FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml mvnw ./
COPY .mvn .mvn
COPY config config
COPY src/main src/main
RUN sh ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir /ledger && chown 10001:10001 /ledger
COPY --from=build /src/target/pay-route-0.1.0.jar /app/pay-route.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/pay-route.jar"]
