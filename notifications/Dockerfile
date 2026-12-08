# syntax=docker/dockerfile:1
# Build context: repository root (needs the shared Maven Wrapper). See compose.yaml.
FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.24 AS build
WORKDIR /src
COPY mvnw ./
COPY .mvn/ .mvn/
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw
COPY notifications/pom.xml notifications/pom.xml
COPY notifications/src notifications/src
# Unit tests run on the host (./mvnw -f notifications/pom.xml verify); the image build only packages.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -f notifications/pom.xml -DskipTests package

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.24
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /src/notifications/target/notifications.jar /app/app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
