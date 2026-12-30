# The final image embeds the ask skill from the BuildKit context "skillctx".
# Compose supplies it from ./.claude/skills. For a standalone build use:
#   docker build --build-context skillctx=../.claude/skills -t report-studio-server .
FROM registry.cn-hangzhou.aliyuncs.com/dockerhub_mirror/java:17-anolis AS builder

RUN curl -fsSL -o /tmp/maven.tgz https://repo.huaweicloud.com/apache/maven/maven-3/3.9.9/binaries/apache-maven-3.9.9-bin.tar.gz \
    && tar -xzf /tmp/maven.tgz -C /opt \
    && ln -s /opt/apache-maven-3.9.9 /opt/maven
ENV PATH="/opt/maven/bin:${PATH}"

WORKDIR /src
COPY maven-settings.xml /root/.m2/settings.xml
COPY pom.xml .
COPY src ./src
RUN mvn -B -DskipTests package \
    && cp target/report-studio-server-*.jar /tmp/app.jar

FROM registry.cn-hangzhou.aliyuncs.com/dockerhub_mirror/java:17-anolis

RUN yum install -y wqy-microhei-fonts \
    && yum clean all \
    && rm -rf /var/cache/yum

WORKDIR /app
COPY --from=builder /tmp/app.jar /app/app.jar
COPY --from=skillctx aps-plan-ask /app/skills/aps-plan-ask
EXPOSE 8086
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0 -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
