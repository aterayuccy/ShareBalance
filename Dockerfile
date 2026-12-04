FROM node:22-alpine AS client-build
WORKDIR /app/client
COPY client/package*.json ./
RUN npm ci
COPY client/ ./
RUN npm run build

FROM eclipse-temurin:21-jdk AS server-build
WORKDIR /app/server
COPY server/.mvn/ .mvn/
COPY server/mvnw server/pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -DskipTests dependency:go-offline
COPY server/src/ src/
COPY --from=client-build /app/client/dist/ /app/client/dist/
RUN ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY --from=server-build /app/server/target/demo-0.0.1-SNAPSHOT.jar /app/sharebalance.jar
RUN mkdir -p /var/lib/sharebalance && chown 10001:10001 /var/lib/sharebalance
USER 10001
ENV PORT=1010 SERVER_SERVLET_SESSION_COOKIE_SECURE=true
EXPOSE 1010
ENTRYPOINT ["java", "-jar", "/app/sharebalance.jar"]
