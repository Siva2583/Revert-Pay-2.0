# backend/Dockerfile
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /app

COPY backend/pom.xml ./pom.xml
RUN mvn dependency:go-offline -B

COPY backend/src ./src
RUN mvn package -Dmaven.test.skip=true -B

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

RUN apk add --no-cache curl && addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --from=build /app/target/*.jar ./app.jar

USER appuser

EXPOSE 10000

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD-SHELL curl -fsS "http://localhost:${PORT:-8080}/actuator/health" || exit 1

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=60.0", "-Duser.timezone=Asia/Kolkata", "-jar", "app.jar"]