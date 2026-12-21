FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src src
RUN javac -d out src/tomato/*.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out out
EXPOSE 8080
CMD ["java", "-cp", "out", "tomato.Main"]
