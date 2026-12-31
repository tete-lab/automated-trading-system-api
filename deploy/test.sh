#!/usr/bin/env bash
# deploy.sh를 임시 폴더에서 실제로 실행한다. docker와 curl은 가짜로 바꾸고(compose 설정 해석만 진짜 docker compose),
# 호출 순서, 서버 폴더의 결과, 화면에 찍힌 내용을 확인한다.
# 실행: bash deploy/test.sh [검사 이름]   이름을 주지 않으면 모두 동시에 실행한다.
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
# 비밀값이 섞일 수 있는 출력에는 모두 FAKESECRET을 넣는다.
set -euo pipefail
cd "$STATE"
if [ "$*" = "build --help" ]; then # buildx가 없는 예전 docker에는 --provenance가 없다
  if [ ! -f old-builder ]; then echo "      --provenance string   Shorthand"; fi
  exit
fi
echo "$*" >>calls
resolve() { if [ -f "images/$1" ]; then echo "$1"; else cat "tags/$1" 2>/dev/null; fi; }
tagged() { grep -qx "$1" tags/* 2>/dev/null; }
case "$1" in
build)
  dir=${!#}
  provenance=on
  case " $* " in *" --provenance=false "*) provenance=off ;; esac
  if [ -f old-builder ]; then
    if [ "$provenance" = off ]; then echo "unknown flag: --provenance" >&2; exit 125; fi
    provenance=off
  fi
  while [ "$1" != -t ]; do shift; done
  if [ -f "$dir/BROKEN_BUILD" ]; then echo "build failed" >&2; exit 1; fi
  id=sha-$(cat "$dir/VERSION")
  # 신형 이미지 저장소에서는 빌드 증명이 붙으면 같은 소스도 빌드할 때마다 번호가 바뀐다.
  if [ "$provenance" = on ] && [ -f "images/$id" ]; then id=$id-rebuilt-$(wc -l <calls | tr -d ' '); fi
  if [ -f "$dir/BEHAVIOR" ]; then cp "$dir/BEHAVIOR" "images/$id"; else echo ok >"images/$id"; fi
  if grep -q 'ats.encrypted-keys' "$dir/Dockerfile"; then touch "images/$id.label"; fi
  (cd "$dir" && find . -type f | sort) >"images/$id.files"
  echo "$id" >"tags/$2" ;;
tag) id=$(resolve "$2"); echo "$id" >"tags/$3" ;;
image)
  case "$2" in
  prune) ;;
  rm)
    if [ -f "tags/$3" ]; then id=$(cat "tags/$3"); mv "tags/$3" removed/; else id=$3; fi
    if ! tagged "$id" && [ "$(cat container)" != "$id" ]; then mv "images/$id" removed/; fi ;;
  *)
    id=$(resolve "${!#}") || exit 1
    case "$4" in
    *Labels*) if [ -f "images/$id.label" ]; then echo '{"ats.encrypted-keys":"v1"}'; else echo null; fi ;;
    *) echo "$id" ;;
    esac ;;
  esac ;;
ps) if [ -f container ]; then echo cid; fi ;;
inspect)
  case "$3" in
  *RestartCount*) if [ "$(cat "images/$(cat container)")" = restarting ]; then echo 4; else echo 0; fi ;;
  *Env*) echo "JWT_SECRET=FAKESECRET"; cat env ;;
  *) cat container ;;
  esac ;;
logs) echo "FAKESECRET 앱 로그"; cat logs ;;
compose)
  case " $* " in
  *" config "*) exec "$REAL_DOCKER" "$@" ;;
  *" run "*) if [ -f bad-config ]; then echo "Caused by: line 3: password: \"FAKESECRET" >&2; exit 1; fi ;;
  *" up "*)
    echo "FAKESECRET compose 경고" >&2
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
# macOS에는 flock이 없어 같은 잠금을 perl로 건다. 서버와 Actions(리눅스)에서는 진짜 flock을 쓴다.
if ! command -v flock >/dev/null; then
  printf '#!/bin/sh\nexec perl -e '\''open(my $f, ">&=", $ARGV[2]) or die; for (0 .. $ARGV[1] * 20) { exit 0 if flock($f, 6); select(undef, undef, undef, 0.05) } exit 1'\'' -- "$@"\n' >"$root/bin/flock"
fi
chmod +x "$root/bin/"*

# 인증 버전이 처음 배포되기 전의 서버: 예전 소스와 compose 파일, 서버에만 있는 파일, 돌고 있는 예전 컨테이너
# new_server <이름> [만들지 않을 서버 파일]
new_server() {
  local file
  home=$root/$1/$(basename "$APP_HOME")
  export STATE=$root/$1/state ATS_DEPLOY_HOME=$home ATS_HEALTH_INTERVAL=0.02 ATS_HEALTH_TRIES=8 ATS_LOCK_WAIT=1
  mkdir -p "$home/src" "$STATE/tags" "$STATE/images" "$STATE/removed"
  printf 'services:\n  %s:\n    build: .\n    container_name: %s\n' "$SERVICE" "$CONTAINER" >"$home/docker-compose.yml"
  echo old >"$home/src/deleted-in-new-version"
  for file in "${REQUIRED_FILES[@]}"; do
    if [ "$file" = "${2:-}" ]; then continue; fi
    # .env의 필수값 이름은 docker-compose.yml에서 읽는다.
    if [ "$file" = .env ]; then sed -n 's/.*\${\([A-Z_]*\):?.*/\1=FAKESECRET/p' "$src/docker-compose.yml" >"$home/.env"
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
deploy() { local s=0; bash "$home/releases/$1/deploy/deploy.sh" deploy >"$STATE/out" 2>&1 || s=$?; no_secret; return "$s"; }
rollback() { local s=0; bash "$home/deploy/deploy.sh" rollback >"$STATE/out" 2>&1 || s=$?; no_secret; return "$s"; }

die() { echo "  실패: $*"; echo "--- 출력"; cat "$STATE/out"; echo "--- docker 호출"; tail -15 "$STATE/calls"; exit 1; }
# 화면(공개 로그)에는 비밀값이 없고, 서버의 기록 파일은 본인만 읽을 수 있어야 한다.
no_secret() {
  if grep -q FAKESECRET "$STATE/out"; then die "공개 로그에 비밀값이 찍혔습니다"; fi
  if [ -d "$home/deploy/logs" ]; then
    [ -z "$(find "$home/deploy/logs" -type f -not -perm 600)" ] || die "기록 파일의 권한이 600이 아닙니다"
    [ -n "$(find "$home/deploy/logs" -maxdepth 0 -perm 700)" ] || die "기록 폴더의 권한이 700이 아닙니다"
  fi
}
running() { [ "$(cat "$STATE/container")" = "sha-$1" ] || die "$1 이 돌고 있어야 하는데 $(cat "$STATE/container")"; }
must_fail() { if "$@"; then die "$* 가 실패해야 합니다"; fi; }
says() { grep -q -- "$1" "$STATE/out" || die "출력에 '$1' 이 없습니다"; }
logged() { grep -rq -- "$1" "$home/deploy/logs" || die "서버 기록에 '$1' 이 없습니다"; }
untouched() { running legacy; if grep -qE ' up | down| stop|^tag .*:current' "$STATE/calls"; then die "돌고 있는 버전을 건드렸습니다"; fi; }
server_files_kept() { server_files | diff "$STATE/before" - >/dev/null || die "서버에만 있는 파일이 바뀌었습니다"; }
previous_is() { [ "$(cat "$STATE/tags/$IMAGE:previous")" = "sha-$1" ] || die "previous가 $1 이 아닙니다"; }
no_leftovers() {
  if [ -f "$home/docker-compose.recovery.yml" ] || [ -f "$STATE/tags/$IMAGE:recovery" ]; then die "복구 지점이 남아 있습니다"; fi
}
# 실패한 배포가 만든 것은 남지 않는다.
discarded() {
  if [ -d "$home/releases/$1" ] || [ -f "$STATE/images/sha-$1" ] || [ -f "$STATE/tags/$IMAGE:candidate" ]; then die "실패한 배포 $1 의 폴더나 이미지가 남았습니다"; fi
}
# start_hanging <버전>: 기동 확인을 기다리는 중인 배포를 만든다. 번호는 $pid
start_hanging() {
  ATS_HEALTH_TRIES=1000 bash "$home/releases/$1/deploy/deploy.sh" deploy >"$STATE/out" 2>&1 &
  pid=$!
  for _ in $(seq 1 500); do if [ -f "$STATE/hanging" ]; then return; fi; sleep 0.02; done
  die "교체 단계까지 가지 못했습니다"
}
stop_hard() { kill -9 "$pid"; wait "$pid" 2>/dev/null || true; }
check() { echo "- $1"; }

test_cycle() {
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

  check "기동에 실패하면 자동 복구하고, 되돌릴 버전은 그대로 두고, 실패한 것만 치운다"
  for behavior in crash restarting up-fails; do
    upload "bad-$behavior" "$behavior"; must_fail deploy "bad-$behavior"
    says "복구 완료"; running v1; server_files_kept; no_leftovers; previous_is legacy; discarded "bad-$behavior"
    logged "앱 로그"
    [ -f "$STATE/images/sha-legacy" ] && [ -f "$STATE/images/sha-v1" ] && [ -d "$home/releases/v1" ] || die "남겨야 할 버전을 지웠습니다"
    grep -q '# v1' "$home/docker-compose.yml" || die "compose 파일이 복구되지 않았습니다"
  done
  check "다음 정상 배포: 직전 버전이 previous가 되고, 오래된 폴더와 이미지는 정리된다"
  upload v2; deploy v2 || die "배포 실패"; running v2; previous_is v1
  [ "$(ls "$home/releases")" = v2 ] || die "releases에 v2만 남아야 합니다"
  [ ! -f "$STATE/images/sha-legacy" ] || die "오래된 이미지가 남아 있습니다"
  check "같은 버전을 다시 배포해도 되돌릴 버전은 그대로"
  deploy v2 || die "배포 실패"; no_leftovers; previous_is v1
  rollback || die "되돌리기 실패"; running v1
}

test_old_builder() {
  check "--provenance를 모르는 예전 docker에서도 배포되고, 같은 버전을 다시 배포해도 되돌릴 버전은 그대로"
  new_server old-builder; touch "$STATE/old-builder"
  upload v1; deploy v1 || die "배포 실패"; upload v2; deploy v2 || die "배포 실패"; running v2; previous_is v1
  deploy v2 || die "배포 실패"; running v2; no_leftovers; previous_is v1
}

test_first_bad() {
  check "첫 배포가 기동에 실패해도 예전 버전으로 복구된다"
  new_server first-bad; upload v1 crash; must_fail deploy v1
  says "복구 완료"; running legacy; server_files_kept; no_leftovers; discarded v1
  grep -q 'build: .' "$home/docker-compose.yml" || die "예전 compose 파일이 복구되지 않았습니다"
}

test_preflight() {
  check "교체 전 문제(필수값, 파일, 설정 형식, 빌드)는 돌고 있는 버전을 건드리지 않는다"
  new_server env; upload v1; name=$(sed -n '1s/=.*//p' "$home/.env"); sed -i.bak 1d "$home/.env"; must_fail deploy v1; says "$name"; untouched; discarded v1
  for file in "${REQUIRED_FILES[@]}"; do new_server "no$file" "$file"; upload v1; must_fail deploy v1; says "$file"; untouched; discarded v1; done
  new_server bad-build; upload v1; touch "$home/releases/v1/BROKEN_BUILD"; must_fail deploy v1; says "build failed"; untouched; discarded v1
}

# bad_env <이름> <.env에 넣을 줄>: 배포가 교체 전에 멈추고, 줄 번호만 알려줘야 한다.
bad_env() {
  local line
  new_server "$1"; upload v1; printf '%s\n' "$2" >>"$home/.env"
  line=$(wc -l <"$home/.env" | tr -d ' ')
  must_fail deploy v1; says ".env의 ${line}번째 줄"; untouched; discarded v1
}
test_secret_dollar() {
  check "비밀값 1: 따옴표 없는 \$는 값이 잘리므로 배포하지 않고, 글자를 로그에 찍지 않는다"
  bad_env dollar 'EXTRA=abc$FAKESECRET'
  bad_env dollar-double 'EXTRA="abc$FAKESECRET"'
  bad_env dollar-known 'EXTRA=abc$HOME' # 이미 있는 변수라 compose는 경고도 하지 않는다
  bad_env hash 'EXTRA=abc #FAKESECRET'
  new_server env-ok; upload v1
  printf '%s\n' '# 설명 $x' '' "A='a\$b #c'" 'B="a #b"  # 설명' 'C=a#b' "export D='x'" 'E=' >>"$home/.env"
  printf '%s\n' "F='a\\b\\nc'" 'G=a\b' >>"$home/.env"
  deploy v1 || die "올바른 .env를 거절했습니다"
}
test_secret_backslash() {
  check "비밀값 5: 큰따옴표 안의 역슬래시는 값이 바뀔 수 있으므로 배포하지 않고, 그 줄을 로그에 찍지 않는다"
  bad_env backslash 'EXTRA="abc\nFAKESECRET"'
  says '역슬래시'
  bad_env backslash-double 'EXTRA="abc\\FAKESECRET"'
  bad_env backslash-quote 'EXTRA="abc\"FAKESECRET"'
  bad_env backslash-end 'EXTRA="FAKESECRET\\"'
}
test_secret_quote() {
  check "비밀값 2: 닫는 따옴표가 없으면 교체 전에 멈추고, 그 줄을 로그에 찍지 않는다"
  bad_env unclosed-double 'EXTRA="FAKESECRET'
  bad_env unclosed-single "EXTRA='FAKESECRET"
  bad_env no-name 'FAKESECRET 이어진 줄'
}
test_secret_config() {
  check "비밀값 3: 설정 파일 문법 오류는 서버의 기록에만 남는다"
  new_server bad-config; upload v1; touch "$STATE/bad-config"; must_fail deploy v1
  says "설정 검사를 통과하지 못했습니다"; logged 'password: "FAKESECRET'; untouched; discarded v1
}
test_secret_compose() {
  check "비밀값 4: compose 파일이 없는 변수를 가리켜도 배포하지 않는다"
  new_server compose-warning; upload v1; echo 'x-extra: "$FAKESECRET"' >>"$home/releases/v1/docker-compose.yml"
  must_fail deploy v1; says "값이 잘립니다"; untouched
  check "되돌리기도 .env를 먼저 확인한다"
  new_server rollback-env; upload v1; deploy v1 || die "배포 실패"; upload v2; deploy v2 || die "배포 실패"
  echo 'EXTRA="FAKESECRET' >>"$home/.env"; must_fail rollback; running v2; previous_is v1
}

test_signal() {
  check "교체 중에 연결이 끊겨도 복구한다 ($1)"
  new_server "signal-$1"; upload v1 hangs; start_hanging v1
  kill -s "$1" "$pid"; must_fail wait "$pid"; no_secret
  says "복구 완료"; running legacy; no_leftovers; discarded v1
}
test_signal_term() { test_signal TERM; }
test_signal_hup() { test_signal HUP; }
test_signal_pipe() { test_signal PIPE; }

test_lock() {
  check "배포와 되돌리기는 겹쳐 실행되지 않고, 거절된 쪽은 아무것도 바꾸지 않는다"
  new_server lock; upload v1; deploy v1 || die "배포 실패"; previous_is legacy
  upload v2 hangs; start_hanging v2; upload v3
  for command in "deploy v3" rollback; do
    status=0
    if [ "$command" = rollback ]; then bash "$home/deploy/deploy.sh" rollback >"$STATE/out2" 2>&1 || status=$?
    else bash "$home/releases/v3/deploy/deploy.sh" deploy >"$STATE/out2" 2>&1 || status=$?; fi
    [ "$status" != 0 ] && grep -q "진행 중입니다" "$STATE/out2" || die "$command 를 막지 못했습니다: $(cat "$STATE/out2")"
    running v2; [ -f "$STATE/tags/$IMAGE:recovery" ] && [ -f "$home/docker-compose.recovery.yml" ] || die "진행 중인 배포의 복구 지점이 사라졌습니다"
  done
  kill "$pid"; must_fail wait "$pid"; says "복구 완료"; running v1; previous_is legacy
  check "앞의 배포가 끝나면 잠금이 풀린다 (강제 종료 포함)"
  deploy v3 || die "배포 실패"; running v3
}

test_leftover() {
  check "강제 종료로 남은 복구 지점: 지금 DB를 읽을 수 있는 버전이면 그대로 복구에 쓴다"
  new_server killed; upload v1; deploy v1 || die "배포 실패"
  upload v2 hangs; start_hanging v2; stop_hard; running v2
  upload v3 crash; must_fail deploy v3; says "복구 완료"; running v1; no_leftovers; previous_is legacy

  check "강제 종료 뒤 서버가 잘 돌고 있으면, 오래된 복구 지점이 아니라 지금 버전으로 복구한다"
  new_server killed-ok; upload v1 hangs; start_hanging v1; stop_hard
  echo ok >"$STATE/images/sha-v1" # 늦게라도 정상으로 떴고 그 뒤 암호화까지 했다
  upload v2 crash; must_fail deploy v2; says "복구 완료"; running v1; no_leftovers; previous_is legacy
  if [ "$IMAGE" = ats-backend ]; then must_fail rollback_from_release; says decrypt; running v1; fi

  if [ "$IMAGE" != ats-backend ]; then return; fi
  check "암호화를 읽을 수 없을지 모르는 버전으로는 자동 복구하지 않는다"
  new_server killed-old; upload v1 hangs; start_hanging v1; stop_hard
  upload v2 crash; must_fail deploy v2; says "자동 복구를 하지 않습니다"; running v2; previous_is legacy; no_leftovers
  check "암호화한 적이 없다고 사람이 확인하면 되돌린다"
  ATS_NEVER_ENCRYPTED=yes rollback_from_release || die "되돌리기 실패"; running legacy
}
rollback_from_release() {
  local s=0
  bash "$home/releases/$(ls "$home/releases" | head -1)/deploy/deploy.sh" rollback >"$STATE/out" 2>&1 || s=$?
  no_secret; return "$s"
}

if [ -n "${1:-}" ]; then "test_$1"; echo "통과"; exit; fi
names=$(declare -F | sed -n 's/^declare -f test_//p' | grep -vx signal)
for name in $names; do ("test_$name") >"$root/$name.result" 2>&1 & echo $! >"$root/$name.pid"; done
failed=0
for name in $names; do
  wait "$(cat "$root/$name.pid")" || { failed=1; echo "[실패] $name"; }
  cat "$root/$name.result"
done
[ "$failed" = 0 ] || { echo "실패한 검사가 있습니다"; exit 1; }
echo "모두 통과"
