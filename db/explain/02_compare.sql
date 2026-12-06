-- =====================================================================
-- 인덱스 전/후 EXPLAIN 비교 (docs/INDEX_EXPLAIN.md)
--
-- 먼저 01_bulk_data.sql을 실행해 lf_explain DB를 만든다.
-- "인덱스 없음"은 같은 쿼리에 IGNORE INDEX를 붙여 기획안 인덱스 4개를 못 쓰게 한 것이다.
-- (외래 키 열은 인덱스를 지워도 MySQL이 외래 키용 인덱스를 다시 만들기 때문에, 지우는 대신 IGNORE INDEX로 비교한다.)
--
-- 볼 칸: type(ALL=전체 훑기, ref·range=인덱스로 찾기), key(쓴 인덱스), rows(읽을 것으로 예상한 행 수), Extra
-- EXPLAIN ANALYZE는 쿼리를 실제로 실행해 걸린 시간(actual time)과 실제 행 수를 보여 준다.
-- =====================================================================
USE lf_explain;

-- ---------------------------------------------------------------------
-- Q1. 매칭 Top 3 후보 (FR-04): 분실 일시 ±3일 안의 습득물        인덱스: idx_found_found_at
-- ---------------------------------------------------------------------
EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f IGNORE INDEX (idx_found_category, idx_found_status, idx_found_found_at)
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status IN ('STORED', 'CLAIM_REQUESTED') AND f.student_id <> '202199999'
  AND f.found_at BETWEEN '2026-12-01 13:00:00' AND '2026-12-07 13:00:00';

EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status IN ('STORED', 'CLAIM_REQUESTED') AND f.student_id <> '202199999'
  AND f.found_at BETWEEN '2026-12-01 13:00:00' AND '2026-12-07 13:00:00';

-- ---------------------------------------------------------------------
-- Q2. 관리자 A2: 상태로 거르기, 수령신청(전체의 0.3%)            인덱스: idx_found_status
-- ---------------------------------------------------------------------
EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f IGNORE INDEX (idx_found_category, idx_found_status, idx_found_found_at)
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status = 'CLAIM_REQUESTED'
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status = 'CLAIM_REQUESTED'
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

-- ---------------------------------------------------------------------
-- Q3. 관리자 A2: 상태로 거르기, 수령완료(전체의 88%)             인덱스: idx_found_status
--     인덱스가 있으면 오히려 느려지는 경우. 실제 시간은 EXPLAIN ANALYZE로 비교한다.
-- ---------------------------------------------------------------------
EXPLAIN ANALYZE
SELECT f.*, c.name, b.name
FROM found_item f IGNORE INDEX (idx_found_category, idx_found_status, idx_found_found_at)
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status = 'CLAIMED'
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

EXPLAIN ANALYZE
SELECT f.*, c.name, b.name
FROM found_item f
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status = 'CLAIMED'
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

-- ---------------------------------------------------------------------
-- Q4. 학생 검색(FR-03): 카테고리 1개(전체의 20%)                 인덱스: idx_found_category
-- ---------------------------------------------------------------------
EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f IGNORE INDEX (idx_found_category, idx_found_status, idx_found_found_at)
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status <> 'CLAIMED' AND f.category_id = 2
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

EXPLAIN
SELECT f.*, c.name, b.name
FROM found_item f
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status <> 'CLAIMED' AND f.category_id = 2
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

-- ---------------------------------------------------------------------
-- Q5. 주인 확정·거절·취소·신청의 잠금: 한 습득물의 신청 전부 FOR UPDATE   인덱스: idx_claim_item_status
-- ---------------------------------------------------------------------
SET @item := 198997;   -- 01_bulk_data.sql로 만든 '수령신청' 상태 습득물 (신청 2건)

EXPLAIN
SELECT * FROM claim_request c IGNORE INDEX (idx_claim_item_status)
WHERE c.found_item_id = @item ORDER BY c.claim_id FOR UPDATE;

EXPLAIN
SELECT * FROM claim_request c
WHERE c.found_item_id = @item ORDER BY c.claim_id FOR UPDATE;

-- 잠긴 행 수 세기: START TRANSACTION부터 ROLLBACK까지 한 번에 실행한다. 인덱스 없음은 약 30만 개, 인덱스 있음은 5개.
-- (앱과 같이 SELECT *로 읽어야 같은 실행 계획이 나온다. claim_id만 읽으면 MySQL이 다른 인덱스를 건너뛰며 읽어 숫자가 달라진다.)
START TRANSACTION;
SELECT * FROM claim_request c IGNORE INDEX (idx_claim_item_status)
WHERE c.found_item_id = @item ORDER BY c.claim_id FOR UPDATE;
SELECT COUNT(*) AS locked_rows FROM performance_schema.data_locks
WHERE object_schema = 'lf_explain' AND object_name = 'claim_request' AND lock_type = 'RECORD';
ROLLBACK;

START TRANSACTION;
SELECT * FROM claim_request c
WHERE c.found_item_id = @item ORDER BY c.claim_id FOR UPDATE;
SELECT COUNT(*) AS locked_rows FROM performance_schema.data_locks
WHERE object_schema = 'lf_explain' AND object_name = 'claim_request' AND lock_type = 'RECORD';
ROLLBACK;

-- ---------------------------------------------------------------------
-- Q6. 목록의 대기 신청 수(습득물 20개)                           인덱스: idx_claim_item_status (두 열 모두 사용)
-- ---------------------------------------------------------------------
EXPLAIN
SELECT c.found_item_id, COUNT(*) FROM claim_request c IGNORE INDEX (idx_claim_item_status)
WHERE c.found_item_id IN (149224, 72954, 179069, 102799, 26529, 145908, 69638, 36477, 132644, 56374,
                          175753, 99483, 23213, 142592, 66322, 185701, 109431, 162489, 33161, 86219)
  AND c.approval_status = 'PENDING'
GROUP BY c.found_item_id;

EXPLAIN
SELECT c.found_item_id, COUNT(*) FROM claim_request c
WHERE c.found_item_id IN (149224, 72954, 179069, 102799, 26529, 145908, 69638, 36477, 132644, 56374,
                          175753, 99483, 23213, 142592, 66322, 185701, 109431, 162489, 33161, 86219)
  AND c.approval_status = 'PENDING'
GROUP BY c.found_item_id;

-- ---------------------------------------------------------------------
-- (참고) Q3 개선 후보: (status, created_at) 복합 인덱스. 시험해 본 뒤 지운다. schema.sql에는 없다.
-- ---------------------------------------------------------------------
CREATE INDEX idx_found_status_created ON found_item (status, created_at, found_item_id);

EXPLAIN ANALYZE
SELECT f.*, c.name, b.name
FROM found_item f FORCE INDEX (idx_found_status_created)
JOIN category c ON c.category_id = f.category_id JOIN building b ON b.building_id = f.found_building_id
WHERE f.deleted_at IS NULL AND f.status = 'CLAIMED'
ORDER BY f.created_at DESC, f.found_item_id DESC LIMIT 20;

DROP INDEX idx_found_status_created ON found_item;
