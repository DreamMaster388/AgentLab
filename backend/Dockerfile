# ---------- 构建阶段 ----------
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /build

# 可选镜像加速（默认阿里云）；传空字符串则使用 Maven 中央仓库
ARG MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/public

# 先只拷 pom，利用 Docker 层缓存避免每次改代码都重新下载依赖
COPY pom.xml .
RUN set -eux; \
    if [ -n "${MAVEN_MIRROR_URL}" ]; then \
        mkdir -p /root/.m2; \
        printf '%s\n' \
            '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">' \
            '  <mirrors>' \
            '    <mirror>' \
            '      <id>agentlab-mirror</id>' \
            '      <mirrorOf>central</mirrorOf>' \
            "      <url>${MAVEN_MIRROR_URL}</url>" \
            '    </mirror>' \
            '  </mirrors>' \
            '</settings>' > /root/.m2/settings.xml; \
    fi; \
    mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -DskipTests package

# ---------- 运行阶段 ----------
FROM eclipse-temurin:21-jre

RUN set -eux; \
    command -v curl >/dev/null 2>&1 || { \
        apt-get update; \
        apt-get install -y --no-install-recommends curl; \
        rm -rf /var/lib/apt/lists/*; \
    }; \
    groupadd --system app; \
    useradd --system --gid app --home-dir /app app

WORKDIR /app

COPY --from=build /build/target/*.jar /app/app.jar
RUN chown -R app:app /app

USER app

ENV TZ=Asia/Shanghai \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=5 \
    CMD curl -fsS http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
