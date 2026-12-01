FROM node:22-alpine AS client-build

WORKDIR /app/client
COPY client/package.json client/package-lock.json ./
RUN npm ci
COPY client/ ./
RUN npm run build

FROM eclipse-temurin:21-jdk AS server-build

WORKDIR /app/server
COPY server/.mvn/ .mvn/
COPY server/mvnw server/pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -DskipTests dependency:go-offline
COPY server/src/ src/
RUN ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy

WORKDIR /app
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        apache2 libapache2-mod-php php-sqlite3 php-curl \
    && rm -rf /var/lib/apt/lists/* \
    && a2enmod proxy_http \
    && install -d -o www-data -g www-data -m 0700 /var/lib/sharebalance
ENV PORT=1010 SHAREBALANCE_DATA_DIR=/var/lib/sharebalance
COPY docker/site.conf /etc/apache2/sites-available/000-default.conf
RUN printf 'Listen ${PORT}\n' > /etc/apache2/ports.conf
COPY --from=server-build /app/server/target/demo-0.0.1-SNAPSHOT.jar app.jar
COPY --from=client-build /app/client/dist/ /app/alwaysdata/root/
COPY alwaysdata/site/api/ /app/alwaysdata/root/api/
COPY alwaysdata/api/ /app/alwaysdata/api/
COPY docker/start.sh /app/start.sh
EXPOSE 1010
ENTRYPOINT ["bash", "/app/start.sh"]
