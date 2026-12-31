# Stage 1: Build the application
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

# Copy Gradle wrapper, config, and sources
COPY build.gradle settings.gradle gradlew /app/
COPY gradle /app/gradle
COPY src /app/src

RUN chmod +x /app/gradlew && /app/gradlew bootJar --no-daemon

# Stage 2: Create the final minimal runtime image
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app

# Copy the executable JAR from the build stage
COPY --from=build --chown=app:app /app/build/libs/Chores-1.0.jar /app/Chores-1.0.jar

USER app
EXPOSE 8080

CMD ["java", "-jar", "Chores-1.0.jar"]