#!/usr/bin/env bash
# Run in a disposable runner. Do not touch developer volumes or their .env.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
sandbox="$(mktemp -d)"
export COMPOSE_PROJECT_NAME="dovideo-it-$(openssl rand -hex 6)"
export COMPOSE_PROFILES=vector
cd "$sandbox"
mkdir scripts
cp "$root"/docker-compose.yml .
cp -R "$root"/rocketmq "$root"/infra .
cp "$root"/scripts/dev-up.sh scripts/
cp "$root"/.env.example .env
sed -i -E "s/=change-[^ ]*$/=$(openssl rand -hex 16)/; s/^SILICONFLOW_API_KEY=.*/SILICONFLOW_API_KEY=fixture/" .env
set -a
source .env
set +a
export DB_URL="${DB_URL/localhost/127.0.0.1}"
export REDIS_HOST=127.0.0.1 MINIO_ENDPOINT=http://127.0.0.1:9000 QDRANT_URL=http://127.0.0.1:6333
export SILICONFLOW_BASE_URL=http://127.0.0.1:18997/v1 ASR_URL=http://127.0.0.1:18997/transcribe
trap 'cd "$sandbox"; docker compose down --volumes --remove-orphans' EXIT
export QUEUE_ANALYSIS_TOTAL=1 QUEUE_ANALYSIS_USER=1
export METRICS_ENABLED=true METRICS_TOKEN="$(openssl rand -hex 24)"
bash scripts/dev-up.sh
# Exercise the real migrations in a separate empty schema inside this disposable Compose project.
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot' <<'SQL'
CREATE DATABASE dovideo_ci;
GRANT ALL ON dovideo_ci.* TO 'dovideo'@'%';
SQL
(
  export DOVIDEO_IT_PORT=3307 DOVIDEO_IT_USER="$MYSQL_APP_USER" DOVIDEO_IT_PASSWORD="$DB_PASSWORD" DOVIDEO_MEDIA_IT=1
  cd "$root/server"
  bash ../scripts/ci-maven.sh -B org.jacoco:jacoco-maven-plugin:0.8.13:prepare-agent package
)
export JACOCO_AGENT="$HOME/.m2/repository/org/jacoco/org.jacoco.agent/0.8.13/org.jacoco.agent-0.8.13-runtime.jar"
export COVERAGE="$root/server/target/jacoco.exec"
python3 -u "$root/scripts/stack_test.py" "$root"/server/target/server-*.jar
docker compose exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -N -B "$MYSQL_DATABASE"' < "$root/scripts/audit-orphans.sql"
cd "$root/server"
bash ../scripts/ci-maven.sh -B org.jacoco:jacoco-maven-plugin:0.8.13:report
python3 ../scripts/check-coverage.py target/site/jacoco/jacoco.xml --stack
