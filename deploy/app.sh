# 이 서비스에만 해당하는 배포 설정. deploy.sh가 읽는다.
APP_HOME=/home/ubuntu/automated-trading-system-api
IMAGE=ats-backend
SERVICE=backend
CONTAINER=ats-backend
# 새 서버가 인증 없는 요청을 401로 거절하면 정상으로 본다.
HEALTH_URL=http://localhost:8002/api/v1/auth/me
HEALTH_CODE=401
REQUIRED_FILES=(.env application-prd.yml)

# 새 이미지가 운영과 같은 .env, application-prd.yml로 설정을 검사한다. DB와 외부에는 연결하지 않는다.
check_config() {
  candidate_compose run --rm --no-deps -T --entrypoint java "$SERVICE" \
    -Dloader.main=com.ats.server.global.config.ConfigCheckKt \
    -cp app.jar org.springframework.boot.loader.launch.PropertiesLauncher </dev/null
}

# 그 이미지가 지금 DB의 증권사 키를 읽을 수 있는지 확인한다. 암호화 이전 버전은 암호화된 키를 읽지 못한다.
reads_current_data() {
  local running decrypt_mode decrypted
  if supports_encryption "$1" || [ "${ATS_NEVER_ENCRYPTED:-}" = yes ]; then return 0; fi
  running=$(docker inspect -f '{{.Image}}' "$CONTAINER" 2>/dev/null) || return 1
  # 지금도 암호화 이전 버전이 돌고 있으면 DB는 평문이다.
  if ! supports_encryption "$running"; then return 0; fi
  # decrypt가 끝났는지 본다. 값은 출력하지 않고 개수만 센다.
  decrypt_mode=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$CONTAINER" | grep -cix 'ATS_DATA_MIGRATION=decrypt' || true)
  decrypted=$(docker logs "$CONTAINER" 2>&1 | grep -c '건을 평문으로 되돌렸습니다' || true)
  [ "$decrypt_mode" != 0 ] && [ "$decrypted" != 0 ]
}
supports_encryption() {
  local labels
  labels=$(docker image inspect -f '{{json .Config.Labels}}' "$1")
  case "$labels" in *'"ats.encrypted-keys"'*) return 0 ;; *) return 1 ;; esac
}
UNREADABLE_HELP="이전 버전은 암호화된 증권사 키를 읽지 못합니다. 먼저 .env의 ATS_DATA_MIGRATION을 decrypt로 바꾸고
docker compose up -d 를 실행해 로그의 '평문으로 되돌렸습니다'를 확인한 뒤 다시 실행하세요."
