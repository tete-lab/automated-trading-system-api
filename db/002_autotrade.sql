-- 자동매매(2단계). 새 버전을 배포하기 전에 실행한다.
-- 새 테이블과 비어 있어도 되는 칸만 더하므로 이전 버전 서버는 영향을 받지 않는다.
-- 되돌리기: 002_autotrade_rollback.sql

-- 키움 토큰을 회원이 아니라 계좌 기준으로 보관한다. 시스템(수집용) 토큰은 NULL.
-- 토큰은 암호화해 저장하므로 칸을 늘린다.
ALTER TABLE token
    ADD COLUMN account_id BIGINT NULL,
    MODIFY COLUMN token VARCHAR(2000) NOT NULL;
CREATE INDEX idx_token_account ON token (account_id);

CREATE TABLE trade_setting (
    account_id         BIGINT         NOT NULL PRIMARY KEY,
    mode               VARCHAR(10)    NOT NULL,
    stopped            BIT(1)         NOT NULL,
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
    loss_halt_date     DATE           NULL,
    updated_at         DATETIME(6)    NOT NULL
) DEFAULT CHARSET = utf8mb4;

CREATE TABLE trade_signal (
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
CREATE TABLE trade_order (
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
    INDEX idx_trade_order_account (account_id, mode, order_date)
) DEFAULT CHARSET = utf8mb4;

-- 주문 시도, 거부 이유, 설정 변경 기록. 같은 날 같은 거부가 반복되면 횟수만 올린다.
CREATE TABLE trade_log (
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
CREATE TABLE broker_balance (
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

CREATE TABLE broker_holding (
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
CREATE TABLE broker_order (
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
CREATE TABLE market_day (
    market_date DATE        NOT NULL PRIMARY KEY,
    is_open     BIT(1)      NOT NULL,
    open_time   TIME        NULL,
    close_time  TIME        NULL,
    fetched_at  DATETIME(6) NOT NULL
) DEFAULT CHARSET = utf8mb4;
