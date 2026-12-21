FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src src
RUN javac -d out src/tomato/*.java

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y libpostgresql-jdbc-java
WORKDIR /app
COPY --from=build /app/out out
EXPOSE 8080
CMD ["java", "-cp", "out:/usr/share/java/postgresql.jar", "tomato.Main"]
