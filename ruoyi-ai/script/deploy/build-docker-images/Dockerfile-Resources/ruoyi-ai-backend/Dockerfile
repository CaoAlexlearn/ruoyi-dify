FROM eclipse-temurin:17-jdk

WORKDIR /app

RUN apt-get update \
    && apt-get install -y nodejs npm \
    && npm install -g npx \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/*

COPY ruoyi-admin.jar /app/ruoyi-admin.jar

EXPOSE 6039

CMD ["java", "-jar", "ruoyi-admin.jar"]