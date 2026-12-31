-- 암호화하면 값이 길어지므로 계좌 API 키 칸을 512자로 늘린다.
-- 이전 버전 서버도 그대로 쓸 수 있는 변경이라, 새 버전 배포 전에 실행한다.
-- 512자보다 짧은 칸만 바꾸고, 문자셋, NULL 허용, 기본값, 컬럼 설명은 지금 값을 그대로 옮긴다.
-- 1~4번을 같은 접속에서 차례로 실행한다.

-- 1. 확인: 지금 구조를 저장해 둔다. (되돌릴 때 필요)
SHOW CREATE TABLE member_account;

-- 2. 실행할 문장 만들기
SET SESSION group_concat_max_len = 100000;
SELECT IF(COUNT(*) = 0,
          'SELECT ''이미 512자 이상이라 바꿀 것이 없습니다.'' AS result',
          CONCAT('ALTER TABLE member_account ', GROUP_CONCAT(
              CONCAT('MODIFY COLUMN `', COLUMN_NAME, '` VARCHAR(512)',
                     ' CHARACTER SET ', CHARACTER_SET_NAME, ' COLLATE ', COLLATION_NAME,
                     IF(IS_NULLABLE = 'YES', ' NULL', ' NOT NULL'),
                     -- MariaDB는 기본값을 따옴표까지 붙여 돌려준다.
                     IF(COLUMN_DEFAULT IS NULL, '',
                        CONCAT(' DEFAULT ', IF(VERSION() LIKE '%MariaDB%', COLUMN_DEFAULT, QUOTE(COLUMN_DEFAULT)))),
                     ' COMMENT ', QUOTE(COLUMN_COMMENT))
              SEPARATOR ', ')))
INTO @widen_sql
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE()
  AND TABLE_NAME = 'member_account'
  AND COLUMN_NAME IN ('api_key', 'secret_key')
  AND CHARACTER_MAXIMUM_LENGTH < 512;

-- 3. 확인: 1번에서 본 구조와 비교한다. api_key, secret_key를 512자로 늘리는 내용만 있어야 한다. 다르면 멈춘다.
SELECT @widen_sql;

-- 4. 실행하고 결과를 확인한다.
PREPARE widen FROM @widen_sql;
EXECUTE widen;
DEALLOCATE PREPARE widen;
SHOW CREATE TABLE member_account;
