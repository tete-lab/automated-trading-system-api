-- 암호화하면 값이 길어지므로 계좌 API 키 칸을 200자에서 512자로 늘린다.
-- 이전 버전 서버도 그대로 쓸 수 있는 변경이라, 새 버전 배포 전에 실행한다.
ALTER TABLE member_account
    MODIFY COLUMN api_key VARCHAR(512) NULL,
    MODIFY COLUMN secret_key VARCHAR(512) NULL;
