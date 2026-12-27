# Jenkins 빌드 파드에는 JDK가 없어 jar도 여기서 만든다. 시험은 DB가 필요해 GitHub 검사(check)에서 돌린다.
FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar

# 셸이 없는 이미지. 들여다볼 때는 kubectl debug로 임시 컨테이너를 붙인다
FROM gcr.io/distroless/java21-debian13:nonroot@sha256:249e69f52732caa6fe4d316fbad209a624ca9652f9c3f61a0dfc91105bdee0e3
WORKDIR /app
COPY --from=build /src/build/libs/app.jar app.jar
USER 10001
EXPOSE 8080
# 힙 밖에서 150MB쯤 쓴다. 75로 두면 512Mi 제한을 넘겨 파드가 강제 종료될 수 있다
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "app.jar"]
