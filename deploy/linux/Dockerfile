FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
WORKDIR /opt/opsbridge
COPY --chown=10001:10001 application.jar ./application.jar
USER 10001:10001
ENV TZ=UTC
ENTRYPOINT ["java","-XX:MaxRAMPercentage=65","-Dfile.encoding=UTF-8","-jar","application.jar"]
