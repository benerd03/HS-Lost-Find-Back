-- =====================================================================
-- 학번 8자리 → 9자리 (12/6, 한서대 실제 학번이 9자리)
--
-- 이미 쓰던 DB의 데이터를 지우지 않고 바꿀 때만 실행한다.
-- 새로 만드는 DB는 db/schema.sql을 그대로 실행하면 된다 (처음부터 9자리).
--
-- 하는 일
--   1. 학번을 담는 5개 열(student + 참조하는 4개 테이블)을 VARCHAR(9)로 넓힌다.
--   2. 기존 8자리 학번은 연도 4자리 뒤에 0을 하나 넣어 9자리로 바꾼다.
--        20210001 → 202100001,  20219001 → 202109001
--      (기본 계정·시연 계정이 코드와 data/demo의 새 학번과 같아진다)
--   3. CHECK 제약을 숫자 9자리로 바꾼다.
--
-- 주의
--   - 실행 전에 서버를 끈다. 로그인해 있던 사람은 다시 로그인한다.
--   - 외래키 검사를 잠깐 끄고 5개 테이블을 같이 바꾼다. 중간에 실패하면
--     db/schema.sql을 다시 실행해 처음부터 만드는 편이 안전하다.
--   - 다시 실행해도 된다 (이미 9자리인 학번은 건드리지 않는다).
-- =====================================================================

USE lostfound;
SET NAMES utf8mb4;
-- Workbench 기본 설정(Safe Updates)은 키 조건 없는 UPDATE를 막는다 (Error 1175)
SET SQL_SAFE_UPDATES = 0;

SET FOREIGN_KEY_CHECKS = 0;

-- 중간에 멈춘 뒤 다시 실행해도 되도록, CHECK가 있을 때만 지운다
SET @drop_check = (SELECT IF(COUNT(*) > 0, 'ALTER TABLE student DROP CHECK chk_student_id', 'DO 0')
                     FROM information_schema.check_constraints
                    WHERE constraint_schema = DATABASE() AND constraint_name = 'chk_student_id');
PREPARE drop_check FROM @drop_check;
EXECUTE drop_check;
DEALLOCATE PREPARE drop_check;

ALTER TABLE student        MODIFY student_id VARCHAR(9) NOT NULL;
ALTER TABLE lost_item      MODIFY student_id VARCHAR(9) NOT NULL;
ALTER TABLE found_item     MODIFY student_id VARCHAR(9) NOT NULL;
ALTER TABLE claim_request  MODIFY student_id VARCHAR(9) NOT NULL;
ALTER TABLE notification   MODIFY student_id VARCHAR(9) NOT NULL;

-- updated_at은 ON UPDATE CURRENT_TIMESTAMP라 그대로 두지 않으면 "방금 수정됨"으로 바뀐다
UPDATE student       SET student_id = CONCAT(LEFT(student_id, 4), '0', SUBSTRING(student_id, 5))
 WHERE CHAR_LENGTH(student_id) = 8;
UPDATE lost_item     SET student_id = CONCAT(LEFT(student_id, 4), '0', SUBSTRING(student_id, 5)),
                         updated_at = updated_at
 WHERE CHAR_LENGTH(student_id) = 8;
UPDATE found_item    SET student_id = CONCAT(LEFT(student_id, 4), '0', SUBSTRING(student_id, 5)),
                         updated_at = updated_at
 WHERE CHAR_LENGTH(student_id) = 8;
UPDATE claim_request SET student_id = CONCAT(LEFT(student_id, 4), '0', SUBSTRING(student_id, 5))
 WHERE CHAR_LENGTH(student_id) = 8;
UPDATE notification  SET student_id = CONCAT(LEFT(student_id, 4), '0', SUBSTRING(student_id, 5))
 WHERE CHAR_LENGTH(student_id) = 8;

ALTER TABLE student ADD CONSTRAINT chk_student_id CHECK (student_id REGEXP '^[0-9]{9}$');

SET FOREIGN_KEY_CHECKS = 1;
SET SQL_SAFE_UPDATES = 1;

-- 확인: 모두 0이어야 한다
SELECT 'student 9자리 아님' AS `검사`, COUNT(*) AS `건수` FROM student WHERE student_id NOT REGEXP '^[0-9]{9}$'
UNION ALL SELECT '분실 신고 학번 없음', COUNT(*) FROM lost_item l LEFT JOIN student s USING (student_id) WHERE s.student_id IS NULL
UNION ALL SELECT '습득물 학번 없음', COUNT(*) FROM found_item f LEFT JOIN student s USING (student_id) WHERE s.student_id IS NULL
UNION ALL SELECT '신청 학번 없음', COUNT(*) FROM claim_request c LEFT JOIN student s USING (student_id) WHERE s.student_id IS NULL
UNION ALL SELECT '알림 학번 없음', COUNT(*) FROM notification n LEFT JOIN student s USING (student_id) WHERE s.student_id IS NULL;
