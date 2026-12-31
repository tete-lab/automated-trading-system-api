#!/usr/bin/env bash
# deploy.sh를 임시 폴더에서 실제로 실행한다. docker와 curl은 가짜로 바꾸고(compose 설정 해석만 진짜 docker compose),
# 호출 순서와 서버 폴더의 결과를 확인한다. 실행: bash deploy/test.sh
set -euo pipefail

src=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)
source "$src/deploy/app.sh"
REAL_DOCKER=$(command -v docker) || { echo "docker compose 명령이 필요합니다."; exit 1; }
export REAL_DOCKER SERVICE CONTAINER IMAGE HEALTH_CODE
root=$(cd "$(mktemp -d)" && pwd -P) # 임시 폴더는 운영체제가 정리한다
mkdir "$root/bin"
export PATH="$root/bin:$PATH"

cat >"$root/bin/docker" <<'FAKE'
#!/usr/bin/env bash
# 상태: tags/<이미지:태그> = 이미지 번호, images/<번호> = 그 이미지의 동작, container = 돌고 있는 이미지 번호, using = 쓰인 compose 파일
set -euo pipefail
cd "$STATE"
echo "$*" >>calls
resolve() { if [ -f "images/$1" ]; then echo "$1"; else cat "tags/$1" 2>/dev/null; fi; }
case "$1" in
build)
  dir=${!#}
  if [ -f "$dir/BROKEN_BUILD" ]; then echo "build failed" >&2; exit 1; fi
  id=sha-$(cat "$dir/VERSION")
  if [ -f "$dir/BEHAVIOR" ]; then cp "$dir/BEHAVIOR" "images/$id"; else echo ok >"images/$id"; fi
  if grep -q 'ats.encrypted-keys' "$dir/Dockerfile"; then touch "images/$id.label"; fi
  (cd "$dir" && find . -type f | sort) >"images/$id.files"
  echo "$id" >"tags/$3" ;;
tag) id=$(resolve "$2"); echo "$id" >"tags/$3" ;;
image)
  if [ "$2" = rm ]; then
    if [ -f "tags/$3" ]; then mv "tags/$3" removed/; else mv "images/$3" removed/; fi
  else
    id=$(resolve "${!#}") || exit 1
    case "$4" in
    *Labels*) if [ -f "images/$id.label" ]; then echo '{"ats.encrypted-keys":"v1"}'; else echo null; fi ;;
    *) echo "$id" ;;
    esac
  fi ;;
ps) if [ -f container ]; then echo cid; fi ;;
inspect)
  case "$3" in
  *RestartCount*) if [ "$(cat "images/$(cat container)")" = restarting ]; then echo 4; else echo 0; fi ;;
  *Env*) cat env ;;
  *) cat container ;;
  esac ;;
logs) cat logs ;;
compose)
  case " $* " in
  *" config "*) exec "$REAL_DOCKER" "$@" ;;
  *" run "*) if [ -f bad-config ]; then echo "설정이 틀렸습니다" >&2; exit 1; fi ;;
  *" up "*)
    while [ "$1" != -f ]; do shift; done
    file=$2
    tag=$(sed -n 's/^ *image: //p' "$4")
    id=$(resolve "$tag")
    echo "$id" >container
    cp "$file" using
    if [ "$(cat "images/$id")" = up-fails ]; then echo "port is already allocated" >&2; exit 1; fi ;;
  *) echo "모르는 명령: $*" >&2; exit 99 ;;
  esac ;;
*) echo "모르는 명령: $*" >&2; exit 99 ;;
esac
FAKE
cat >"$root/bin/curl" <<'FAKE'
#!/usr/bin/env bash
case "$(cat "$STATE/images/$(cat "$STATE/container")")" in
ok | restarting) printf %s "$HEALTH_CODE" ;;
legacy) printf 404 ;;
hangs) touch "$STATE/hanging"; printf 000; exit 7 ;;
*) printf 000; exit 7 ;;
esac
FAKE
chmod +x "$root/bin/docker" "$root/bin/curl"

# 인증 버전이 처음 배포되기 전의 서버: 예전 소스와 compose 파일, 서버에만 있는 파일, 돌고 있는 예전 컨테이너
# new_server <이름> [만들지 않을 서버 파일]
new_server() {
  local file
  home=$root/$1/$(basename "$APP_HOME")
  export STATE=$root/$1/state ATS_DEPLOY_HOME=$home ATS_HEALTH_INTERVAL=0.02 ATS_HEALTH_TRIES=8
  mkdir -p "$home/src" "$STATE/tags" "$STATE/images" "$STATE/removed"
  printf 'services:\n  %s:\n    build: .\n    container_name: %s\n' "$SERVICE" "$CONTAINER" >"$home/docker-compose.yml"
  echo old >"$home/src/deleted-in-new-version"
  for file in "${REQUIRED_FILES[@]}"; do
    if [ "$file" = "${2:-}" ]; then continue; fi
    # .env의 필수값 이름은 docker-compose.yml에서 읽는다.
    if [ "$file" = .env ]; then sed -n 's/.*\${\([A-Z_]*\):?.*/\1=test-value/p' "$src/docker-compose.yml" >"$home/.env"
    else echo "server-only" >"$home/$file"; fi
  done
  echo keep >"$home/server-note.txt"
  echo legacy >"$STATE/images/sha-legacy"
  echo sha-legacy >"$STATE/container"
  : >"$STATE/calls"; : >"$STATE/env"; : >"$STATE/logs"
  server_files >"$STATE/before"
}
server_files() {
  (cd "$home" && find . -type f -not -name 'docker-compose*' -not -path './releases/*' -not -path './deploy/*' -exec cksum {} + | sort)
}

# upload <버전> [동작]: GitHub Actions처럼 새 폴더에 소스를 푼다.
upload() {
  local dir=$home/releases/$1
  mkdir -p "$dir"
  cp -R "$src/deploy" "$src/docker-compose.yml" "$src/Dockerfile" "$dir/"
  echo "# $1" >>"$dir/docker-compose.yml"
  echo "$1" >"$dir/VERSION"
  if [ -n "${2:-}" ]; then echo "$2" >"$dir/BEHAVIOR"; fi
}
deploy() { bash "$home/releases/$1/deploy/deploy.sh" deploy >"$STATE/out" 2>&1; }
rollback() { bash "$home/deploy/deploy.sh" rollback >"$STATE/out" 2>&1; }

die() { echo "  실패: $*"; echo "--- 출력"; cat "$STATE/out"; echo "--- docker 호출"; cat "$STATE/calls"; exit 1; }
running() { [ "$(cat "$STATE/container")" = "sha-$1" ] || die "$1 이 돌고 있어야 하는데 $(cat "$STATE/container")"; }
must_fail() { if "$@"; then die "$* 가 실패해야 합니다"; fi; }
says() { grep -q -- "$1" "$STATE/out" || die "출력에 '$1' 이 없습니다"; }
untouched() { running legacy; if grep -qE ' up | down| stop|^tag .*:current' "$STATE/calls"; then die "돌고 있는 버전을 건드렸습니다"; fi; }
server_files_kept() { server_files | diff "$STATE/before" - >/dev/null || die "서버에만 있는 파일이 바뀌었습니다"; }
previous_is() { [ "$(cat "$STATE/tags/$IMAGE:previous")" = "sha-$1" ] || die "previous가 $1 이 아닙니다"; }
no_leftovers() {
  if [ -f "$home/docker-compose.recovery.yml" ] || [ -f "$STATE/tags/$IMAGE:recovery" ]; then die "복구 지점이 남아 있습니다"; fi
}
# start_hanging <버전>: 기동 확인을 기다리는 중인 배포를 만든다. 번호는 $pid
start_hanging() {
  ATS_HEALTH_TRIES=1000 bash "$home/releases/$1/deploy/deploy.sh" deploy >"$STATE/out" 2>&1 &
  pid=$!
  for _ in $(seq 1 500); do if [ -f "$STATE/hanging" ]; then return; fi; sleep 0.02; done
  die "교체 단계까지 가지 못했습니다"
}
check() { echo "- $1"; }

check "예전 파일이 있는 서버에 첫 배포: 새 소스만으로 빌드하고 서버 파일은 그대로"
new_server first; upload v1; deploy v1 || die "배포 실패"
running v1; server_files_kept; no_leftovers
if grep -q deleted-in-new-version "$STATE/images/sha-v1.files"; then die "예전 파일이 섞였습니다"; fi
if grep -qE ' down| stop' "$STATE/calls"; then die "서비스를 먼저 내렸습니다"; fi
order=$(sed -nE 's/^(build) .*/\1/p; s/^compose .* (config|run|up) .*/\1/p' "$STATE/calls" | tr '\n' ' ')
[ "$order" = "config build run up " ] || die "순서가 다릅니다: $order"
cmp -s "$home/docker-compose.yml" "$home/releases/v1/docker-compose.yml" || die "compose 파일이 새 버전이 아닙니다"

check "첫 배포를 되돌리면 예전 이미지와 예전 compose 파일로 돌아간다"
if [ "$IMAGE" = ats-backend ]; then
  must_fail rollback; says "decrypt"; running v1
  echo ATS_DATA_MIGRATION=decrypt >"$STATE/env"
  must_fail rollback; running v1
  echo "API 키 2건을 평문으로 되돌렸습니다." >"$STATE/logs"
fi
rollback || die "되돌리기 실패"
running legacy; server_files_kept; no_leftovers
grep -q 'build: .' "$STATE/using" || die "예전 compose 파일을 쓰지 않았습니다"
check "한 번 더 실행하면 새 버전으로 돌아온다"
rollback || die "다시 올리기 실패"; running v1; previous_is legacy

check "기동에 실패하면 자동 복구하고, 되돌릴 버전은 그대로 둔다"
for behavior in crash restarting up-fails; do
  upload "bad-$behavior" "$behavior"; must_fail deploy "bad-$behavior"
  says "복구 완료"; running v1; server_files_kept; no_leftovers; previous_is legacy
  grep -q '# v1' "$home/docker-compose.yml" || die "compose 파일이 복구되지 않았습니다"
done
check "다음 정상 배포: 직전 버전이 previous가 되고, 오래된 폴더와 이미지는 정리된다"
upload v2; deploy v2 || die "배포 실패"; running v2; previous_is v1
[ "$(ls "$home/releases")" = v2 ] || die "releases에 v2만 남아야 합니다"
[ ! -f "$STATE/images/sha-legacy" ] || die "오래된 이미지가 남아 있습니다"
check "같은 버전을 다시 배포해도 되돌릴 버전은 그대로"
deploy v2 || die "배포 실패"; no_leftovers; previous_is v1
rollback || die "되돌리기 실패"; running v1

check "첫 배포가 기동에 실패해도 예전 버전으로 복구된다"
new_server first-bad; upload v1 crash; must_fail deploy v1
says "복구 완료"; running legacy; server_files_kept; no_leftovers
grep -q 'build: .' "$home/docker-compose.yml" || die "예전 compose 파일이 복구되지 않았습니다"

check "교체 전 문제(필수값, 파일, 설정 형식, 빌드)는 돌고 있는 버전을 건드리지 않는다"
new_server env; upload v1; name=$(sed -n '1s/=.*//p' "$home/.env"); sed -i.bak 1d "$home/.env"; must_fail deploy v1; says "$name"; untouched
for file in "${REQUIRED_FILES[@]}"; do new_server "no$file" "$file"; upload v1; must_fail deploy v1; says "$file"; untouched; done
new_server bad-config; upload v1; touch "$STATE/bad-config"; must_fail deploy v1; says "설정이 틀렸습니다"; untouched
new_server bad-build; upload v1; touch "$home/releases/v1/BROKEN_BUILD"; must_fail deploy v1; says "build failed"; untouched

check "교체 중에 연결이 끊겨도 복구한다"
for signal in TERM HUP PIPE; do
  new_server "signal-$signal"; upload v1 hangs; start_hanging v1
  kill -s "$signal" "$pid"; must_fail wait "$pid"
  says "복구 완료"; running legacy; no_leftovers
done

check "강제 종료로 복구도 못 했으면, 다음 배포가 저장된 복구 지점을 쓴다"
new_server killed; upload v1 hangs; start_hanging v1
kill -9 "$pid"; wait "$pid" 2>/dev/null || true
running v1; upload v2 crash; must_fail deploy v2; says "복구 완료"; running legacy; no_leftovers

echo "모두 통과"
