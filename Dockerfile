FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN set -eu;     for attempt in 1 2 3 4 5; do       if mvn -q -B dependency:go-offline; then exit 0; fi;       if [ "$attempt" -eq 5 ]; then exit 1; fi;       sleep $((attempt * 10));     done
COPY src ./src
RUN set -eu;     for attempt in 1 2 3 4 5; do       if mvn -q -B -DskipTests package; then exit 0; fi;       if [ "$attempt" -eq 5 ]; then exit 1; fi;       sleep $((attempt * 10));     done

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/tomato-live.jar app.jar
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70"
EXPOSE 8080
CMD ["java", "-jar", "app.jar"]
