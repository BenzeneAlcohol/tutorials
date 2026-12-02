# Stage 1: build the jar with Maven
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q dependency:go-offline          # download libraries once; cached unless pom.xml changes
COPY src ./src
RUN mvn -q package

# Stage 2: a small image with only Java and the jar
FROM eclipse-temurin:21-jre
COPY --from=build /build/target/lab-app.jar /app.jar
CMD ["java", "-cp", "/app.jar", "lab.App"]
