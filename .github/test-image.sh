#!/usr/bin/env bash
set -euo pipefail

image="ghcr.io/vk-ab-schedule/slotwise-back"
if [[ "$GITHUB_EVENT_NAME" == pull_request ]]; then
  [[ "$PR_NUMBER" =~ ^[0-9]+$ ]]
  prefix="pr-$PR_NUMBER"
else
  [[ "$GITHUB_EVENT_NAME" == push && "$GITHUB_REF_NAME" =~ ^(main|sprint/[A-Za-z0-9._-]{1,108})$ ]]
  prefix=${GITHUB_REF_NAME//\//-}
fi
tag="$image:$prefix-${GITHUB_SHA:0:12}"
docker build --label "org.opencontainers.image.source=$GITHUB_SERVER_URL/$GITHUB_REPOSITORY" \
  --label "org.opencontainers.image.revision=$GITHUB_SHA" -t "$tag" .

name="smoke-back-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"
response=$(mktemp)
cleanup() {
  if (( $? != 0 )); then docker logs --tail 100 "$name" || true; fi
  rm -f "$response"
  docker rm -fv "$name" >/dev/null 2>&1 || true
  docker rm -fv "$name-db" >/dev/null 2>&1 || true
  docker network rm "$name" >/dev/null 2>&1 || true
}
trap cleanup EXIT
docker network create "$name"
password=$(openssl rand -hex 24)
docker run -d --name "$name-db" --network "$name" --network-alias db \
  -e POSTGRES_DB=slotwise -e POSTGRES_USER=slotwise -e POSTGRES_PASSWORD="$password" postgres:18
for attempt in {1..60}; do
  if docker exec "$name-db" pg_isready -h 127.0.0.1 -U slotwise -d slotwise; then break; fi
  sleep 1
done
docker exec "$name-db" pg_isready -h 127.0.0.1 -U slotwise -d slotwise
docker run -d --name "$name" --network "$name" -p 127.0.0.1::8080 \
  -e SPRING_DOCKER_COMPOSE_ENABLED=false \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://db:5432/slotwise \
  -e SPRING_DATASOURCE_USERNAME=slotwise -e SPRING_DATASOURCE_PASSWORD="$password" "$tag"
port=$(docker port "$name" 8080/tcp | cut -d: -f2)
for attempt in {1..90}; do
  if [[ $(curl -s --max-time 3 -o "$response" -w '%{http_code}' "http://127.0.0.1:$port/actuator/health") == 200 ]] && jq -e '.status == "UP"' "$response" >/dev/null; then
    echo "Smoke passed: $tag"
    echo "tag=$tag" >> "$GITHUB_OUTPUT"
    echo "alias=$image:$prefix" >> "$GITHUB_OUTPUT"
    exit 0
  fi
  [[ $(docker inspect -f '{{.State.Running}}' "$name") == true ]] || break
  sleep 2
done
exit 1
