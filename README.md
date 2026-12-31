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

# 자동매매 화면 확인 (메모리 DB, 가짜 키움/한투, 지어낸 종목. 로그인: demo@test.dev / correct-horse-1)
./gradlew bootTestRun -Pdemo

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
   - 값에 `$`나 `#`이 있으면 작은따옴표로 감싸고, 따옴표가 닫혔는지 확인합니다. 설명은 값 뒤가 아니라 다른 줄에 적습니다.
   - `MAIL_RECIPIENTS`는 세미콜론이 아니라 쉼표로 구분합니다.
3. **옛 `application.yml` 확인**: 서버의 `/home/ubuntu/automated-trading-system-api/src/main/resources/application.yml`이 있는지 봅니다.
   예전 빌드에는 들어갔지만 새 빌드에는 들어가지 않습니다. 있으면 필요한 값(`api.*` 주소 등)을 서비스 폴더의 `application-prd.yml`로 옮깁니다.
   DB 주소나 `api.*` 주소가 빠지면 배포가 교체 전에 멈추고 이름을 서버의 기록 파일에 남깁니다.
4. **디스크 여유 확인**: 새 이미지와 이전 이미지를 함께 둡니다. `df -h`로 5GB 이상 비었는지 보고, `docker system df`로 쓰임새를 확인합니다.
   배포 스크립트는 다른 앱에 영향을 주지 않으려고 Docker 빌드 캐시는 지우지 않습니다. 많이 쌓였으면 `docker builder prune --filter until=168h`로 정리합니다.
5. **DB**: 백업한 뒤 `db/001_widen_account_keys.sql`을 파일의 설명대로 실행합니다. 이전 버전 서버에도 영향이 없습니다.
6. **모르는 회원 확인**: 예전에는 누구나 가입할 수 있었습니다. `SELECT member_id, email, name, role, created_at, last_login_at FROM member;`로
   모르는 계정과 `ADMIN`이 있는지 봅니다. 모르는 계정은 바로 지우지 말고, 연결된 `member_account`를 확인한 뒤 백업하고 지웁니다.
7. **백엔드 배포**: `main`에 머지하고 로그인, 수집, 메일을 확인합니다. 예전 평문 데이터도 그대로 읽습니다.
   이때부터 화면을 배포할 때까지 예전 화면에서는 데이터가 보이지 않습니다.
8. **화면 배포**: 화면 저장소 README를 따라 이어서 배포합니다.
9. **암호화**: 7~8번 확인이 끝나고, **5번의 `db/001`을 실행한 것이 확실할 때만** 합니다. 서버가 두 번 재시작되므로 평일 16:30~18:00을 피합니다.
   1. `.env`를 `ATS_DATA_MIGRATION=encrypt`로 바꾸고 서비스 폴더에서 `docker compose up -d`를 실행합니다.
   2. `docker logs ats-backend`에서 "평문 정리 완료"를 확인합니다.
   3. `none`으로 돌려놓고 다시 `docker compose up -d`를 실행합니다.

   **실패하면** (로그에 "평문 정리 완료"가 없고 서버가 재시작을 반복하면) 바로 `none`으로 돌리고 `docker compose up -d`를 실행합니다.
   이 단계는 자동 복구가 없어서 그대로 두면 수집이 멈춥니다. 암호화는 전부 되거나 하나도 안 되므로 데이터는 그대로입니다.
   로그의 이유(대부분 `db/001` 누락)를 해결한 뒤 다시 합니다.
10. **증권사·KRX·공공데이터 키 재발급**: 예전에는 인증 없는 API로 볼 수 있었으므로 모두 새로 발급합니다.
    한 곳씩 새 키를 관리자 설정(회원 계좌 키는 계좌 설정)에 저장하고 수집이나 조회를 확인한 다음, 기존 키를 폐기합니다.
    증권사가 재발급과 동시에 기존 키를 멈춘다면 수집 시간을 피해서 합니다. `application-prd.yml`에도 키가 있으면 함께 바꿉니다.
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

# 🤖 자동매매 (2단계)
시세는 한투, 주문과 잔고는 키움을 씁니다. **배포해도 기본은 꺼져 있고**, 계좌마다 화면에서 모드를 켜야 주문합니다.

| 단계 | 필요한 것 |
|---|---|
| 분석과 모의 실행(기록만) | `.env`의 `ATS_AUTOTRADE_ENABLED=true`, 화면에서 "모의 실행" |
| 키움 모의투자 주문 | 위 + 모의투자용 앱 키를 넣은 "모의투자 계좌", 화면에서 "키움 모의투자" |
| 실거래 주문 | 위 + `.env`의 `ATS_LIVE_TRADING_ENABLED=true` + 실계좌 앱 키 + 화면에서 계좌번호를 입력해 확인 |

- **분석**: 평일 18:15(장 전 08:20에 한 번 더). 내 거래 종목(보유, 최근 30일 주문)과 거래대금 상위 50종목을 한투 **수정주가** 일봉으로 봅니다.
  종목 마스터에는 주식만 있어 상위 50에 ETF와 ETN은 들어가지 않습니다. 직접 산 ETF는 추이만 보고 새로 사지 않습니다.
  최근 100거래일 안에 거래량이 0인 날이 있거나 수정주가를 받지 못한 종목은 판단하지 않습니다.
- **RSI**는 단순평균 방식입니다. Wilder 방식을 쓰는 증권사 차트와 값이 다릅니다. 가격 변화가 없으면 50입니다.
- **주문**: 다음 거래일 09:05~15:15에 1분마다 확인합니다. 매수는 골든크로스나 과매도, 매도는 데드크로스나 과매수입니다. 매도는 기본적으로 자동매매가 산 수량만 합니다.
- **한도**: 1회 50만 원, 하루 매수 100만 원, 하루 10건, 종목당 50만 원, 5종목, 하루 손실 10만 원이 기본이고 설정 화면에서 바꿉니다. 하루 주문 수 한도는 매수만 막습니다.
- **하루 손실**은 어제부터 가진 것은 전일 종가와, 오늘 산 것은 산 가격과 비교하고 오늘 매매의 수수료와 세금을 뺍니다. 요율과 근거는 [.env.example](.env.example)에 있습니다.
- **직접 매도**: 키움에서 직접 판 수량은 자동매매분부터 줄입니다. 잔고가 자동매매분보다 적거나, 앱 키를 바꾸거나, 모의투자를 초기화하면 그 종목의 자동매매를 멈추고 화면에 알립니다.
  확인한 뒤 "자동매매에서 제외"를 누르면 가진 수량은 자동으로 팔지 않고 다음 신호부터 새로 거래합니다.
  모의투자 초기화와 같은 종목 재매수가 동기화 사이에 함께 일어나면 알아채지 못할 수 있으니, 초기화하기 전에 자동매매를 끄세요.
- **확인 필요**: 주문 응답을 못 받으면 다시 보내지 않고 키움 주문내역으로 맞춥니다. 맞추지 못한 주문은 화면에서 키움 주문번호에 연결하거나, 비슷한 주문이 없을 때만 "접수되지 않음"으로 처리합니다.
- **취소**는 키움 내역에서 취소가 확인될 때만 끝난 것으로 봅니다. 확인되지 않으면 장이 끝날 때까지 한도에 포함합니다.
- **다시 보내기**: 키움이 요청이 많다며(HTTP 429) 받지 않은 매도만 하루 3번까지 다시 냅니다. 매수는 다시 내지 않습니다.
- **모의 실행**은 실제 잔고가 아니라 설정한 가상 현금(기본 1,000만 원) 안에서 삽니다.
- **실거래를 켤 때** 입력한 번호, 등록한 번호, 앱 키의 실제 계좌번호가 모두 같은지 키움에서 확인합니다. 확인하지 못하면 켜지 않습니다.
- **같은 키움 계좌나 앱 키**를 여러 번 등록해도 한 곳에서만 주문합니다.
- **즉시 정지**는 새 주문만 막습니다. 이미 접수된 주문은 화면이나 키움에서 취소합니다.
- 수능일처럼 장 시간이 다른 날은 `market_day`의 `open_time`, `close_time`을 직접 넣습니다. 새해 첫 거래일은 10시에 여는 것으로 처리합니다.
- 키움 앱 키는 이 서버의 IP를 등록해야 쓸 수 있고, 실거래와 모의투자 키가 다릅니다.

## 배포와 되돌리기
1. DB를 백업하고 `db/002_autotrade.sql`을 실행한 뒤 배포합니다. 새 테이블만 만들므로 이전 버전 서버에는 영향이 없고, 중간에 끊겼으면 다시 실행하면 됩니다.
   실행하지 않고 배포하면 서버가 기동을 멈추고 배포 스크립트가 이전 버전으로 자동 복구합니다.
2. 1단계 버전으로 되돌릴 때(자동 복구 포함) DB에서 할 일은 없습니다. 이 버전의 토큰은 `broker_token`에 따로 저장하고 1단계의 `token`은 건드리지 않습니다.
   직접 되돌릴 때는 먼저 자동매매를 정지하고 키움에 미체결 주문이 없는지 확인합니다.
3. `ATS_ENCRYPTION_KEY`를 바꿨을 때는 `broker_token`을 비웁니다. 토큰은 필요할 때 다시 발급됩니다.

# 📚 API Documentation
서버 실행 후 아래 주소에서 API 명세를 확인할 수 있습니다.

- Swagger UI: http://localhost:8080/swagger-ui/index.html (로컬 프로필에서만 열립니다)


---
Developed by Tetelab (updated 2026.01.13 )

