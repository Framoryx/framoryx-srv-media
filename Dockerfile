FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89

WORKDIR /app
ARG JAR_FILE=build/libs/framoryx-srv-media-0.0.1-SNAPSHOT.jar
COPY --chown=65532:65532 --chmod=0444 ${JAR_FILE} /app/application.jar
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/application.jar"]
