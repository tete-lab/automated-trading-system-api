-- 002_autotrade.sql 되돌리기.
-- 이전 버전(1단계) 서버는 새 테이블을 쓰지 않고 기존 테이블은 그대로이므로, 이전 버전으로 되돌릴 때 실행할 SQL은 없다.
-- 되돌리기 전에 화면에서 자동매매를 정지하고 키움에 남은 미체결 주문이 없는지만 확인한다.

-- 아래는 주문 기록까지 지운다. 다시 쓰지 않을 것이 확실할 때만 백업한 뒤 주석을 풀어 실행한다.
-- DROP TABLE IF EXISTS broker_token, trade_setting, trade_signal, trade_order, trade_position_stop, trade_log, broker_balance, broker_holding, broker_order, market_day;
