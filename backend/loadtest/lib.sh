#!/bin/bash
# 부하 측정 스크립트 공용 함수 (#45). REPO와 OUT을 정한 뒤 source 한다.
#
# 모든 대기에는 시간 제한이 있고, 실패하면 원인을 출력하고 0이 아닌 코드로 끝난다.
# 여러 회차를 이어 돌릴 때 한 회차의 실패가 무한 대기나 잘못된 측정값으로 이어지지 않게 한다.
DB_NAME="${DB_NAME:-tokit}"
RABBIT_VHOST="${RABBIT_VHOST:-/}"
PG="docker exec -i tokit-postgres psql -U tokit -d $DB_NAME -q"
# 관리 API의 큐 길이는 몇 초 늦게 갱신된다. 적재 직후 0으로 보여 소진이 끝난 것으로 오인하므로 브로커에 직접 묻는다.
depth(){ docker exec tokit-rabbitmq rabbitmqctl -q list_queues -p "$RABBIT_VHOST" name messages --no-table-headers \
         | awk '$1=="tokit.order.queue"{print $2; found=1} END{if(!found) exit 1}'; }
APP_PID=""
STARTUP_TIMEOUT="${STARTUP_TIMEOUT:-120}"
STOP_TIMEOUT="${STOP_TIMEOUT:-30}"

fail(){ echo "ERROR: $*" >&2; exit 1; }

# 측정에 필요한 인프라가 떠 있는지 먼저 확인한다. 꺼져 있으면 앱 기동을 기다릴 이유가 없다.
check_infra(){
  docker info >/dev/null 2>&1 || fail "Docker 데몬에 연결할 수 없습니다. Docker Desktop을 실행하세요."
  docker exec tokit-postgres pg_isready -U tokit -d tokit >/dev/null 2>&1 \
    || fail "PostgreSQL(tokit-postgres)이 응답하지 않습니다. 'docker compose up -d postgres redis rabbitmq'를 실행하세요."
  [ "$(docker exec tokit-redis redis-cli ping 2>/dev/null)" = "PONG" ] \
    || fail "Redis(tokit-redis)가 응답하지 않습니다."
  docker exec tokit-rabbitmq rabbitmq-diagnostics -q check_port_connectivity >/dev/null 2>&1 \
    || fail "RabbitMQ(tokit-rabbitmq)가 응답하지 않습니다."
}

stop_app(){
  local pid deadline=$((SECONDS + STOP_TIMEOUT))
  pid=$(lsof -ti :18080 -sTCP:LISTEN 2>/dev/null || true)
  [ -n "$pid" ] && kill $pid 2>/dev/null || true
  while lsof -ti :18080 -sTCP:LISTEN >/dev/null 2>&1; do
    [ $SECONDS -lt $deadline ] || fail "18080 포트의 앱(PID $pid)이 ${STOP_TIMEOUT}초 안에 종료되지 않았습니다."
    sleep 1
  done
  APP_PID=""
}

start_app(){
  cd "$REPO/backend"
  # 이전 실행의 로그가 남아 있으면 그 안의 "Started"를 이번 기동으로 오인한다.
  : > "$OUT/app.log"
  PORT=18080 MANAGEMENT_PORT=18081 SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-loadtest}" \
    DB_NAME="$DB_NAME" SPRING_RABBITMQ_VIRTUAL_HOST="$RABBIT_VHOST" \
    MATCHING_PROFILING_ENABLED="${MATCHING_PROFILING_ENABLED:-false}" \
    SPRING_RABBITMQ_LISTENER_SIMPLE_CONCURRENCY=${CONC:-4} \
    SPRING_RABBITMQ_LISTENER_SIMPLE_MAX_CONCURRENCY=${CONC:-4} \
    java -jar build/libs/backend-0.0.1-SNAPSHOT.jar > "$OUT/app.log" 2>&1 &
  APP_PID=$!
  local deadline=$((SECONDS + STARTUP_TIMEOUT))
  until grep -q "Started TokitApplication" "$OUT/app.log"; do
    if grep -q "APPLICATION FAILED" "$OUT/app.log" || ! kill -0 "$APP_PID" 2>/dev/null; then
      show_startup_failure; fail "앱 기동에 실패했습니다. 전체 로그: $OUT/app.log"
    fi
    if [ $SECONDS -ge $deadline ]; then
      show_startup_failure; fail "앱이 ${STARTUP_TIMEOUT}초 안에 기동하지 않았습니다. 전체 로그: $OUT/app.log"
    fi
    sleep 1
  done
}

show_startup_failure(){
  grep -E "Caused by|Description:|Connection refused|Unable to access jarfile" "$OUT/app.log" | tail -5 >&2 || true
}

purge_queues(){
  docker exec tokit-rabbitmq rabbitmqctl purge_queue -p "$RABBIT_VHOST" tokit.order.queue >/dev/null 2>&1 || true
  docker exec tokit-rabbitmq rabbitmqctl purge_queue -p "$RABBIT_VHOST" tokit.order.dlq   >/dev/null 2>&1 || true
}

# 어디서 실패하든 이 스크립트가 띄운 앱은 남기지 않는다.
trap '[ -n "$APP_PID" ] && kill "$APP_PID" 2>/dev/null || true' EXIT

[ -f "$REPO/backend/build/libs/backend-0.0.1-SNAPSHOT.jar" ] \
  || fail "실행할 jar가 없습니다. backend에서 './gradlew bootJar'를 먼저 실행하세요."
check_infra
