# 📈 ATS Server (Stock Automated Trading System)

주식 자동매매 시스템(Automated Trading System)을 위한 백엔드 API 서버입니다.
**Kotlin**과 **Spring Boot**를 기반으로 하며, 확장성과 유지보수를 위해 **도메인형 패키지 구조(Package by Feature)**를 채택했습니다.

## 🛠 Tech Stack

![Kotlin](https://img.shields.io/badge/Kotlin-1.9.25-purple?style=flat&logo=kotlin)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-green?style=flat&logo=springboot)
![Java](https://img.shields.io/badge/Java-21%2B-red?style=flat&logo=openjdk)
![MySQL](https://img.shields.io/badge/MySQL-8.0-blue?style=flat&logo=mysql)
![JPA](https://img.shields.io/badge/JPA-Hibernate-lightgrey?style=flat)
![Swagger](https://img.shields.io/badge/Swagger-OpenAPI-85EA2D?style=flat&logo=swagger)

## 📂 Project Structure

기능별 응집도를 높이기 위해 도메인 단위로 패키지를 분리했습니다.

```text
com.ats.server
 ├── domain               # 비즈니스 도메인 (기능별 분리)
 │    ├── sysconfig       # 시스템 전역 설정
 │    ├── member          # 회원 관리 (가입, 로그인)
 │    └── account         # 주식 계좌 및 API 키 관리
 └── global               # 전역 공통 설정
      ├── config          # Swagger, Security 등 설정
      └── entity          # BaseEntity (Auditing) 등
```

# 🚀 Key Features
- 시스템 설정 (SysConfig): 서버 전역 변수 동적 관리
- 회원 (Member): 사용자 관리 및 인증 기반 마련
- 계좌 (Account): 증권사 API 연동을 위한 계좌 및 Key 관리
- API 문서화: Swagger UI를 통한 실시간 API 테스트 지원

# ⚙️ Getting Started
### 1. Prerequisites
- Java JDK 21 이상 (권장 25)
- MySQL / MariaDB

### 2. Configuration
비밀값은 코드와 설정 파일에 쓰지 않고 환경변수로 넣습니다. 필요한 이름은 [.env.example](.env.example)에 있습니다.
빠진 값이 있으면 서버가 이름을 알려주고 시작을 멈춥니다.

- 로컬(`local`) 프로필은 이 컴퓨터의 DB에만 연결합니다. 원격 DB 주소가 설정되어 있으면 시작하지 않습니다.
- 로컬에서는 예약 수집과 메일 발송이 꺼져 있습니다.
- 원격 DB에서는 `ddl-auto` 설정과 상관없이 테이블 구조를 바꾸지 않습니다. 구조 변경은 `db/`의 SQL을 직접 실행합니다.

### 3. Run
```text
# DB 없이 확인 (메모리 DB, 외부 호출 없음)
ATS_ADMIN_EMAIL=admin@test.dev ATS_ADMIN_PASSWORD=<10자 이상> ./gradlew bootTestRun

# 로컬 MySQL 사용
export JWT_SECRET=$(openssl rand -hex 32) ATS_ENCRYPTION_KEY=$(openssl rand -base64 32) LOCAL_DB_PASSWORD=...
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun

# 테스트
./gradlew test
```

# 🔐 인증
- `POST /api/v1/auth/login`으로 로그인하고, 받은 토큰을 `Authorization: Bearer <토큰>`으로 보냅니다. (8시간 유효)
- 로그인 API 말고는 모두 인증이 필요합니다. 시스템 설정, 토큰, 수집 실행, 로그, 데이터 수정은 `ADMIN`만 쓸 수 있습니다.
- 첫 관리자는 `ATS_ADMIN_EMAIL`, `ATS_ADMIN_PASSWORD`를 넣고 서버를 시작하면 만들어집니다.

# 🚚 배포
`main`에 푸시하면 GitHub Actions가 바로 운영에 배포합니다. 서버에서는 `deploy/deploy.sh`가 아래 순서로 진행합니다.

1. 커밋마다 새 폴더(`releases/<커밋>`)에 소스를 풀어 이미지를 만듭니다. 예전 파일이 섞이지 않습니다.
   서버에만 있는 `.env`, `application-prd.yml`은 건드리지 않습니다.
2. `.env`의 따옴표를 확인하고, 새 이미지로 운영 설정(`.env`, `application-prd.yml`)을 검사합니다. 여기까지 실패하면 돌고 있는 서버는 그대로입니다.
3. 지금 이미지를 저장해 두고 서버를 교체합니다. 새 서버가 3분 안에 정상으로 뜨지 않으면 이전 이미지와 이전 `docker-compose.yml`로 자동 복구하고, 배포는 실패로 끝납니다.
   실패한 배포가 만든 소스 폴더와 이미지는 지우고, 돌고 있는 버전과 직전 버전은 남깁니다.

**로그**: Actions 로그는 공개되므로 정해진 문구만 나옵니다. 설정 오류의 자세한 내용과 앱 로그는 서버의
`/home/ubuntu/automated-trading-system-api/deploy/logs/`(본인만 읽기, 최근 20개)에 있습니다. 비밀값이 섞일 수 있으니 그대로 공유하지 마세요.

**동시 실행**: 배포와 되돌리기는 서버에서 한 번에 하나만 실행됩니다. 진행 중이면 나중 것은 10초쯤 기다렸다가 아무것도 바꾸지 않고 실패합니다.
배포 중에는 `docker compose up -d`를 직접 실행하지 마세요.

배포 중에는 `.env`의 `ATS_DATA_MIGRATION`이 `none`이어야 합니다. 배포와 암호화를 한 번에 하면
자동 복구된 이전 버전이 키를 읽지 못할 수 있어서, 다른 값이면 배포를 시작하지 않습니다.

평일 16:30~18:00은 수집과 메일이 도는 시간이라, 배포와 암호화처럼 서버가 재시작되는 작업을 모두 피합니다. 메일은 18:00에 시작하므로 여유를 두고 합니다.

## 처음 배포하는 순서 (인증·암호화 버전)
1~6번을 먼저 끝낸 뒤 머지하세요.

1. **Gmail 새 앱 비밀번호 만들기**: 새 비밀번호를 하나 더 만들어 아래 `.env`에 넣습니다. **기존 비밀번호는 아직 지우지 않습니다.**
   이전 버전은 코드에 있는 기존 비밀번호를 쓰므로, 지금 지우면 자동 복구나 되돌리기를 했을 때 메일이 멈춥니다.
2. **서버 `.env` 만들기**: `/home/ubuntu/automated-trading-system-api/.env`에 [.env.example](.env.example)의 필수값과 첫 관리자 값을 넣고
   `chmod 600 .env`를 실행합니다. `ATS_DATA_MIGRATION`은 `none`으로 둡니다. `ATS_ENCRYPTION_KEY`는 서버 밖에도 따로 보관합니다.
   - 값에 `$`, `#`, 역슬래시(`\`)가 있으면 작은따옴표로 감싸고, 따옴표가 닫혔는지 확인합니다. 설명은 값 뒤가 아니라 다른 줄에 적습니다.
   - `MAIL_RECIPIENTS`는 세미콜론이 아니라 쉼표로 구분합니다.
3. **옛 `application.yml` 확인**: 서버의 `/home/ubuntu/automated-trading-system-api/src/main/resources/application.yml`이 있는지 봅니다.
   예전 빌드에는 들어갔지만 새 빌드에는 들어가지 않습니다. 있으면 필요한 값(`api.*` 주소 등)을 서비스 폴더의 `application-prd.yml`로 옮깁니다.
   DB 주소나 `api.*` 주소가 빠지면 배포가 교체 전에 멈추고 이름을 서버의 기록 파일에 남깁니다.
   - **고치기 전에 백업합니다.** 서비스 폴더에서 `cp -p application-prd.yml application-prd.yml.bak && chmod 600 application-prd.yml.bak`을 실행합니다.
   - **DB 주소·계정·비밀번호는 건드리지 않습니다.** 이 파일은 새 버전과 이전 버전이 함께 쓰고, 배포 전 검사는 DB에 접속하지 않습니다.
     그래서 이 값이 틀리면 새 버전도, 자동 복구된 이전 버전도 뜨지 않습니다. 그때는 백업을 되돌려 놓고 `docker compose up -d --force-recreate`를 실행합니다.
4. **디스크 여유 확인**: 새 이미지와 이전 이미지를 함께 둡니다. `df -h`로 5GB 이상 비었는지 보고, `docker system df`로 쓰임새를 확인합니다.
   배포 스크립트는 다른 앱에 영향을 주지 않으려고 Docker 빌드 캐시는 지우지 않습니다. 많이 쌓였으면 `docker builder prune --filter until=168h`로 정리합니다.
5. **DB**: 백업한 뒤 `db/001_widen_account_keys.sql`을 파일의 설명대로 실행합니다. 이전 버전 서버에도 영향이 없습니다.
6. **모르는 회원 확인**: 예전에는 누구나 가입할 수 있었습니다. `SELECT member_id, email, name, role, created_at, last_login_at FROM member;`로
   모르는 계정과 `ADMIN`이 있는지 봅니다. 모르는 계정은 바로 지우지 말고, 연결된 `member_account`를 확인한 뒤 백업하고 지웁니다.
7. **백엔드 배포**: `main`에 머지하고 서버가 응답하는지만 확인합니다. 서버에서
   `curl -s -o /dev/null -w '%{http_code}\n' http://localhost:8002/api/v1/auth/me`가 `401`이면 정상입니다. 예전 평문 데이터도 그대로 읽습니다.
   이때부터 화면을 배포할 때까지 예전 화면에서는 데이터가 보이지 않으므로 바로 8번으로 갑니다.
8. **화면 배포**: 화면 저장소 README를 따라 이어서 배포합니다. 끝나면 아래를 확인합니다.
   - 바로: 새 화면에서 첫 관리자로 로그인하고 데이터가 보이는지
   - 평일 16:30 이후: 수집이 됐는지
   - 평일 18:00 이후: 추천 메일이 왔는지
9. **암호화**: 8번의 로그인, 수집, 메일 확인이 모두 끝나고, **5번의 `db/001`을 실행한 것이 확실할 때만** 합니다. 서버가 두 번 재시작되므로 평일 16:30~18:00을 피합니다.
   1. `.env`를 `ATS_DATA_MIGRATION=encrypt`로 바꾸고 서비스 폴더에서 `docker compose up -d`를 실행합니다.
   2. `docker logs ats-backend`에서 "평문 정리 완료"를 확인합니다.
   3. `none`으로 돌려놓고 다시 `docker compose up -d`를 실행합니다.

   **실패하면** (로그에 "평문 정리 완료"가 없고 서버가 재시작을 반복하면) 바로 `none`으로 돌리고 `docker compose up -d`를 실행합니다.
   이 단계는 자동 복구가 없어서 그대로 두면 수집이 멈춥니다. 암호화는 전부 되거나 하나도 안 되므로 데이터는 그대로입니다.
   로그의 이유(대부분 `db/001` 누락)를 해결한 뒤 다시 합니다.
10. **증권사·KRX·공공데이터 키 재발급**: 예전에는 인증 없는 API로 볼 수 있었으므로 모두 새로 발급합니다.
    한 곳씩 새 키를 관리자 설정(회원 계좌 키는 계좌 설정)에 저장하고 수집이나 조회를 확인한 다음, 기존 키를 폐기합니다.
    증권사가 재발급과 동시에 기존 키를 멈춘다면 수집 시간을 피해서 합니다. `application-prd.yml`에도 키가 있으면 함께 바꿉니다.
    이때도 3번처럼 먼저 백업하고, DB 주소·계정·비밀번호는 건드리지 않습니다.
11. **Gmail 기존 앱 비밀번호 폐기**: 새 비밀번호로 추천 메일이 온 것을 확인하고, 이전 버전으로 되돌릴 일이 없다고 판단되면 지웁니다.
    공개 저장소 기록에 남아 있는 비밀번호이므로 미루지 말고 며칠 안에 끝냅니다. 의심스러운 사용 기록이 보이면 바로 지웁니다.

# ⏪ 되돌리기
새 서버가 뜨지 않은 경우에는 자동 복구되므로 할 일이 없습니다. 배포에 성공한 뒤 문제를 발견했을 때만 직접 되돌립니다.
**이전 커밋을 `main`에 푸시해서 되돌리지 마세요.** 서버에 남겨 둔 바로 전 이미지를 다시 켭니다.

인증·암호화 버전끼리는 아래 명령 하나면 됩니다. 한 번 더 실행하면 방금 버전으로 돌아옵니다.
```text
bash /home/ubuntu/automated-trading-system-api/deploy/deploy.sh rollback
```

**인증이 없던 이전 버전으로 되돌릴 때**는 순서가 중요합니다. 이전 버전은 암호화된 키를 읽지 못합니다.
1. 이전 버전에는 인증이 없으므로 8002 포트를 외부에서 막습니다.
2. `.env`를 `ATS_DATA_MIGRATION=decrypt`로 바꾸고 서비스 폴더에서 `docker compose up -d`를 실행합니다.
   `docker logs ats-backend`에서 "평문으로 되돌렸습니다"를 확인합니다. 그 뒤로는 키를 저장하지 않습니다.
3. 위의 rollback 명령을 실행합니다. 2번을 하지 않았으면 명령이 멈춥니다.
4. 화면도 함께 되돌립니다. 이전 화면은 새 백엔드와, 새 화면은 이전 백엔드와 맞지 않습니다.
5. 다시 새 버전을 배포하기 전에 `.env`를 `none`으로 돌려놓습니다.

새 서버가 아예 켜지지 않아 2번을 할 수 없고, 암호화(9번)도 키 저장도 한 적이 없을 때만 `ATS_NEVER_ENCRYPTED=yes`를 앞에 붙여 실행합니다.
자동 복구는 새 서버가 정상으로 확인되기 전에만 일어나고 배포 중에는 암호화를 하지 않으므로 decrypt가 필요 없습니다.
지난 배포가 강제 종료나 재부팅으로 끊겨 오래된 복구 지점이 남았을 때는, 지금 서버가 응답하면 지금 버전을 복구 지점으로 씁니다.
응답하지 않고 이전 버전이 지금 DB를 읽을 수 있는지도 확인되지 않으면 자동 복구를 하지 않고 알려줍니다.

배포 스크립트 확인: `bash deploy/test.sh` (임시 폴더와 가짜 docker로 실행)

# 📚 API Documentation
서버 실행 후 아래 주소에서 API 명세를 확인할 수 있습니다.

- Swagger UI: http://localhost:8080/swagger-ui/index.html (로컬 프로필에서만 열립니다)


---
Developed by Tetelab (updated 2026.01.13 )

