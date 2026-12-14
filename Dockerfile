FROM eclipse-temurin:21-jre
ARG APP_JAR
COPY ${APP_JAR} /app/app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
