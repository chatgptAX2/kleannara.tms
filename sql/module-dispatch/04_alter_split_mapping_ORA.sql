-- ════════════════════════════════════════════════════════════════════════════
-- TMS_PS_DISPATCH_SPLIT — SAP 납품분할 매핑 보존 컬럼 추가 (지연 승계용)
-- ────────────────────────────────────────────────────────────────────────────
-- [배경]
--   SAP 납품분할(Z_TMS_DELIVERY_SPLIT) 후 SAP 이 신규 분할문서(SVBELN_O)를 채번하면,
--   WMS 가 그 신규문서를 TMS_SHPDI 에 '비동기'로 INSERT 한다(요청 응답과 시점이 다름).
--   신규행은 STDLNR(가선적번호)이 공백이라 납품문서목록에서 '미배차'로 표시된다.
--   분할 응답 시점엔 신규행이 아직 DB 에 없어 STDLNR 을 직접 부여할 수 없으므로,
--   '분할 요청 ↔ SAP 응답(SVBELN_O) ↔ 가선적번호' 매핑을 이 테이블에 영속 저장해 두고,
--   나중에 납품문서목록 조회(searchDocs) 시점에 WMS 가 넣은 신규행을 찾아 STDLNR 을 승계한다.
--
-- [키 설계]
--   WMS 가 채번하는 SHPOKY/SHPOIT 는 값이 바뀌므로 매칭키로 못 쓴다.
--   SAP 가 채번한 NEW_SVBELN(=SVBELN_O) + NEW_SPOSNR 을 매칭키로 사용한다
--   (WMS 신규행의 TMS_SHPDI.SVBELN/SPOSNR 과 일치).
--
-- ※ 운영 DB 에는 이미 반영됨(사용자 적용 완료). 이 파일은 레포 이력 보존/재현용.
--   테이블명은 TMS_PS_DISPATCH_SPLIT (KNRAWMS 스키마).
-- ════════════════════════════════════════════════════════════════════════════

-- 컬럼 추가 (이미 존재하면 ORA-01430 무시)
DECLARE
BEGIN
    EXECUTE IMMEDIATE '
        ALTER TABLE KNRAWMS.TMS_PS_DISPATCH_SPLIT ADD (
            ORG_SVBELN  VARCHAR2(20  CHAR) DEFAULT '' '',
            ORG_SPOSNR  VARCHAR2(6   CHAR) DEFAULT '' '',
            NEW_SVBELN  VARCHAR2(20  CHAR) DEFAULT '' '',
            NEW_SPOSNR  VARCHAR2(6   CHAR) DEFAULT '' '',
            STDLNR      VARCHAR2(30  CHAR) DEFAULT '' ''
        )
    ';
EXCEPTION
    WHEN OTHERS THEN
        -- ORA-01430: 추가하려는 컬럼이 이미 테이블에 있음 → 무시
        IF SQLCODE != -1430 THEN RAISE; END IF;
END;
/

-- 지연 승계 조회 성능 인덱스 (NEW_SVBELN + STATUS 로 PENDING 매핑 탐색)
DECLARE
BEGIN
    EXECUTE IMMEDIATE '
        CREATE INDEX KNRAWMS.IX_PS_SPLIT_NEWSVBELN
            ON KNRAWMS.TMS_PS_DISPATCH_SPLIT (NEW_SVBELN, STATUS)
    ';
EXCEPTION
    WHEN OTHERS THEN
        -- ORA-00955: 이름이 이미 사용됨 → 무시
        IF SQLCODE != -955 THEN RAISE; END IF;
END;
/

COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_SPLIT.ORG_SVBELN IS '원본 SAP 납품문서번호';
COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_SPLIT.ORG_SPOSNR IS '원본 납품문서 아이템(품목순번)';
COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_SPLIT.NEW_SVBELN IS 'SAP 분할 응답 신규 납품문서번호(SVBELN_O) — 지연승계 매칭키';
COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_SPLIT.NEW_SPOSNR IS 'SAP 분할 응답 신규 납품문서 아이템';
COMMENT ON COLUMN KNRAWMS.TMS_PS_DISPATCH_SPLIT.STDLNR     IS '부여할 가선적번호(지연 승계 시 TMS_SHPDI 에 기록)';
