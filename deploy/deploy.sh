#!/usr/bin/env bash
# 서버에서 실행하는 배포 스크립트. 두 저장소(백엔드, 화면)가 같은 파일을 쓰고, 다른 점은 app.sh에 있다.
#
#   bash releases/<커밋>/deploy/deploy.sh deploy   그 폴더의 소스를 배포한다 (GitHub Actions가 실행)
#   bash deploy/deploy.sh rollback                 바로 전 버전의 이미지로 되돌린다 (사람이 실행)
#
# 소스는 커밋마다 새 폴더(releases/<커밋>)에 풀어 빌드하므로 다른 버전의 파일이 섞이지 않는다.
# 서비스 폴더에서 바꾸는 것은 docker-compose*.yml, releases/, deploy/ 뿐이다. .env 같은 서버 전용 파일은 건드리지 않는다.
#
# 이 스크립트의 출력은 공개된 Actions 로그에 남는다. compose, 설정 검사, 앱의 출력에는 .env나 설정 파일의 값이
# 섞일 수 있으므로 서버의 deploy/logs(본인만 읽기)에만 남기고, 화면에는 정해진 문구만 찍는다.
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
release=
log=
# compose 출력을 파일로 돌린 채 끝나도 on_exit의 안내는 화면에 나오도록 원래 출력을 기억해 둔다.
exec 3>&1 4>&2
locked=no
replacing=no
can_recover=no

fail() {
  echo "실패: $*" >&2
  if [ -n "$log" ]; then echo "자세한 내용은 서버의 $log 에 있습니다." >&2; fi
  exit 1
}

# 옆에 다 쓴 뒤 이름을 바꿔, 쓰다 만 파일이 남지 않게 한다.
install_file() { cp "$1" "$2.tmp" && mv -f "$2.tmp" "$2"; }

image_id() { docker image inspect -f '{{.Id}}' "$1" 2>/dev/null || true; }

# compose_raw <compose 파일> <이미지 태그> <명령...>  이전 버전의 compose 파일에는 image가 없어서 항상 지정해 준다.
# 출력에 비밀값이 섞일 수 있으므로 직접 부르지 말고 compose나 check_compose를 쓴다.
compose_raw() {
  local file=$1 tag=$2
  shift 2
  printf 'services:\n  %s:\n    image: %s:%s\n    pull_policy: never\n' "$SERVICE" "$IMAGE" "$tag" >"$releases/.image.yml"
  docker compose --project-directory "$home" --env-file "$home/.env" -f "$file" -f "$releases/.image.yml" "$@"
}
compose() { compose_raw "$@" >>"$log" 2>&1; }
candidate_compose() { compose "$release/docker-compose.yml" candidate "$@"; }

# compose는 따옴표 없는 $와 # 뒤, 큰따옴표 안의 역슬래시를 조용히 바꾸거나 자른다. 값은 보여주지 않고 줄 번호만 알려준다.
check_env_file() {
  local lines
  lines=$(awk '
    { sub(/\r$/, "") }
    /^[ \t]*(#|$)/ { next }
    !/^[ \t]*(export[ \t]+)?[A-Za-z_][A-Za-z0-9_]*[ \t]*=/ { print NR; next }
    {
      sub(/^[^=]*=[ \t]*/, "")
      first = substr($0, 1, 1)
      if (first == "\047") ok = /^\047([^\047\\]|\\.)*\047[ \t]*(#.*)?$/
      else if (first == "\"") ok = /^"[^"\\$]*"[ \t]*(#.*)?$/
      else ok = !/[$]/ && !/[ \t]#/
      if (!ok) print NR
    }' "$home/.env" | paste -sd, -)
  [ -z "$lines" ] || fail ".env의 ${lines}번째 줄을 고쳐야 합니다. 값에 \$, #, 역슬래시(\\)가 있으면 작은따옴표로 감싸고, 따옴표를 닫고, 설명은 다른 줄에 적으세요."
}

# 빌드 증명(provenance)에는 빌드 시각이 들어가, 신형(containerd) 이미지 저장소에서는 같은 커밋도 빌드할 때마다 이미지 번호가 바뀐다.
# 그러면 finish가 같은 버전인 줄 모르고 previous를 덮어쓰므로 끈다. 이 옵션이 없는 예전 docker는 증명도 붙이지 않으므로 그냥 빌드한다.
build_candidate() {
  local build=(docker build)
  case "$(docker build --help 2>&1)" in *--provenance*) build+=(--provenance=false) ;; esac
  "${build[@]}" --label "ats.app=$IMAGE" -t "$IMAGE:candidate" "$release"
}

# check_compose <compose 파일>: 돌고 있는 버전을 건드리기 전에 compose 설정과 .env를 해석해 본다.
check_compose() {
  local output status=0 name missing=
  output=$(compose_raw "$1" candidate config -q 2>&1) || status=$?
  printf '%s\n' "$output" >>"$log"
  if [ "$status" != 0 ]; then
    # 이름은 오류 문구가 아니라 저장소에 공개된 compose 파일에서 가져온다.
    for name in $(sed -n 's/.*\${\([A-Z_]*\):?.*/\1/p' "$1"); do
      case "$output" in *"required variable $name is missing"*) missing="$missing $name" ;; esac
    done
    if [ -n "$missing" ]; then fail ".env에 값이 필요합니다:$missing"; fi
    fail "docker-compose.yml이나 .env를 해석하지 못했습니다."
  fi
  case "$output" in *"variable is not set"*) fail ".env나 docker-compose.yml이 없는 변수를 가리켜 값이 잘립니다." ;; esac
}

# responds <기대한 응답 코드 또는 any> <시도 횟수>: 세 번 연달아 기대한 답이 오면 성공. any는 어떤 HTTP 응답이든 좋다는 뜻이다.
responds() {
  local expected=$1 tries=$2 passes=0 code i
  for ((i = 0; i < tries; i++)); do
    code=$(curl -s -o /dev/null -m 5 -w '%{http_code}' "$HEALTH_URL" || true)
    if [ "$code" = "$expected" ] || { [ "$expected" = any ] && [ "$code" != 000 ]; }; then
      passes=$((passes + 1))
    else
      passes=0
    fi
    if [ "$passes" -ge 3 ]; then return 0; fi
    sleep "$health_interval"
  done
  echo "정상 응답이 없습니다. (마지막 응답 코드 $code)"
  return 1
}

# 방금 교체한 컨테이너는 재시작한 적도 없어야 정상이다.
wait_healthy() {
  local restarts
  responds "$1" "$health_tries" || return 1
  restarts=$(docker inspect -f '{{.RestartCount}}' "$CONTAINER") || return 1
  if [ "$restarts" != 0 ]; then
    echo "컨테이너가 ${restarts}번 재시작했습니다."
    return 1
  fi
}

start_current() { compose "$active_file" current up -d --no-build --force-recreate; }

recovery_to_previous() {
  docker tag "$IMAGE:recovery" "$IMAGE:previous"
  mv -f "$recovery_file" "$previous_file"
  docker image rm "$IMAGE:recovery" >/dev/null
}

save_recovery_point() {
  local container image= leftover=
  container=$(docker ps -aq --filter "name=^/?$CONTAINER\$")
  if [ -n "$container" ]; then
    image=$(image_id "$(docker inspect -f '{{.Image}}' "$container")")
    [ -n "$image" ] || fail "돌고 있는 버전의 이미지를 찾을 수 없어 되돌릴 준비를 할 수 없습니다."
  fi
  if [ -f "$recovery_file" ]; then leftover=$(image_id "$IMAGE:recovery"); fi

  # 지난 교체가 강제 종료나 재부팅으로 끊겼다. 그 뒤 얼마나 지났는지, 암호화를 했는지 알 수 없으므로 확인하고 쓴다.
  if [ -n "$leftover" ] && [ "$leftover" != "$image" ]; then
    echo "지난 교체가 중간에 끊겨 복구 지점이 남아 있습니다."
    if [ -n "$image" ] && responds any 3; then
      echo "지금 버전이 응답하므로 지금 버전을 새 복구 지점으로 씁니다."
      recovery_to_previous
    elif reads_current_data "$IMAGE:recovery"; then
      echo "그때 저장한 복구 지점을 그대로 씁니다."
      can_recover=yes
      return
    else
      echo "주의: 복구 지점의 버전이 지금 DB를 읽을 수 있는지 알 수 없어 자동 복구를 하지 않습니다."
      recovery_to_previous
      return
    fi
  fi

  if [ -z "$container" ]; then
    echo "주의: 지금 돌고 있는 버전이 없어 자동 복구를 할 수 없습니다."
    return
  fi
  [ -f "$active_file" ] || fail "$active_file 이 없어 되돌릴 준비를 할 수 없습니다."
  docker tag "$image" "$IMAGE:recovery"
  install_file "$active_file" "$recovery_file"
  can_recover=yes
}

# replace_with <compose 파일> <기대하는 응답>: candidate 이미지로 교체한다.
replace_with() {
  save_recovery_point
  replacing=yes
  docker tag "$IMAGE:candidate" "$IMAGE:current"
  install_file "$1" "$active_file"
  start_current
  wait_healthy "$2"
  replacing=no
}

# 이 앱이 만든 이미지 중 태그가 떨어진 것만 지운다. 돌고 있거나 태그가 있는 것, 다른 앱의 것은 남는다.
prune_images() { docker image prune -f --filter "label=ats.app=$IMAGE" >/dev/null; }

# 실패한 배포가 만든 소스 폴더와 이미지를 지운다. 돌고 있는 버전과 previous는 다른 태그가 있어 남는다.
discard_candidate() {
  if [ -n "$(image_id "$IMAGE:candidate")" ]; then docker image rm "$IMAGE:candidate" >/dev/null; fi
  prune_images
  rm -f "$releases/.rollback.yml"
  if [ -n "$release" ]; then rm -rf "$release"; fi
}

# 교체를 시작한 뒤 어떤 이유로든 끝나면(기동 실패, 연결 끊김) 복구 지점으로 돌아간다.
on_exit() {
  local status=$?
  exec 1>&3 2>&4
  if [ "$locked" = no ] || [ "$status" = 0 ]; then exit "$status"; fi
  trap '' HUP INT TERM PIPE
  set +e
  if [ "$replacing" = no ]; then
    discard_candidate
    exit "$status"
  fi
  { echo "--- 정상으로 뜨지 않은 버전의 앱 로그"; docker logs --tail 300 "$CONTAINER"; } >>"$log" 2>&1
  echo "새 버전이 정상으로 뜨지 않았습니다. 앱 로그는 서버의 $log 에 있습니다."
  if [ "$can_recover" != yes ]; then
    echo "자동으로 되돌릴 버전이 없습니다. 서버에서 직접 확인하세요. 남아 있는 이전 버전으로 되돌리기: bash $here/deploy.sh rollback"
    exit 1
  fi
  echo "이전 버전으로 복구합니다."
  if docker tag "$IMAGE:recovery" "$IMAGE:current" && install_file "$recovery_file" "$active_file" &&
    start_current && wait_healthy any; then
    rm -f "$recovery_file"
    docker image rm "$IMAGE:recovery" >/dev/null
    discard_candidate
    echo "복구 완료: 이전 버전이 돌고 있습니다. 이번 배포는 실패입니다."
  else
    echo "자동 복구도 실패했습니다. 서버에서 바로 확인하세요: docker logs $CONTAINER"
  fi
  exit 1
}

# 교체가 끝난 뒤: 직전 버전을 previous로 남기고 더 오래된 것은 지운다.
finish() {
  local oldest current saved dir
  oldest=$(image_id "$IMAGE:previous")
  current=$(image_id "$IMAGE:current")
  saved=$(image_id "$IMAGE:recovery")
  if [ "$can_recover" = yes ]; then
    if [ "$saved" = "$current" ] && [ -f "$previous_file" ]; then
      rm -f "$recovery_file" # 같은 버전을 다시 배포했다. 되돌릴 버전은 그대로 둔다.
      docker image rm "$IMAGE:recovery" >/dev/null
    else
      recovery_to_previous
      if [ -n "$oldest" ] && [ "$oldest" != "$current" ] && [ "$oldest" != "$saved" ] && [ -n "$(image_id "$oldest")" ]; then
        docker image rm "$oldest" >/dev/null || echo "오래된 이미지를 지우지 못했습니다. (배포에는 영향 없음)"
      fi
    fi
  fi
  docker image rm "$IMAGE:candidate" >/dev/null
  prune_images
  rm -f "$releases/.rollback.yml"
  if [ "$here" != "$home/deploy" ]; then
    install_file "$here/app.sh" "$home/deploy/app.sh"
    install_file "$here/deploy.sh" "$home/deploy/deploy.sh"
  fi
  if [ -n "$release" ]; then
    for dir in "$releases"/*/; do
      if [ "$dir" != "$release/" ]; then rm -rf "$dir"; fi
    done
  fi
}

# 잠금은 이 프로세스와 여기서 실행한 명령이 모두 끝나면(강제 종료 포함) 저절로 풀린다. 사람이 하는 rollback과 배포도 겹치지 않는다.
take_lock() {
  mkdir -p "$releases" "$home/deploy"
  exec 9>"$releases/.lock"
  flock -w "${ATS_LOCK_WAIT:-10}" 9 || fail "다른 배포나 되돌리기가 진행 중입니다. 끝난 뒤 다시 실행하세요."
  locked=yes
}

open_log() {
  local old
  mkdir -p "$home/deploy/logs"
  chmod 700 "$home/deploy/logs"
  log=$home/deploy/logs/$(date +%Y%m%d-%H%M%S)-$1-$$.log
  (umask 077 && : >"$log")
  # 최근 20개만 남긴다. 이름이 시각이라 이름순이 시간순이다.
  for old in $(cd "$home/deploy/logs" && ls | grep -E '^[0-9]{8}-[0-9]{6}-(deploy|rollback)-[0-9]+\.log$' | sort -r | tail -n +21); do
    rm -f "$home/deploy/logs/$old"
  done
}

prepare() {
  local file command
  for command in docker curl flock awk; do command -v "$command" >/dev/null || fail "서버에 $command 명령이 필요합니다."; done
  take_lock
  open_log "$1"
  for file in "${REQUIRED_FILES[@]}"; do
    [ -f "$home/$file" ] || fail "서버에 $home/$file 파일이 없습니다."
  done
  check_env_file
}

trap on_exit EXIT
trap 'exit 1' HUP INT TERM PIPE

case "${1:-}" in
deploy)
  release=$(cd "$here/.." && pwd -P)
  if [ "$(dirname "$release")" != "$releases" ]; then
    release=
    fail "$releases/<커밋> 폴더 안에서 실행해야 합니다."
  fi
  prepare deploy
  # 여기부터 replace_with 전까지는 돌고 있는 버전을 건드리지 않는다.
  check_compose "$release/docker-compose.yml"
  build_candidate
  check_config || fail "새 이미지의 설정 검사를 통과하지 못했습니다."
  replace_with "$release/docker-compose.yml" "$HEALTH_CODE"
  finish
  echo "배포 완료. 되돌리기: bash $home/deploy/deploy.sh rollback"
  ;;
rollback)
  prepare rollback
  [ -f "$previous_file" ] && [ -n "$(image_id "$IMAGE:previous")" ] || fail "되돌릴 이전 버전이 없습니다."
  if ! reads_current_data "$IMAGE:previous"; then
    echo "$UNREADABLE_HELP"
    exit 1
  fi
  check_compose "$previous_file"
  docker tag "$IMAGE:previous" "$IMAGE:candidate"
  install_file "$previous_file" "$releases/.rollback.yml"
  replace_with "$releases/.rollback.yml" any
  finish
  echo "되돌리기 완료. 한 번 더 실행하면 방금 버전으로 돌아갑니다."
  ;;
*)
  echo "사용법: deploy.sh deploy | rollback" >&2
  exit 2
  ;;
esac
