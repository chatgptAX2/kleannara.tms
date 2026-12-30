-- =====================================================================
--  배차 헤더에 기사명·연락처 컬럼 추가 (선적 = 가선적번호 단위 저장)
-- ---------------------------------------------------------------------
--  대상 DB   : Oracle 19C  (스키마 KNRAWMS)
--  대상 테이블: KNRAWMS.TMS_PS_DISPATCH_H
--
--  배경:
--    기사명·연락처가 TMS_SHPDH(납품문서 단위)에 있으면 한 문서를 여러 차량이
--    나눠 실을 때 다른 차량에도 같은 기사가 표시된다. 배차확정탭 '차량선택'은
--    차량번호(NOTE)와 함께 배차 헤더(가선적번호당 1행)에 저장한다.
--
--  참고:
--    - 컬럼이 없어도 화면은 동작한다. 이때 차량번호만 저장되고 기사명·연락처는
--      차량마스터(VHCMA)의 현재 값으로 표시된다.
--    - 애플리케이션이 컬럼을 자동 감지하므로 실행 후 재기동은 필요 없다.
--    - 길이는 VHCMA.DRIVER_NAME / CONTACT_NO 와 같다. 여러 번 실행해도 안전하다.
-- =====================================================================

DECLARE
    PROCEDURE add_col(p_col VARCHAR2, p_def VARCHAR2) IS
        v_cnt NUMBER;
    BEGIN
        SELECT COUNT(*) INTO v_cnt
          FROM ALL_TAB_COLUMNS
         WHERE OWNER = 'KNRAWMS'
           AND TABLE_NAME = 'TMS_PS_DISPATCH_H'
           AND COLUMN_NAME = p_col;
        IF v_cnt = 0 THEN
            EXECUTE IMMEDIATE
                'ALTER TABLE KNRAWMS.TMS_PS_DISPATCH_H ADD (' || p_col || ' ' || p_def || ')';
        END IF;
    END;
BEGIN
    add_col('DRIVER_NM',  'VARCHAR2(50 CHAR)');
    add_col('DRIVER_TEL', 'VARCHAR2(20 CHAR)');
END;
/

COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_H.DRIVER_NM  IS '기사명 (배차확정탭 차량선택 시 저장)';
COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_H.DRIVER_TEL IS '기사 연락처 (배차확정탭 차량선택 시 저장)';

-- 확인
SELECT COLUMN_NAME, DATA_TYPE, CHAR_LENGTH, NULLABLE
  FROM ALL_TAB_COLUMNS
 WHERE OWNER='KNRAWMS' AND TABLE_NAME='TMS_PS_DISPATCH_H'
   AND COLUMN_NAME IN ('DRIVER_NM','DRIVER_TEL');
