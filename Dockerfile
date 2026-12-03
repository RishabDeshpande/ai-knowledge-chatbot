# AI Knowledge Chatbot: single container (Spring Boot API + static web UI + embedded H2 + ONNX embeddings)
# Build context = repository root (the UI in ./frontend is packaged into the jar by backend/pom.xml).

# ---- build ---------------------------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY backend/pom.xml backend/pom.xml
RUN mvn -B -q -f backend/pom.xml dependency:go-offline
COPY backend/src backend/src
COPY frontend frontend
# Tests run locally / in CI (they load the embedding model and take ~1 min); the image build only packages.
RUN mvn -B -q -f backend/pom.xml -DskipTests package \
 && cp backend/target/knowledge-chatbot-*.jar /src/app.jar

# ---- runtime -------------------------------------------------------------------------------
# Ubuntu (glibc) based JRE: ONNX Runtime's bundled native library does not run on Alpine/musl.
FROM eclipse-temurin:17-jre-jammy
RUN groupadd --system app && useradd --system --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && mkdir -p /app /data && chown app:app /app /data
WORKDIR /app
COPY --from=build /src/app.jar /app/app.jar
COPY deploy/docker-entrypoint.sh /app/docker-entrypoint.sh
RUN chmod 0755 /app/docker-entrypoint.sh

# Memory (512 MB heap; the rest is ONNX Runtime, metaspace, tokenizer tables): ~780 MiB idle, 833 MB in production
# (Phase 0), and a 920-960 MiB plateau under sustained heavy load with evaluation runs (Phase 1/2, measured locally).
# A 358 MB heap runs out of memory at start-up. Run with >= 1 GB of container memory; more for heavy load.
ENV SPRING_PROFILES_ACTIVE=prod \
    DATA_DIR=/data \
    JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseSerialGC -Xss512k -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp"

# /data must be a persistent volume (H2 database: conversations, usage/cost records, stored embeddings).
# Mount it with the platform's volume feature or `docker run -v`, not a Dockerfile VOLUME (Railway rejects VOLUME).
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${PORT:-8080}/api/health" >/dev/null || exit 1
ENTRYPOINT ["/app/docker-entrypoint.sh"]
