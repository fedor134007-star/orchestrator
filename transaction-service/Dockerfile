FROM gradle:9.5.1-jdk25 AS build

WORKDIR /home/gradle/project

COPY build.gradle.kts settings.gradle.kts ./
COPY openapi ./openapi
COPY src ./src

# Тесты требуют Docker (Testcontainers), поэтому образ собираем без них.
RUN gradle --no-daemon clean bootJar -x test

FROM eclipse-temurin:25-jre

RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY --from=build /home/gradle/project/build/libs/transaction-service.jar app.jar

EXPOSE 8082

CMD ["java", "-jar", "app.jar"]
