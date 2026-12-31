#!/usr/bin/env bash
# 서버에서 실행하는 배포 스크립트. 두 저장소(백엔드, 화면)가 같은 파일을 쓰고, 다른 점은 app.sh에 있다.
#
#   bash releases/<커밋>/deploy/deploy.sh deploy   그 폴더의 소스를 배포한다 (GitHub Actions가 실행)
#   bash deploy/deploy.sh rollback                 바로 전 버전의 이미지로 되돌린다 (사람이 실행)
#
# 소스는 커밋마다 새 폴더(releases/<커밋>)에 풀어 빌드하므로 다른 버전의 파일이 섞이지 않는다.
# 서비스 폴더에서 바꾸는 것은 docker-compose*.yml, releases/, deploy/ 뿐이다. .env 같은 서버 전용 파일은 건드리지 않는다.
#
# 이미지 태그: current 지금 버전, previous 되돌릴 버전, candidate 확인 중인 새 버전, recovery 교체가 끝날 때까지 두는 복구 지점
set -euo pipefail

here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=/dev/null
source "$here/app.sh"
home=$(cd "${ATS_DEPLOY_HOME:-$APP_HOME}" && pwd -P)
releases=$home/releases
active_file=$home/docker-compose.yml
previous_file=$home/docker-compose.previous.yml
recovery_file=$home/docker-compose.recovery.yml
health_interval=${ATS_HEALTH_INTERVAL:-5}
health_tries=${ATS_HEALTH_TRIES:-36}
replacing=no
can_recover=no

fail() { echo "실패: $*" >&2; exit 1; }

# 옆에 다 쓴 뒤 이름을 바꿔, 쓰다 만 파일이 남지 않게 한다.
install_file() { cp "$1" "$2.tmp" && mv -f "$2.tmp" "$2"; }

image_id() { docker image inspect -f '{{.Id}}' "$1" 2>/dev/null || true; }

# compose <compose 파일> <이미지 태그> <명령...>  이전 버전의 compose 파일에는 image가 없어서 항상 지정해 준다.
compose() {
  local file=$1 tag=$2
  shift 2
  printf 'services:\n  %s:\n    image: %s:%s\n    pull_policy: never\n' "$SERVICE" "$IMAGE" "$tag" >"$releases/.image.yml"
  docker compose --project-directory "$home" --env-file "$home/.env" -f "$file" -f "$releases/.image.yml" "$@"
}
candidate_compose() { compose "$release/docker-compose.yml" candidate "$@"; }

# 세 번 연달아 기대한 답이 오고 재시작한 적이 없으면 정상으로 본다. 기대값 any는 어떤 HTTP 응답이든 좋다는 뜻이다.
wait_healthy() {
  local expected=$1 passes=0 code=000 restarts i
  for ((i = 0; i < health_tries; i++)); do
    code=$(curl -s -o /dev/null -m 5 -w '%{http_code}' "$HEALTH_URL" || true)
    if [ "$code" = "$expected" ] || { [ "$expected" = any ] && [ "$code" != 000 ]; }; then
      passes=$((passes + 1))
    else
      passes=0
    fi
    if [ "$passes" -ge 3 ]; then
      restarts=$(docker inspect -f '{{.RestartCount}}' "$CONTAINER") || return 1
      if [ "$restarts" = 0 ]; then return 0; fi
      echo "컨테이너가 ${restarts}번 재시작했습니다."
      return 1
    fi
    sleep "$health_interval"
  done
  echo "정상 응답이 없습니다. (마지막 응답 코드 $code)"
  return 1
}

start_current() { compose "$active_file" current up -d --no-build --force-recreate; }

save_recovery_point() {
  local container image
  if [ -f "$recovery_file" ] && [ -n "$(image_id "$IMAGE:recovery")" ]; then
    echo "지난 교체가 중간에 끊겼습니다. 그때 저장한 복구 지점을 그대로 씁니다."
    can_recover=yes
    return
  fi
  container=$(docker ps -aq --filter "name=^/?$CONTAINER\$")
  if [ -z "$container" ]; then
    echo "주의: 지금 돌고 있는 버전이 없어 자동 복구를 할 수 없습니다."
    return
  fi
  [ -f "$active_file" ] || fail "$active_file 이 없어 되돌릴 준비를 할 수 없습니다."
  image=$(docker inspect -f '{{.Image}}' "$container")
  docker tag "$image" "$IMAGE:recovery"
  install_file "$active_file" "$recovery_file"
  can_recover=yes
}

# replace_with <이미지 태그> <compose 파일> <기대하는 응답>
replace_with() {
  save_recovery_point
  replacing=yes
  docker tag "$IMAGE:$1" "$IMAGE:current"
  install_file "$2" "$active_file"
  start_current
  wait_healthy "$3"
  replacing=no
}

# 교체를 시작한 뒤 어떤 이유로든 끝나면(기동 실패, 연결 끊김) 복구 지점으로 돌아간다.
on_exit() {
  local status=$?
  [ "$replacing" = yes ] || exit "$status"
  trap '' HUP INT TERM PIPE
  set +e
  echo "새 버전이 정상으로 뜨지 않았습니다. 최근 로그:"
  docker logs --tail 40 "$CONTAINER" 2>&1
  if [ "$can_recover" != yes ]; then
    echo "되돌릴 이전 버전이 없습니다. 서버에서 직접 확인하세요."
    exit 1
  fi
  echo "이전 버전으로 복구합니다."
  if docker tag "$IMAGE:recovery" "$IMAGE:current" && install_file "$recovery_file" "$active_file" &&
    start_current && wait_healthy any; then
    rm -f "$recovery_file"
    docker image rm "$IMAGE:recovery" >/dev/null
    echo "복구 완료: 이전 버전이 돌고 있습니다. 이번 배포는 실패입니다."
  else
    echo "자동 복구도 실패했습니다. 서버에서 바로 확인하세요: docker logs $CONTAINER"
  fi
  exit 1
}
trap on_exit EXIT
trap 'exit 1' HUP INT TERM PIPE

# 교체가 끝난 뒤: 직전 버전을 previous로 남기고 더 오래된 것은 지운다.
finish() {
  local oldest current saved dir
  oldest=$(image_id "$IMAGE:previous")
  current=$(image_id "$IMAGE:current")
  saved=$(image_id "$IMAGE:recovery")
  if [ "$can_recover" = yes ]; then
    if [ "$saved" = "$current" ] && [ -f "$previous_file" ]; then
      rm -f "$recovery_file" # 같은 버전을 다시 배포했다. 되돌릴 버전은 그대로 둔다.
    else
      docker tag "$IMAGE:recovery" "$IMAGE:previous"
      mv -f "$recovery_file" "$previous_file"
      if [ -n "$oldest" ] && [ "$oldest" != "$current" ] && [ "$oldest" != "$saved" ]; then
        docker image rm "$oldest" >/dev/null || echo "오래된 이미지를 지우지 못했습니다. (배포에는 영향 없음)"
      fi
    fi
    docker image rm "$IMAGE:recovery" >/dev/null
  fi
  docker image rm "$IMAGE:candidate" >/dev/null
  if [ "$here" != "$home/deploy" ]; then
    mkdir -p "$home/deploy"
    install_file "$here/app.sh" "$home/deploy/app.sh"
    install_file "$here/deploy.sh" "$home/deploy/deploy.sh"
  fi
  for dir in "$releases"/*/; do
    if [ -n "${release:-}" ] && [ "$dir" != "$release/" ]; then rm -rf "$dir"; fi
  done
}

preflight() {
  local file
  command -v docker >/dev/null && command -v curl >/dev/null || fail "docker와 curl이 필요합니다."
  for file in "${REQUIRED_FILES[@]}"; do
    [ -f "$home/$file" ] || fail "서버에 $home/$file 파일이 없습니다."
  done
  mkdir -p "$releases"
}

case "${1:-}" in
deploy)
  release=$(cd "$here/.." && pwd -P)
  [ "$(dirname "$release")" = "$releases" ] || fail "$releases/<커밋> 폴더 안에서 실행해야 합니다."
  preflight
  # 여기부터 replace_with 전까지는 돌고 있는 버전을 건드리지 않는다.
  candidate_compose config -q
  docker build -t "$IMAGE:candidate" "$release"
  check_config
  replace_with candidate "$release/docker-compose.yml" "$HEALTH_CODE"
  finish
  echo "배포 완료. 되돌리기: bash $home/deploy/deploy.sh rollback"
  ;;
rollback)
  preflight
  [ -f "$previous_file" ] && [ -n "$(image_id "$IMAGE:previous")" ] || fail "되돌릴 이전 버전이 없습니다."
  check_rollback "$IMAGE:previous"
  docker tag "$IMAGE:previous" "$IMAGE:candidate"
  install_file "$previous_file" "$releases/.rollback.yml"
  replace_with candidate "$releases/.rollback.yml" any
  finish
  echo "되돌리기 완료. 한 번 더 실행하면 방금 버전으로 돌아갑니다."
  ;;
*)
  echo "사용법: deploy.sh deploy | rollback" >&2
  exit 2
  ;;
esac
