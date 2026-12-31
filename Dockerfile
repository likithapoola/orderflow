FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
# Tests need Docker (Testcontainers), so run them on the host with ./mvnw test.
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:25-jre
COPY --from=build /app/target/orderflow-*.jar /app.jar
USER 1000
ENTRYPOINT ["java", "-jar", "/app.jar"]
