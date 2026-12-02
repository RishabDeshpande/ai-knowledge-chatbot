#!/bin/sh
# Starts the chatbot. Listens on $PORT (set by Railway/Render/Heroku-style platforms), else 8080.
# Volumes are often mounted root-owned: when started as root, make the data directory writable for the
# unprivileged 'app' user, then drop privileges. Java runs as PID 1 (exec) so it receives SIGTERM and
# Spring closes the H2 database cleanly on shutdown/redeploy.
set -e
DATA_DIR="${DATA_DIR:-/data}"
mkdir -p "$DATA_DIR"
export SERVER_PORT="${PORT:-${SERVER_PORT:-8080}}"
if [ "$(id -u)" = "0" ]; then
  chown -R app:app "$DATA_DIR"
  exec setpriv --reuid=app --regid=app --init-groups java $JAVA_OPTS -jar /app/app.jar "$@"
fi
exec java $JAVA_OPTS -jar /app/app.jar "$@"
