-- 자동매매(2단계). 새 버전을 배포하기 전에 실행한다.
-- 새 테이블만 만들고 기존 테이블은 바꾸지 않으므로 이전 버전 서버는 영향을 받지 않는다.
-- 이미 있는 테이블은 건너뛰므로 중간에 끊겼으면 처음부터 다시 실행해도 된다. 서버는 기동할 때 테이블, 칸, 유일 제약이 다 있는지 검사한다.
-- 되돌리기: 002_autotrade_rollback.sql

-- 증권사 토큰(시스템용과 계좌용). 항상 암호화해 저장한다. 시스템 토큰은 account_id가 NULL이다.
-- 1단계 버전이 쓰는 token 테이블은 바꾸지 않는다. 그래서 1단계로 되돌아가도 토큰을 지울 필요가 없다.
CREATE TABLE IF NOT EXISTS broker_token (
    broker_token_id BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    token           VARCHAR(2000) NOT NULL,
    token_type      VARCHAR(200)  NOT NULL,
    expired_dt      DATETIME(6)   NULL,
    api_name        VARCHAR(50)   NULL,
    member_id       VARCHAR(50)   NULL,
    account_id      BIGINT        NULL,
    created_at      DATETIME(6)   NULL,
    updated_at      DATETIME(6)   NULL,
    INDEX idx_broker_token_account (account_id)
) DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS trade_setting (
    account_id         BIGINT         NOT NULL PRIMARY KEY,
    mode               VARCHAR(10)    NOT NULL,
    stopped            BIT(1)         NOT NULL,
    stop_count         INT            NOT NULL DEFAULT 0,
    live_confirmed_at  DATETIME(6)    NULL,
    sell_scope         VARCHAR(10)    NOT NULL,
    cross_basis        VARCHAR(10)    NOT NULL,
    short_period       INT            NOT NULL,
    long_period        INT            NOT NULL,
    rsi_period         INT            NOT NULL,
    buy_combine        VARCHAR(3)     NOT NULL,
    sell_combine       VARCHAR(3)     NOT NULL,
    sell_order_type    VARCHAR(10)    NOT NULL,
    per_order_amount   BIGINT         NOT NULL,
    daily_buy_amount   BIGINT         NOT NULL,
    daily_order_count  INT            NOT NULL,
    per_stock_amount   BIGINT         NOT NULL,
    max_positions      INT            NOT NULL,
    daily_loss_limit   BIGINT         NOT NULL,
    max_quote_age_sec  INT            NOT NULL,
    virtual_cash       BIGINT         NOT NULL,
    loss_halt_date     DATE           NULL,
    updated_at         DATETIME(6)    NOT NULL
) DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS trade_signal (
    trade_signal_id BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id      BIGINT         NOT NULL,
    base_date       DATE           NOT NULL,
    stock_code      VARCHAR(20)    NOT NULL,
    stock_name      VARCHAR(100)   NOT NULL,
    from_account    BIT(1)         NOT NULL,
    rank_no         INT            NULL,
    trade_value     DECIMAL(25, 0) NULL,
    decision        VARCHAR(10)    NOT NULL,
    reason          VARCHAR(1000)  NOT NULL,
    close_price     DECIMAL(15, 2) NULL,
    short_value     DECIMAL(15, 2) NULL,
    long_value      DECIMAL(15, 2) NULL,
    rsi             DECIMAL(10, 2) NULL,
    status          VARCHAR(10)    NOT NULL,
    status_reason   VARCHAR(500)   NULL,
    created_at      DATETIME(6)    NOT NULL,
    updated_at      DATETIME(6)    NOT NULL,
    CONSTRAINT uk_trade_signal UNIQUE (account_id, base_date, stock_code)
) DEFAULT CHARSET = utf8mb4;

-- 주문은 보내기 전에 먼저 저장한다. idempotency_key 가 같은 주문은 DB가 막는다.
CREATE TABLE IF NOT EXISTS trade_order (
    trade_order_id  BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id      BIGINT         NOT NULL,
    mode            VARCHAR(10)    NOT NULL,
    signal_id       BIGINT         NOT NULL,
    idempotency_key VARCHAR(120)   NOT NULL,
    stock_code      VARCHAR(20)    NOT NULL,
    stock_name      VARCHAR(100)   NOT NULL,
    side            VARCHAR(4)     NOT NULL,
    order_type      VARCHAR(10)    NOT NULL,
    qty             BIGINT         NOT NULL,
    price           DECIMAL(15, 2) NOT NULL,
    reason          VARCHAR(1000)  NOT NULL,
    status          VARCHAR(10)    NOT NULL,
    message         VARCHAR(500)   NULL,
    order_date      DATE           NOT NULL,
    requested_at    DATETIME(6)    NOT NULL,
    broker_order_no VARCHAR(20)    NULL,
    filled_qty      BIGINT         NOT NULL,
    filled_price    DECIMAL(15, 2) NOT NULL,
    updated_at      DATETIME(6)    NOT NULL,
    CONSTRAINT uk_trade_order_key UNIQUE (idempotency_key),
    -- 키움 주문번호는 날마다 다시 쓰고 모의투자와 실거래가 따로 매기므로 날짜와 모드까지 묶는다. 번호가 없는 주문(NULL)은 여러 개 있어도 된다.
    CONSTRAINT uk_trade_order_broker_no UNIQUE (account_id, mode, order_date, broker_order_no),
    INDEX idx_trade_order_account (account_id, mode, order_date)
) DEFAULT CHARSET = utf8mb4;

-- 자동매매 장부를 믿을 수 없어 멈춘 종목. 사용자가 확인하면 released_at 이 채워진다.
CREATE TABLE IF NOT EXISTS trade_position_stop (
    trade_position_stop_id BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id             BIGINT       NOT NULL,
    mode                   VARCHAR(10)  NOT NULL,
    stock_code             VARCHAR(20)  NOT NULL,
    stock_name             VARCHAR(100) NOT NULL,
    reason                 VARCHAR(500) NOT NULL,
    stopped_at             DATETIME(6)  NOT NULL,
    released_at            DATETIME(6)  NULL,
    INDEX idx_trade_position_stop_account (account_id, mode)
) DEFAULT CHARSET = utf8mb4;

-- 주문 시도, 거부 이유, 설정 변경 기록. 같은 날 같은 거부가 반복되면 횟수만 올린다.
CREATE TABLE IF NOT EXISTS trade_log (
    trade_log_id BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id   BIGINT       NOT NULL,
    mode         VARCHAR(10)  NOT NULL,
    log_date     DATE         NOT NULL,
    signal_id    BIGINT       NULL,
    stock_code   VARCHAR(20)  NULL,
    side         VARCHAR(4)   NULL,
    code         VARCHAR(30)  NOT NULL,
    message      VARCHAR(500) NOT NULL,
    repeat_count INT          NOT NULL,
    first_at     DATETIME(6)  NOT NULL,
    last_at      DATETIME(6)  NOT NULL,
    INDEX idx_trade_log_account (account_id, last_at),
    INDEX idx_trade_log_signal (signal_id, log_date)
) DEFAULT CHARSET = utf8mb4;

-- 키움에서 마지막으로 가져온 잔고
CREATE TABLE IF NOT EXISTS broker_balance (
    account_id      BIGINT         NOT NULL PRIMARY KEY,
    deposit         BIGINT         NULL,
    orderable       BIGINT         NULL,
    purchase_amount BIGINT         NULL,
    eval_amount     BIGINT         NULL,
    profit          BIGINT         NULL,
    profit_rate     DECIMAL(12, 2) NULL,
    total_asset     BIGINT         NULL,
    synced_at       DATETIME(6)    NULL,
    error_message   VARCHAR(500)   NULL,
    error_at        DATETIME(6)    NULL
) DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS broker_holding (
    broker_holding_id BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id        BIGINT         NOT NULL,
    stock_code        VARCHAR(20)    NOT NULL,
    stock_name        VARCHAR(100)   NOT NULL,
    qty               BIGINT         NOT NULL,
    available_qty     BIGINT         NOT NULL,
    current_price     DECIMAL(15, 2) NOT NULL,
    purchase_amount   BIGINT         NOT NULL,
    eval_amount       BIGINT         NOT NULL,
    profit            BIGINT         NOT NULL,
    CONSTRAINT uk_broker_holding UNIQUE (account_id, stock_code)
) DEFAULT CHARSET = utf8mb4;

-- 키움에서 가져온 주문과 체결 (직접 낸 주문 포함)
CREATE TABLE IF NOT EXISTS broker_order (
    broker_order_id BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_id      BIGINT         NOT NULL,
    order_date      DATE           NOT NULL,
    order_no        VARCHAR(20)    NOT NULL,
    original_no     VARCHAR(20)    NULL,
    stock_code      VARCHAR(20)    NOT NULL,
    stock_name      VARCHAR(100)   NOT NULL,
    side            VARCHAR(4)     NULL,
    kind            VARCHAR(60)    NOT NULL,
    order_time      TIME           NULL,
    qty             BIGINT         NOT NULL,
    price           DECIMAL(15, 2) NOT NULL,
    filled_qty      BIGINT         NOT NULL,
    filled_price    DECIMAL(15, 2) NOT NULL,
    remaining_qty   BIGINT         NOT NULL,
    CONSTRAINT uk_broker_order UNIQUE (account_id, order_date, order_no)
) DEFAULT CHARSET = utf8mb4;

-- 개장일. 한투에서 하루 한 번 가져온다. 수능일처럼 시간이 다른 날은 open_time, close_time 을 직접 넣는다.
CREATE TABLE IF NOT EXISTS market_day (
    market_date DATE        NOT NULL PRIMARY KEY,
    is_open     BIT(1)      NOT NULL,
    open_time   TIME        NULL,
    close_time  TIME        NULL,
    fetched_at  DATETIME(6) NOT NULL
) DEFAULT CHARSET = utf8mb4;

-- 이 파일의 예전 내용을 이미 실행한 DB에는 나중에 추가한 칸과 유일 제약만 더한다. 이미 있으면 아무것도 하지 않는다.
SET @sql = IF((SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'trade_setting' AND column_name = 'stop_count') = 0,
    'ALTER TABLE trade_setting ADD COLUMN stop_count INT NOT NULL DEFAULT 0 AFTER stopped', 'DO 0');
PREPARE add_if_missing FROM @sql;
EXECUTE add_if_missing;
SET @sql = IF((SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'trade_order' AND index_name = 'uk_trade_order_broker_no') = 0,
    'ALTER TABLE trade_order ADD CONSTRAINT uk_trade_order_broker_no UNIQUE (account_id, mode, order_date, broker_order_no)', 'DO 0');
PREPARE add_if_missing FROM @sql;
EXECUTE add_if_missing;
DEALLOCATE PREPARE add_if_missing;
