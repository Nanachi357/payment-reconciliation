FROM eclipse-temurin:21-jdk-jammy AS app
WORKDIR /app
COPY app/build/libs/app.jar /app/service.jar
ENTRYPOINT ["java","-jar","/app/service.jar"]
FROM eclipse-temurin:21-jdk-jammy AS provider
WORKDIR /app
COPY provider/build/libs/provider.jar /app/service.jar
ENTRYPOINT ["java","-jar","/app/service.jar"]
