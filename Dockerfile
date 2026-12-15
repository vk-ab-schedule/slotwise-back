FROM eclipse-temurin:25-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
COPY app/build/libs/slotwise-back.jar /app/slotwise-back.jar
USER 10001:10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=55", "-jar", "/app/slotwise-back.jar"]
