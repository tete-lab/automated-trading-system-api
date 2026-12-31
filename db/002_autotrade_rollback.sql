-- 002_autotrade.sql 되돌리기.
-- 1) 화면에서 자동매매를 정지하고 키움에 남은 미체결 주문이 없는지 확인한다.
-- 2) 새 버전 서버를 내리고 토큰을 모두 지운 뒤 이전 버전을 배포한다.
--    이전 버전은 계좌를 구분하지 않고, 암호화한 토큰을 읽지 못한다. 토큰은 필요할 때 다시 발급된다.
DELETE FROM token;

-- 여기까지만 해도 이전 버전이 정상 동작한다. 아래는 주문 기록까지 지우므로 백업한 뒤 필요할 때만 직접 실행한다.
-- DROP TABLE trade_setting, trade_signal, trade_order, trade_log, broker_balance, broker_holding, broker_order, market_day;
-- ALTER TABLE token DROP INDEX idx_token_account, DROP COLUMN account_id;
