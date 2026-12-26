FROM eclipse-temurin:21-jdk AS build

WORKDIR /src
COPY Gateway/ ./Gateway/
RUN find Gateway -type f -name '*.java' -print0 \
    | xargs -0 javac --release 21 -encoding UTF-8 -d /classes

FROM eclipse-temurin:21-jre

WORKDIR /opt/gateway
COPY --from=build /classes/ ./classes/
COPY config.properties ./config.properties
COPY server-dashboard.html ./server-dashboard.html
COPY docker/gateway-entrypoint.sh ./gateway-entrypoint.sh
RUN sed -i 's/\r$//' gateway-entrypoint.sh

ENTRYPOINT ["bash", "/opt/gateway/gateway-entrypoint.sh"]