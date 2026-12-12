#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

for command in docker curl java node; do
  command -v "$command" >/dev/null 2>&1 || {
    echo "Missing required command: $command" >&2
    exit 1
  }
done

if [[ ! -f .env ]]; then
  cp .env.example .env
  echo "Created .env. Set SILICONFLOW_API_KEY and replace the example passwords, then run this script again."
  exit 1
fi

set -a
# shellcheck disable=SC1091
source .env
set +a

for variable in \
  DB_PASSWORD MYSQL_ROOT_PASSWORD REDIS_PASSWORD MINIO_SECRET_KEY SILICONFLOW_API_KEY; do
  value="${!variable:-}"
  if [[ -z "$value" || "$value" == change-* ]]; then
    echo "Set a non-example value for $variable in .env" >&2
    exit 1
  fi
done

if [[ ! -d mysql/data/mysql && "${DB_USERNAME:-}" != "${MYSQL_APP_USER:-dovideo}" ]]; then
  echo "DB_USERNAME and MYSQL_APP_USER must match for a fresh database." >&2
  exit 1
fi

java_version="$(java -version 2>&1 | awk -F '"' '/version/ { print $2; exit }')"
java_major="${java_version%%.*}"
[[ "$java_major" == "1" ]] && java_major="$(cut -d. -f2 <<<"$java_version")"
node_major="$(node --version | sed 's/^v//' | cut -d. -f1)"
(( java_major >= 21 )) || { echo "JDK 21+ is required; found $java_version" >&2; exit 1; }
node_minor="$(node --version | cut -d. -f2)"
(( node_major > 22 || (node_major == 22 && node_minor >= 12) )) || { echo "Node.js 22.12+ is required; found $(node --version)" >&2; exit 1; }

for tool in ffmpeg ffprobe; do
  command -v "${FFMPEG_DIR:+$FFMPEG_DIR/}$tool" >/dev/null || { echo "Missing $tool" >&2; exit 1; }
done
languages="$("${OCR_COMMAND:-tesseract}" --list-langs 2>&1)" || { echo "Check OCR_COMMAND" >&2; exit 1; }
for lang in chi_sim eng; do
  grep -qx "$lang" <<<"$languages" || { echo "Missing OCR language: $lang" >&2; exit 1; }
done
"${YTDLP_PATH:-yt-dlp}" --version >/dev/null 2>&1 || echo "URL import unavailable. Check YTDLP_PATH." >&2
if [[ "${QDRANT_ENABLED:-true}" == true ]]; then
  [[ -n "${QDRANT_API_KEY:-}" && "$QDRANT_API_KEY" != change-* ]] || { echo "Set QDRANT_API_KEY" >&2; exit 1; }
  export COMPOSE_PROFILES=vector
fi
docker info >/dev/null
docker compose --env-file .env config --quiet

# RocketMQ 镜像以 uid 3000 运行，而 Docker 首次创建的命名卷属于 root，
# broker 会因写不了 commitlog 与日志而立即退出（exit 253）。首次启动前先修正属主。
docker compose --env-file .env run --rm --no-deps --user root --entrypoint sh rmqbroker -c \
  'for dir in /home/rocketmq/store /home/rocketmq/logs; do mkdir -p "$dir"; if [ "$(stat -c %u:%g "$dir")" != 3000:3000 ]; then chown -R 3000:3000 "$dir"; fi; done'

docker compose --env-file .env up --wait --wait-timeout 120

if [[ "${QDRANT_ENABLED:-true}" == true ]]; then
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  --header "api-key: ${QDRANT_API_KEY}" \
  http://127.0.0.1:6333/healthz >/dev/null
fi
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  http://127.0.0.1:9000/minio/health/live >/dev/null

echo "Waiting for RocketMQ broker to register..."
registered=false
for _ in $(seq 1 30); do
  docker compose --env-file .env exec -T rmqbroker sh -c \
    '$ROCKETMQ_HOME/bin/mqadmin clusterList -n rmqnamesrv:9876' 2>/dev/null | grep -q 'broker-a' && { registered=true; break; }
  sleep 2
done

if ! $registered; then
  echo "RocketMQ broker-a did not register" >&2
  docker compose --env-file .env ps rmqbroker
  exit 1
fi

# 显式创建分析主题：消费者订阅的主题不存在时拿不到路由，会一直空转，
# 不能依赖 RocketMQ 的自动建主题。updateTopic 对已存在的主题是幂等的。
for topic in "${ROCKETMQ_ANALYSIS_TOPIC:-video-analysis-topic}" \
             "${ROCKETMQ_ANALYSIS_DEAD_TOPIC:-video-analysis-dead-topic}"; do
  docker compose --env-file .env exec -T rmqbroker sh -c \
    "\$ROCKETMQ_HOME/bin/mqadmin updateTopic -n rmqnamesrv:9876 -c DefaultCluster -t $topic" >/dev/null || {
    echo "Failed to create RocketMQ topic: $topic" >&2
    exit 1
  }
  echo "RocketMQ topic ready: $topic"
done

docker compose --env-file .env ps
echo
echo "Infrastructure is ready. Start the backend with:"
echo "  set -a; source .env; set +a; cd server && ./mvnw spring-boot:run"
