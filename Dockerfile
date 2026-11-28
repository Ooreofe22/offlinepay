# --- Build stage ---
FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
WORKDIR /app
COPY pom.xml ./
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn clean package -DskipTests -B

# --- Run stage ---
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S spring && adduser -S spring -G spring
COPY --from=build /app/target/*.jar app.jar
USER spring

# A container is a deployment, so it runs the prod profile (PostgreSQL, real emails, strict secrets)
ENV SPRING_PROFILE=prod
# Size the JVM heap from the container's memory limit instead of the host's
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
# Railway and Cloud Run pass the port in $PORT; 8081 is only the local default
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
