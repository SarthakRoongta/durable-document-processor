FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/document-processor.jar /app/document-processor.jar
COPY scripts/launch.sh /app/launch.sh
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["/bin/sh", "/app/launch.sh"]
