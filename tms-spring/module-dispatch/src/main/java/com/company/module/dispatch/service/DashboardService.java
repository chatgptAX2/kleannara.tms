package com.company.module.dispatch.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * TMS 대시보드 Service
 * Oracle 19C – TMS_PS_DISPATCH_H 기반 운송현황 / 효율성 집계
 */
@Slf4j
@Service
public class DashboardService {

    private final JdbcTemplate jdbcTemplate;
    // [진단용] 배차확정(SAP선적) 탭이 STKNUM 저장/조회에 쓰는 wms 커넥션.
    //   대시보드는 tmsJdbcTemplate 로 STKNUM 을 읽는데 배차완료가 0 으로 나오는 원인이
    //   'DataSource(커넥션) 차이' 때문인지 운영 로그로 1회 확정하기 위해 임시 주입한다.
    //   (원인 확정 후 제거 예정 — 두 DS 는 설정상 동일 Oracle/계정)
    private final JdbcTemplate wmsJdbcTemplate;

    public DashboardService(@Qualifier("tmsJdbcTemplate") JdbcTemplate jdbcTemplate,
                            @Qualifier("wmsJdbcTemplate") JdbcTemplate wmsJdbcTemplate) {
        this.jdbcTemplate    = jdbcTemplate;
        this.wmsJdbcTemplate = wmsJdbcTemplate;
    }

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * [제품군 필터] 대시보드 PS/HL/전체 구분용 WHERE 조건 생성.
     *  · productGroup = "PS" → 제품군 '판지/제지'(SKUG05='10')
     *  · productGroup = "HL" → 제품군 '생활'(SKUG05='20')
     *  · 그 외("ALL"/null/공백) → 빈 문자열(필터 없음) → 기존 동작 100% 동일.
     *
     *  배차 헤더(TMS_PS_DISPATCH_H)에는 제품군이 없고, 배차 품목(TMS_PS_DISPATCH_D)도
     *  SKUG05 미저장이므로, 원본 출하(TMS_SHPDI.SKUG05)까지 조인하여 EXISTS 로 필터한다.
     *  <alias> 는 각 쿼리의 TMS_PS_DISPATCH_H 테이블 별칭(없으면 빈 문자열, 있으면 "h." 형태 접두).
     *
     *  @param productGroup 제품군 코드(PS/HL/ALL)
     *  @param hAlias       헤더 테이블 별칭 접두("" 또는 "h.")
     *  @return WHERE 에 덧붙일 " AND EXISTS(...)" 조건(필터 없으면 "")
     */
    private String productGroupFilter(String productGroup, String hAlias) {
        String skug05 = resolveSkug05(productGroup);
        if (skug05 == null) return "";   // ALL/미지정 → 필터 없음(기존 동작)
        String hPrefix = (hAlias == null || hAlias.isBlank()) ? "" : hAlias;
        return " AND EXISTS ("
             + "   SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D d "
             + "   JOIN KNRAWMS.TMS_SHPDI si "
             + "     ON si.SHPOKY = d.SHPOKY AND si.SHPOIT = d.SHPOIT "
             + "   WHERE d.DISPATCH_NO = " + hPrefix + "DISPATCH_NO "
             + "     AND TRIM(COALESCE(si.SKUG05,'')) = '" + skug05 + "' "
             + " )";
    }

    /** 제품군 코드 → SKUG05 값. PS='10', HL='20', 그 외 null(필터 없음). */
    private String resolveSkug05(String productGroup) {
        if (productGroup == null) return null;
        String g = productGroup.trim().toUpperCase();
        switch (g) {
            case "PS": case "10": return "10";
            case "HL": case "20": return "20";
            default:              return null;   // ALL/빈값/미지원 → 필터 없음
        }
    }

    // ─────────────────────────────────────────────────────────
    // 1. 운송현황
    // ─────────────────────────────────────────────────────────
    public Map<String, Object> getTransportStatus(String dateFrom, String dateTo, String productGroup) {
        String[] range = resolveRange(dateFrom, dateTo, 7);
        // [제품군 필터] PS/HL 지정 시 TMS_SHPDI.SKUG05 조인 EXISTS 조건. ALL/미지정이면 "".
        //   pgf  : 별칭 없는 쿼리용(typeSql), pgfH : h 별칭 쿼리용(dailySql 완료율 조인).
        String pgf  = productGroupFilter(productGroup, "");
        String pgfH = productGroupFilter(productGroup, "h.");

        // 1-1. 일자별 배차대기/배차완료 차량대수
        //  [전면 재작성 — 배차확정(SAP선적) 탭과 '동일 기준'으로 통일]
        //    과거엔 TMS_PS_DISPATCH_H(배차헤더)를 주테이블로 h.RQSHPD(배차헤더 납품요청일)로
        //    필터했는데, 실제 선적완료(STKNUM)는 TMS_SHPDI 에 있고 분할 신규행은 배차헤더와
        //    연결이 끊겨(STDLNR 지연승계 전) 조인이 안 돼 완료가 0 으로 집계됐다.
        //    → 배차확정 탭(sapList)과 '완전히 동일한' 기준으로 집계한다:
        //      · 주테이블 : TMS_SHPDI SI JOIN TMS_SHPDH SH ON SI.SHPOKY=SH.SHPOKY
        //      · 배차단위 : SI.STDLNR(가선적번호) — 채번된 것만(공백/NULL 제외)
        //      · 날짜기준 : SH.RQSHPD(출하헤더 납품요청일)
        //      · 배차완료 : 그 STDLNR 에 STKNUM(SAP선적번호) 이 하나라도 채번된 경우
        //      · 배차대기 : STKNUM 미채번
        //    즉 '배차 = STDLNR 채번' 단위로 세고, 그 중 STKNUM 채번된 것을 완료로 본다.
        // [제품군 필터] 출고라인 TMS_SHPDI.SKUG05 직접 조건(SI 별칭). ALL/미지정이면 "".
        String skug05Daily = resolveSkug05(productGroup);
        String pgfShpdi = (skug05Daily == null) ? ""
                        : " AND TRIM(COALESCE(SI.SKUG05,''))='" + skug05Daily + "' ";
        String dailySql =
            "SELECT RQSHPD,\n" +
            "       SUM(CASE WHEN HAS_STKNUM = 1 THEN 0 ELSE 1 END) AS PENDING_CNT,\n" +
            "       SUM(CASE WHEN HAS_STKNUM = 1 THEN 1 ELSE 0 END) AS CONFIRMED_CNT,\n" +
            "       COUNT(*) AS TOTAL_CNT\n" +
            "FROM (\n" +
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           MIN(SH.RQSHPD) AS RQSHPD,\n" +
            "           MAX(CASE WHEN SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> '' THEN 1 ELSE 0 END) AS HAS_STKNUM\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI\n" +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") d\n" +
            "GROUP BY RQSHPD\n" +
            "ORDER BY RQSHPD";
        List<Map<String, Object>> dailyRows = jdbcTemplate.queryForList(dailySql, range[0], range[1]);

        // 1-2. [출하유형별 차량/물량] 사용자 확정: '출하유형'은 '차량 톤수(CARTYPE)'를 의미.
        //   [동일 기준 재작성] 배차단위(SI.STDLNR)로 묶고, 차량톤수(CARTYPE)는 배차헤더
        //     TMS_PS_DISPATCH_H(PH.DISPATCH_NO=SI.STDLNR)에서 가져온다(sapList 와 동일 조인).
        //     총물량은 PH.TOTAL_KG 우선, 없으면 출고수량×단중(NETWGT) 합으로 산출.
        //   CARTYPE 미상(NULL/공백)만 '기타'.
        String typeSql =
            "SELECT MAT_TYPE,\n" +
            "       COUNT(*) AS CAR_CNT,\n" +
            "       ROUND(SUM(KG) / 1000, 2) AS TOTAL_TON\n" +
            "FROM (\n" +
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           CASE WHEN MAX(PH.CARTYPE) IS NULL OR TRIM(MAX(PH.CARTYPE)) = '' THEN '기타'\n" +
            "                ELSE MAX(PH.CARTYPE) END AS MAT_TYPE,\n" +
            "           COALESCE(MAX(PH.TOTAL_KG), ROUND(SUM(SI.QTSHPO * COALESCE(M.NETWGT,0)),1)) AS KG\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI\n" +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    LEFT JOIN KNRAWMS.SKUMA M ON M.SKUKEY = SI.SKUKEY\n" +
            "    LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = SI.STDLNR\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") t\n" +
            "GROUP BY MAT_TYPE\n" +
            "ORDER BY TOTAL_TON DESC";
        List<Map<String, Object>> typeRows = jdbcTemplate.queryForList(typeSql, range[0], range[1]);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dateFrom",  range[0]);
        result.put("dateTo",    range[1]);
        result.put("dailyData", normalizeDailyRows(dailyRows, range[0], range[1]));
        result.put("typeData",  typeRows);
        return result;
    }

    // ─────────────────────────────────────────────────────────
    // 2. 운송효율성
    // ─────────────────────────────────────────────────────────
    public Map<String, Object> getEfficiency(String dateFrom, String dateTo, String productGroup) {
        String[] range = resolveRange(dateFrom, dateTo, 30);

        // [전면 재작성 — 배차확정(SAP선적) 탭 / getTransportStatus 와 '동일 기준'으로 통일]
        //   과거엔 TMS_PS_DISPATCH_H(배차헤더)를 주테이블로 h.RQSHPD 로 필터했으나,
        //   분할 신규행은 배차헤더와 연결이 끊겨(STDLNR 지연승계 전) 조인이 안 돼
        //   적재율구간/권역별 집계가 0건('데이터 없음')으로 나왔다.
        //   → 배차확정 탭(sapList)과 '완전히 동일한' 주테이블로 배차단위를 뽑고,
        //     그 배차단위(SI.STDLNR)에 매칭되는 배차헤더(PH)의 적재/권역 정보를 LEFT JOIN 으로 붙인다.
        //   공통 서브쿼리(base): STDLNR 1건당 1행
        //     · 주테이블 : TMS_SHPDI SI JOIN TMS_SHPDH SH ON SI.SHPOKY=SH.SHPOKY
        //     · 날짜기준 : SH.RQSHPD(출하헤더 납품요청일)
        //     · 배차단위 : SI.STDLNR(가선적번호) — 채번된 것만(공백/NULL 제외)
        //     · KG       : COALESCE(MAX(PH.TOTAL_KG), 출고수량×단중 합)  — 실제 적재중량
        //     · LOAD_KG  : MAX(PH.LOAD_KG)                               — 차량 최대적재
        //     · CARTYPE  : MAX(PH.CARTYPE)                               — 차량 톤수
        //     · DPTNKY   : MAX(SH.DPTNKY)                                — 납품처(권역 조인용)
        //   [제품군 필터] 출고라인 TMS_SHPDI.SKUG05 직접 조건(SI 별칭). ALL/미지정이면 "".
        String skug05Eff = resolveSkug05(productGroup);
        String pgfShpdi  = (skug05Eff == null) ? ""
                         : " AND TRIM(COALESCE(SI.SKUG05,''))='" + skug05Eff + "' ";
        String baseSub =
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           MAX(SH.DPTNKY) AS DPTNKY,\n" +
            "           CASE WHEN MAX(PH.CARTYPE) IS NULL OR TRIM(MAX(PH.CARTYPE)) = '' THEN '기타'\n" +
            "                ELSE MAX(PH.CARTYPE) END AS CARTYPE,\n" +
            "           COALESCE(MAX(PH.TOTAL_KG), ROUND(SUM(SI.QTSHPO * COALESCE(M.NETWGT,0)),1)) AS TOTAL_KG,\n" +
            "           MAX(PH.LOAD_KG) AS LOAD_KG\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI\n" +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    LEFT JOIN KNRAWMS.SKUMA M ON M.SKUKEY = SI.SKUKEY\n" +
            "    LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = SI.STDLNR\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n";

        // 2-1. 차량 적재율 구간 분포 (base 서브쿼리 바깥에서 밴드 집계)
        String loadRateSql =
            "SELECT RATE_BAND, COUNT(*) AS CAR_CNT\n" +
            "FROM (\n" +
            "  SELECT\n" +
            "    CASE\n" +
            "        WHEN LOAD_KG IS NULL OR LOAD_KG = 0 THEN '데이터없음'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.2  THEN '0~20%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.4  THEN '20~40%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.6  THEN '40~60%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.8  THEN '60~80%'\n" +
            "        ELSE '80~100%'\n" +
            "    END AS RATE_BAND,\n" +
            "    CASE\n" +
            "        WHEN LOAD_KG IS NULL OR LOAD_KG = 0 THEN 99\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.2  THEN 1\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.4  THEN 2\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.6  THEN 3\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.8  THEN 4\n" +
            "        ELSE 5\n" +
            "    END AS BAND_ORD\n" +
            "  FROM (\n" + baseSub + "  )\n" +
            ") g\n" +
            "GROUP BY RATE_BAND\n" +
            "ORDER BY MIN(BAND_ORD)";
        List<Map<String, Object>> loadRateRows = jdbcTemplate.queryForList(loadRateSql, range[0], range[1]);

        // 2-2. [권역별 물량] 납품처(BZPTN_DETAIL)에 등록된 권역(AREA_CD) 기준.
        //   base 의 DPTNKY(납품처코드) = BZPTN_DETAIL.PTNRKY 로 조인해 AREA_CD 취득.
        //   납품처당 여러 창고(WAREKY)로 복합키가 나뉠 수 있으므로, 서브쿼리로 PTNRKY별
        //   대표 AREA_CD(MIN) 1건만 뽑아 조인(중복 증식 방지). AREA_CD 미등록은 '미지정'.
        String regionSql =
            "SELECT NVL(ba.AREA_CD, '미지정') AS REGION,\n" +
            "       COUNT(*) AS CAR_CNT,\n" +
            "       ROUND(SUM(b.TOTAL_KG) / 1000, 2) AS TOTAL_TON\n" +
            "FROM (\n" + baseSub + ") b\n" +
            "LEFT JOIN (\n" +
            "    SELECT PTNRKY, MIN(AREA_CD) AS AREA_CD\n" +
            "    FROM KNRAWMS.BZPTN_DETAIL\n" +
            "    WHERE AREA_CD IS NOT NULL AND TRIM(AREA_CD) <> ''\n" +
            "    GROUP BY PTNRKY\n" +
            ") ba ON ba.PTNRKY = b.DPTNKY\n" +
            "GROUP BY NVL(ba.AREA_CD, '미지정')\n" +
            "ORDER BY TOTAL_TON DESC\n" +
            "FETCH FIRST 10 ROWS ONLY";
        List<Map<String, Object>> regionRows = jdbcTemplate.queryForList(regionSql, range[0], range[1]);

        // 2-3. 평균 적재효율 (전체 ROLLUP — 차량 톤수 CARTYPE 기준)
        String avgSql =
            "SELECT NVL(CARTYPE, 'ALL') AS MAT_TYPE,\n" +
            "       COUNT(*) AS CAR_CNT,\n" +
            "       ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS AVG_RATE,\n" +
            "       ROUND(MAX(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS MAX_RATE,\n" +
            "       ROUND(MIN(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS MIN_RATE\n" +
            "FROM (\n" + baseSub + ") b\n" +
            "GROUP BY ROLLUP(CARTYPE)\n" +
            "ORDER BY AVG_RATE DESC NULLS LAST";
        List<Map<String, Object>> avgRows = jdbcTemplate.queryForList(avgSql, range[0], range[1]);

        // 2-4. 차종별 평균 적재율 (CARTYPE 별)
        String cartypeSql =
            "SELECT CARTYPE,\n" +
            "       COUNT(*) AS CAR_CNT,\n" +
            "       ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS AVG_RATE\n" +
            "FROM (\n" + baseSub + ") b\n" +
            "WHERE CARTYPE IS NOT NULL AND CARTYPE <> '기타'\n" +
            "GROUP BY CARTYPE\n" +
            "ORDER BY CAR_CNT DESC\n" +
            "FETCH FIRST 8 ROWS ONLY";
        List<Map<String, Object>> cartypeRows = jdbcTemplate.queryForList(cartypeSql, range[0], range[1]);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dateFrom",    range[0]);
        result.put("dateTo",      range[1]);
        result.put("loadRateData", loadRateRows);
        result.put("regionData",   regionRows);
        result.put("avgRateData",  avgRows);
        result.put("cartypeData",  cartypeRows);
        return result;
    }

    // ─────────────────────────────────────────────────────────
    // 3. 대시보드 KPI 요약
    // ─────────────────────────────────────────────────────────
    public Map<String, Object> getSummary(String dateFrom, String dateTo, String productGroup) {
        // [수정] 조회기간(dateFrom~dateTo) 기준 집계. 미지정 시 최근 7일(운송현황과 동일).
        //   과거엔 서버 '오늘(LocalDate.now)' RQSHPD 만 봐서, 조회기간을 과거로 바꾸면
        //   상단 KPI 가 항상 0 이었다(= 요청 1 증상). 이제 선택기간 전체를 집계한다.
        String[] range   = resolveRange(dateFrom, dateTo, 7);
        String periodFrom = range[0];
        String periodTo   = range[1];
        // [증감 비교용] 직전 '동일 길이' 기간(선택기간 바로 앞 구간).
        LocalDate pf = LocalDate.parse(periodFrom, FMT);
        LocalDate pt = LocalDate.parse(periodTo,   FMT);
        long spanDays = java.time.temporal.ChronoUnit.DAYS.between(pf, pt) + 1;  // 포함 일수
        String prevTo    = pf.minusDays(1).format(FMT);
        String prevFrom  = pf.minusDays(spanDays).format(FMT);
        // [제품군 필터] 출고라인 TMS_SHPDI.SKUG05 직접 조건(SI 별칭). ALL/미지정이면 "".
        //   [전면 재작성] KPI 도 배차확정(SAP선적) 탭과 '동일 기준'으로 통일:
        //     배차단위=SI.STDLNR(채번된 것만), 날짜=SH.RQSHPD, 완료=STKNUM 채번.
        String skug05Sum = resolveSkug05(productGroup);
        String pgfShpdi = (skug05Sum == null) ? ""
                        : " AND TRIM(COALESCE(SI.SKUG05,''))='" + skug05Sum + "' ";

        // 선택기간 현황 (배차대기 / 배차완료) — 배차확정 탭과 동일 기준
        //  · 배차단위  = SI.STDLNR(가선적번호) 채번된 것만
        //  · 배차완료  = 그 STDLNR 에 STKNUM(SAP선적번호) 채번됨
        //  · 배차대기  = STKNUM 미채번
        //  · 날짜      = SH.RQSHPD(출하헤더 납품요청일)
        //  · 총물량    = 배차헤더 PH.TOTAL_KG 우선, 없으면 출고수량×단중 합
        String todaySql =
            "SELECT\n" +
            "    SUM(CASE WHEN HAS_STKNUM = 1 THEN 0 ELSE 1 END) AS PENDING,\n" +
            "    SUM(CASE WHEN HAS_STKNUM = 1 THEN 1 ELSE 0 END) AS CONFIRMED,\n" +
            "    0 AS CANCELLED,\n" +
            "    COUNT(*) AS TOTAL,\n" +
            "    ROUND(SUM(KG)/1000, 2) AS TOTAL_TON\n" +
            "FROM (\n" +
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           MAX(CASE WHEN SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> '' THEN 1 ELSE 0 END) AS HAS_STKNUM,\n" +
            "           COALESCE(MAX(PH.TOTAL_KG), ROUND(SUM(SI.QTSHPO * COALESCE(M.NETWGT,0)),1)) AS KG\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI\n" +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    LEFT JOIN KNRAWMS.SKUMA M ON M.SKUKEY = SI.SKUKEY\n" +
            "    LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = SI.STDLNR\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") s";
        Map<String, Object> todayRow = safeQueryForMap(todaySql, periodFrom, periodTo);

        // ───────────────────────────────────────────────────────────
        // [진단 로그 — 배차완료(STKNUM) 0 원인 규명용, 확정 후 제거 예정]
        //   배차확정(SAP선적) 탭은 wmsJdbcTemplate 로 STKNUM 을 읽어 47건이 보이는데
        //   대시보드는 tmsJdbcTemplate 로 읽어 0 으로 나온다. 원인 후보를 운영 로그 1회로
        //   확정한다:
        //     (a) DataSource(커넥션) 차이      : 같은 쿼리를 tms/wms 로 각각 실행해 건수 비교
        //     (b) 날짜(RQSHPD) 필터 문제        : 날짜조건 없이 STKNUM 채번 배차수 확인
        //     (c) STKNUM 이 어느 RQSHPD 에 있나 : 최근 STKNUM 채번 건의 실제 RQSHPD 샘플
        try {
            // 대시보드 배차완료 판정과 '완전히 동일한' STKNUM 채번 배차수 (날짜 필터 포함)
            String diagCntSql =
                "SELECT COUNT(*) FROM (\n" +
                "  SELECT SI.STDLNR,\n" +
                "         MAX(CASE WHEN SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> '' THEN 1 ELSE 0 END) AS H\n" +
                "  FROM KNRAWMS.TMS_SHPDI SI\n" +
                "  JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
                "  WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
                "    AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '\n" +
                "  GROUP BY SI.STDLNR\n" +
                ") WHERE H = 1";
            Integer tmsCnt = null, wmsCnt = null;
            try { tmsCnt = jdbcTemplate.queryForObject(diagCntSql, Integer.class, periodFrom, periodTo); }
            catch (Exception e) { log.warn("[DASH-DIAG] tms count err: {}", e.getMessage()); }
            try { wmsCnt = wmsJdbcTemplate.queryForObject(diagCntSql, Integer.class, periodFrom, periodTo); }
            catch (Exception e) { log.warn("[DASH-DIAG] wms count err: {}", e.getMessage()); }

            // 날짜 필터 '없이' STKNUM 채번된 행이 아예 있는지 (tms/wms 각각)
            String diagAnySql =
                "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI SI " +
                "WHERE SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> ' '";
            Integer tmsAny = null, wmsAny = null;
            try { tmsAny = jdbcTemplate.queryForObject(diagAnySql, Integer.class); } catch (Exception e) {}
            try { wmsAny = wmsJdbcTemplate.queryForObject(diagAnySql, Integer.class); } catch (Exception e) {}

            log.info("[DASH-DIAG] 기간={}~{} | STKNUM채번배차수 tms={} wms={} | 전체STKNUM행 tms={} wms={}",
                     periodFrom, periodTo, tmsCnt, wmsCnt, tmsAny, wmsAny);

            // STKNUM 이 실제 걸려있는 최근 샘플의 RQSHPD 를 wms 로 역추적(원인 c)
            try {
                List<Map<String,Object>> samp = wmsJdbcTemplate.queryForList(
                    "SELECT SI.STKNUM, SI.STDLNR, MIN(SH.RQSHPD) AS RQSHPD\n" +
                    "FROM KNRAWMS.TMS_SHPDI SI\n" +
                    "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
                    "WHERE SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> ' '\n" +
                    "GROUP BY SI.STKNUM, SI.STDLNR\n" +
                    "ORDER BY MIN(SH.RQSHPD) DESC\n" +
                    "FETCH FIRST 5 ROWS ONLY");
                log.info("[DASH-DIAG] wms 최근 STKNUM 샘플(RQSHPD 역추적)={}", samp);
            } catch (Exception e) { log.warn("[DASH-DIAG] wms 샘플 err: {}", e.getMessage()); }
        } catch (Exception diagEx) {
            log.warn("[DASH-DIAG] 진단 로그 실패: {}", diagEx.getMessage());
        }
        // ───────────────────────────────────────────────────────────

        // 직전 동일기간 배차건수 (증감 비교) — 동일 기준(STDLNR 채번 단위)
        String yestSql =
            "SELECT COUNT(*) AS TOTAL FROM (\n" +
            "    SELECT SI.STDLNR\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") s";
        Map<String, Object> yestRow = safeQueryForMap(yestSql, prevFrom, prevTo);

        // 기간 합계 (총 차량/톤/평균적재율) — 동일 기준(STDLNR 채번 단위)
        //   적재율 = PH.TOTAL_KG / PH.LOAD_KG (배차헤더에 저장된 값). PH 없으면 적재율 제외.
        String weekSql =
            "SELECT COUNT(*) AS TOTAL_CAR,\n" +
            "       ROUND(SUM(KG)/1000, 2) AS TOTAL_TON,\n" +
            "       ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN KG/LOAD_KG*100 ELSE NULL END), 1) AS AVG_LOAD_RATE\n" +
            "FROM (\n" +
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           COALESCE(MAX(PH.TOTAL_KG), ROUND(SUM(SI.QTSHPO * COALESCE(M.NETWGT,0)),1)) AS KG,\n" +
            "           MAX(PH.LOAD_KG) AS LOAD_KG\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI\n" +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    LEFT JOIN KNRAWMS.SKUMA M ON M.SKUKEY = SI.SKUKEY\n" +
            "    LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = SI.STDLNR\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") s";
        Map<String, Object> weekRow = safeQueryForMap(weekSql, periodFrom, periodTo);

        long todayTotal = toLong(todayRow.get("TOTAL"));
        long yestTotal  = toLong(yestRow.get("TOTAL"));
        double growthRate = yestTotal > 0
                ? Math.round((todayTotal - yestTotal) * 1000.0 / yestTotal) / 10.0
                : 0.0;

        // ── [D] 분할 출고 비율 (이번주) — SVBELN 1개가 선적(STKNUM) 2개 이상이면 분할 출고 ──
        //   실집계: 선적완료(STKNUM 채번)된 출고라인을 SVBELN별로 묶어 DISTINCT STKNUM>=2 판정.
        //   제품군 필터는 출고라인 TMS_SHPDI.SKUG05 직접 조건으로 적용(ALL=조건없음).
        String skug05 = resolveSkug05(productGroup);
        String pgfShpdiCond = (skug05 == null) ? "" : " AND TRIM(COALESCE(SI.SKUG05,''))='" + skug05 + "' ";
        String splitSql =
            "SELECT COUNT(*) AS TOTAL_DLV, " +
            "  SUM(CASE WHEN STK_CNT>=2 THEN 1 ELSE 0 END) AS SPLIT_DLV FROM ( " +
            "  SELECT SI.SVBELN, COUNT(DISTINCT SI.STKNUM) AS STK_CNT " +
            "  FROM KNRAWMS.TMS_SHPDI SI JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY=SH.SHPOKY " +
            "  WHERE SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM)<>'' " +
            "    AND SH.RQSHPD>=? AND SH.RQSHPD<=? " +
            "    AND SI.SVBELN IS NOT NULL AND TRIM(SI.SVBELN)<>'' " + pgfShpdiCond +
            "  GROUP BY SI.SVBELN )";
        Map<String, Object> splitRow = safeQueryForMap(splitSql, periodFrom, periodTo);
        long totalDlv = toLong(splitRow.get("TOTAL_DLV"));
        long splitDlv = toLong(splitRow.get("SPLIT_DLV"));
        Double splitRatePct = totalDlv > 0 ? Math.round((double) splitDlv / totalDlv * 1000.0) / 10.0 : null;

        // ── [D] 미출고 건수 — 배차(STDLNR 채번)됐으나 SAP 선적(STKNUM) 미채번 = '선적 대기' ──
        //   [동일 기준 재작성] 다른 지표와 같이 'SI.STDLNR 채번 단위 + SH.RQSHPD 날짜' 기준으로
        //     통일. 그 STDLNR 에 STKNUM 이 하나도 없는(선적생성 전) 배차를 미출고로 집계.
        //     → '배차완료(STKNUM 채번) + 미출고(STKNUM 미채번) = 전체 배차' 정합.
        String notShippedSql =
            "SELECT SUM(CASE WHEN HAS_STKNUM = 0 THEN 1 ELSE 0 END) AS NOT_SHIPPED FROM (\n" +
            "    SELECT SI.STDLNR AS STDLNR,\n" +
            "           MAX(CASE WHEN SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM) <> '' THEN 1 ELSE 0 END) AS HAS_STKNUM\n" +
            "    FROM KNRAWMS.TMS_SHPDI SI JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY\n" +
            "    WHERE SH.RQSHPD >= ? AND SH.RQSHPD <= ?\n" +
            "      AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' '" + pgfShpdi + "\n" +
            "    GROUP BY SI.STDLNR\n" +
            ") s";
        Map<String, Object> nsRow = safeQueryForMap(notShippedSql, periodFrom, periodTo);
        long notShipped = toLong(nsRow.get("NOT_SHIPPED"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("today",       periodTo);
        result.put("periodFrom",  periodFrom);   // [수정] 집계 기준 조회기간(시작)
        result.put("periodTo",    periodTo);     // [수정] 집계 기준 조회기간(끝)
        result.put("todayPending",   toLong(todayRow.get("PENDING")));
        result.put("todayConfirmed", toLong(todayRow.get("CONFIRMED")));
        result.put("todayCancelled", toLong(todayRow.get("CANCELLED")));
        result.put("todayTotal",     todayTotal);
        result.put("todayTon",       todayRow.getOrDefault("TOTAL_TON", 0));
        result.put("yesterdayTotal", yestTotal);
        result.put("growthRate",     growthRate);
        result.put("weekTotalCar",   toLong(weekRow.get("TOTAL_CAR")));
        result.put("weekTotalTon",   weekRow.getOrDefault("TOTAL_TON", 0));
        result.put("weekAvgLoadRate",weekRow.getOrDefault("AVG_LOAD_RATE", 0));
        // [D] 이번주 분할 출고 / 미출고 (실집계)
        result.put("weekSplitTotalDlv", totalDlv);       // 선적완료 납품문서 수
        result.put("weekSplitDlv",      splitDlv);        // 그 중 분할 출고 건수
        result.put("weekSplitRatePct",  splitRatePct);    // 분할 비율(%) — null=집계불가
        result.put("weekNotShipped",    notShipped);      // 확정배차 중 SAP 선적 미채번 건수
        return result;
    }

    // ─────────────────────────────────────────────────────────
    // 유틸
    // ─────────────────────────────────────────────────────────
    private String[] resolveRange(String from, String to, int defaultDays) {
        String end   = (to   != null && !to.isBlank())   ? to.replaceAll("-","")
                                                         : LocalDate.now().format(FMT);
        String start = (from != null && !from.isBlank()) ? from.replaceAll("-","")
                                                         : LocalDate.now().minusDays(defaultDays - 1).format(FMT);
        return new String[]{start, end};
    }

    /** 일자 범위 내 누락된 날짜를 0으로 채워 반환 */
    private List<Map<String, Object>> normalizeDailyRows(
            List<Map<String, Object>> rows, String from, String to) {
        Map<String, Map<String, Object>> byDate = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String d = String.valueOf(r.get("RQSHPD"));
            byDate.put(d, r);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        LocalDate cur = LocalDate.parse(from, FMT);
        LocalDate end = LocalDate.parse(to,   FMT);
        while (!cur.isAfter(end)) {
            String key = cur.format(FMT);
            if (byDate.containsKey(key)) {
                result.add(byDate.get(key));
            } else {
                Map<String, Object> zero = new LinkedHashMap<>();
                zero.put("RQSHPD",        key);
                zero.put("PENDING_CNT",   0);
                zero.put("CONFIRMED_CNT", 0);
                zero.put("TOTAL_CNT",     0);
                result.add(zero);
            }
            cur = cur.plusDays(1);
        }
        return result;
    }

    private Map<String, Object> safeQueryForMap(String sql, Object... args) {
        try {
            List<Map<String, Object>> list = jdbcTemplate.queryForList(sql, args);
            return list.isEmpty() ? Collections.emptyMap() : list.get(0);
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0L; }
    }
}
