# 구조와 이유는 레포 맨 위 Dockerfile과 같다. jar도 여기서 만든다
FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY . .
# 캐시를 다른 이미지와 나눈다. 함께 쓰면 동시에 만들 때 Gradle 잠금에서 실패한다
RUN --mount=type=cache,id=gradle-crawler,target=/root/.gradle ./gradlew --no-daemon bootJar

FROM gcr.io/distroless/java21-debian13:nonroot@sha256:249e69f52732caa6fe4d316fbad209a624ca9652f9c3f61a0dfc91105bdee0e3
WORKDIR /app
COPY --from=build /src/build/libs/app.jar app.jar
USER 10001
EXPOSE 8092
# 512MB에서 동시 8건을 재면 힙 247MB에 전체 최대 424MB를 쓴다. 비율을 올리면 여유가 줄어든다
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-Djava.io.tmpdir=/tmp", "-jar", "app.jar"]
