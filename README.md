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

# 🚚 처음 배포하는 순서 (인증·암호화 버전)
`main`에 푸시하면 바로 운영에 배포됩니다. 1~2번을 먼저 끝낸 뒤 머지하세요.

1. 서버의 `/home/ubuntu/automated-trading-system-api/.env`에 필수값과 첫 관리자 값을 넣습니다.
   `ATS_DATA_MIGRATION`은 `none`으로 둡니다.
2. DB를 백업하고 `db/001_widen_account_keys.sql`을 실행합니다. 이전 버전 서버에도 영향이 없습니다.
3. `main`에 머지하고 로그인, 수집, 메일을 확인합니다. 예전 평문 데이터도 그대로 읽습니다.
4. 확인이 끝나면 `.env`를 `ATS_DATA_MIGRATION=encrypt`로 바꾸고 `docker compose up -d`를 실행합니다.
   로그에서 "평문 정리 완료"를 확인한 뒤 다시 `none`으로 돌려놓습니다.

되돌리기: 이전 버전은 암호화된 값을 읽지 못합니다. 4번을 했거나 새 버전에서 키를 저장했다면,
먼저 `ATS_DATA_MIGRATION=decrypt`로 한 번 실행해 로그를 확인한 다음 이전 커밋을 배포합니다.
이전 버전에는 인증이 없으므로 8002 포트를 외부에서 막은 상태로만 되돌립니다.

# 📚 API Documentation
서버 실행 후 아래 주소에서 API 명세를 확인할 수 있습니다.

- Swagger UI: http://localhost:8080/swagger-ui/index.html (로컬 프로필에서만 열립니다)


---
Developed by Tetelab (updated 2026.01.13 )

