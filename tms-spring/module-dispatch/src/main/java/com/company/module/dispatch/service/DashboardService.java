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

    public DashboardService(@Qualifier("tmsJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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
        //  [배차완료 정의] 사용자 확인: (B) SAP 선적생성 완료 = STKNUM 채번 기준.
        //    SAP 선적번호는 TMS_SHPDI.STKNUM 에 기록되므로, 해당 배차(DISPATCH_NO=STDLNR)의
        //    TMS_SHPDI 에 STKNUM 이 채워졌는지로 '선적생성 완료' 를 판정한다.
        //    (기존엔 STATUS='CONFIRMED' 로만 판정 → 선적생성해도 완료율 0% 였음)
        //  · 배차완료(CONFIRMED_CNT) = STKNUM 채번된 배차
        //  · 배차대기(PENDING_CNT)   = STKNUM 미채번 배차
        //  · 삭제는 물리삭제 + STATUS<>'CANCELLED' 로 제외.
        String dailySql =
            "SELECT h.RQSHPD AS RQSHPD,\n" +
            "       SUM(CASE WHEN sc.HAS_STKNUM = 1 THEN 0 ELSE 1 END) AS PENDING_CNT,\n" +
            "       SUM(CASE WHEN sc.HAS_STKNUM = 1 THEN 1 ELSE 0 END) AS CONFIRMED_CNT,\n" +
            "       COUNT(*) AS TOTAL_CNT\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H h\n" +
            "LEFT JOIN (\n" +
            "    SELECT STDLNR, MAX(CASE WHEN STKNUM IS NOT NULL AND TRIM(STKNUM) <> '' THEN 1 ELSE 0 END) AS HAS_STKNUM\n" +
            "    FROM KNRAWMS.TMS_SHPDI WHERE STDLNR IS NOT NULL AND TRIM(STDLNR) <> '' GROUP BY STDLNR\n" +
            ") sc ON sc.STDLNR = h.DISPATCH_NO\n" +
            "WHERE h.RQSHPD >= ? AND h.RQSHPD <= ?\n" +
            "  AND NVL(h.STATUS, 'DRAFT') <> 'CANCELLED'" + pgfH + "\n" +
            "GROUP BY h.RQSHPD\n" +
            "ORDER BY h.RQSHPD";
        List<Map<String, Object>> dailyRows = jdbcTemplate.queryForList(dailySql, range[0], range[1]);

        // 1-2. [출하유형별 차량/물량] 사용자 확정: '출하유형'은 '차량 톤수(CARTYPE)'를 의미한다.
        //   [정정] 직전 변경에서 MATERIAL_TYPE(ROLL/BOARD/OTHER) 기준으로 바꿨으나, 사용자 확인 결과
        //     이 차트의 '출하유형'은 차량 톤수(CARTYPE, 예 '11톤'/'15톤')를 뜻하므로 CARTYPE 기준으로
        //     되돌린다. 프론트 도넛/바차트의 TYPE_LABEL 은 ROLL/BOARD/OTHER 만 매핑하지만, 매핑에
        //     없는 값은 '값 그대로' 표시(라벨 폴백 `?? r.MAT_TYPE`)하므로 톤수가 그대로 노출된다.
        //   CARTYPE 미상(NULL/공백)만 '기타'.
        String typeSql =
            "SELECT\n" +
            "    CASE WHEN CARTYPE IS NULL OR TRIM(CARTYPE) = '' THEN '기타'\n" +
            "         ELSE CARTYPE END AS MAT_TYPE,\n" +
            "    COUNT(*) AS CAR_CNT,\n" +
            "    ROUND(SUM(TOTAL_KG) / 1000, 2) AS TOTAL_TON\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H\n" +
            "WHERE RQSHPD >= ? AND RQSHPD <= ?\n" +
            "  AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'" + pgf + "\n" +
            "GROUP BY\n" +
            "    CASE WHEN CARTYPE IS NULL OR TRIM(CARTYPE) = '' THEN '기타'\n" +
            "         ELSE CARTYPE END\n" +
            "ORDER BY TOTAL_TON DESC";
        List<Map<String, Object>> typeRows = jdbcTemplate.queryForList(typeSql, range[0], range[1]);

        // ── [대시보드진단] 운영 로그로 데이터 실체 직접 확인 (임시) ──────────────────
        //   각 지표가 0/빈값으로 나오는 원인(데이터 없음 vs 쿼리/조인 문제)을 가린다.
        try {
            Long hAll = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE RQSHPD >= ? AND RQSHPD <= ?",
                Long.class, range[0], range[1]);
            Long hNotCancel = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE RQSHPD >= ? AND RQSHPD <= ? "
              + "AND NVL(STATUS,'DRAFT') <> 'CANCELLED'", Long.class, range[0], range[1]);
            Long cartypeFilled = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE RQSHPD >= ? AND RQSHPD <= ? "
              + "AND CARTYPE IS NOT NULL AND TRIM(CARTYPE) <> ''", Long.class, range[0], range[1]);
            Long shpdiStkAll = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE STKNUM IS NOT NULL AND TRIM(STKNUM) <> ''",
                Long.class);
            Long shpdiStkWithStdlnr = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE STKNUM IS NOT NULL AND TRIM(STKNUM) <> '' "
              + "AND STDLNR IS NOT NULL AND TRIM(STDLNR) <> ''", Long.class);
            // [추가진단] STDLNR(배차저장/가선적번호) 채번 행 — 선적목록 '배차완료'는 STDLNR OR STKNUM 기준
            Long shpdiStdlnrAll = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE STDLNR IS NOT NULL AND TRIM(STDLNR) <> ''",
                Long.class);
            Long shpdiAll = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI", Long.class);
            log.info("[대시보드진단] 범위={}~{} | DISPATCH_H 전체={}건, 취소제외={}건, CARTYPE有={}건 "
                   + "| TMS_SHPDI 전체={}건, STDLNR채번={}건, STKNUM채번(전체)={}건, STKNUM+STDLNR={}건 "
                   + "| dailyRows={}건, typeRows={}건",
                   range[0], range[1], hAll, hNotCancel, cartypeFilled,
                   shpdiAll, shpdiStdlnrAll, shpdiStkAll, shpdiStkWithStdlnr,
                   dailyRows.size(), typeRows.size());
            // dailyRows 완료 합계 샘플
            long sumConfirmed = 0, sumPending = 0;
            for (Map<String,Object> r : dailyRows) {
                sumConfirmed += toLong(r.get("CONFIRMED_CNT"));
                sumPending   += toLong(r.get("PENDING_CNT"));
            }
            log.info("[대시보드진단] 일자별 집계합: 완료(STKNUM)={}건, 대기={}건 | typeRows 샘플={}",
                   sumConfirmed, sumPending,
                   typeRows.isEmpty() ? "(없음)" : typeRows.get(0).toString());
        } catch (Exception dex) {
            log.warn("[대시보드진단] 진단 쿼리 실패(무시): {}", dex.getMessage());
        }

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
        // [제품군 필터] 별칭 없는 쿼리용("") 과 h 별칭 쿼리용("h.") 두 가지.
        String pgf  = productGroupFilter(productGroup, "");
        String pgfH = productGroupFilter(productGroup, "h.");

        // 2-1. 차량 적재율 구간 분포
        String loadRateSql =
            "SELECT\n" +
            "    CASE\n" +
            "        WHEN LOAD_KG IS NULL OR LOAD_KG = 0 THEN '데이터없음'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.2  THEN '0~20%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.4  THEN '20~40%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.6  THEN '40~60%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.8  THEN '60~80%'\n" +
            "        ELSE '80~100%'\n" +
            "    END AS RATE_BAND,\n" +
            "    COUNT(*) AS CAR_CNT\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H\n" +
            "WHERE RQSHPD >= ? AND RQSHPD <= ?\n" +
            "  AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'" + pgf + "\n" +
            "GROUP BY\n" +
            "    CASE\n" +
            "        WHEN LOAD_KG IS NULL OR LOAD_KG = 0 THEN '데이터없음'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.2  THEN '0~20%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.4  THEN '20~40%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.6  THEN '40~60%'\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.8  THEN '60~80%'\n" +
            "        ELSE '80~100%'\n" +
            "    END\n" +
            "ORDER BY MIN(CASE\n" +
            "        WHEN LOAD_KG IS NULL OR LOAD_KG = 0 THEN 99\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.2  THEN 1\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.4  THEN 2\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.6  THEN 3\n" +
            "        WHEN TOTAL_KG / LOAD_KG < 0.8  THEN 4\n" +
            "        ELSE 5 END)";
        List<Map<String, Object>> loadRateRows = jdbcTemplate.queryForList(loadRateSql, range[0], range[1]);

        // 2-2. [권역별 물량] 사용자 확인: 납품처(BZPTN_DETAIL)에 등록된 권역(AREA_CD) 기준.
        //   (기존엔 납품처코드 앞2자리라 'P2','10' 같은 코드조각이 권역으로 표시됨 → AREA_CD 조인)
        //   배차헤더 DPTNKY(납품처코드) = BZPTN_DETAIL.PTNRKY 로 조인해 AREA_CD 취득.
        //   납품처당 여러 창고(WAREKY)로 복합키가 나뉠 수 있으므로, 서브쿼리로 PTNRKY별
        //   대표 AREA_CD(MIN) 1건만 뽑아 조인(중복 증식 방지). AREA_CD 미등록은 '미지정'.
        String regionSql =
            "SELECT\n" +
            "    NVL(ba.AREA_CD, '미지정') AS REGION,\n" +
            "    COUNT(*) AS CAR_CNT,\n" +
            "    ROUND(SUM(h.TOTAL_KG) / 1000, 2) AS TOTAL_TON\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H h\n" +
            "LEFT JOIN (\n" +
            "    SELECT PTNRKY, MIN(AREA_CD) AS AREA_CD\n" +
            "    FROM KNRAWMS.BZPTN_DETAIL\n" +
            "    WHERE AREA_CD IS NOT NULL AND TRIM(AREA_CD) <> ''\n" +
            "    GROUP BY PTNRKY\n" +
            ") ba ON ba.PTNRKY = h.DPTNKY\n" +
            "WHERE h.RQSHPD >= ? AND h.RQSHPD <= ?\n" +
            "  AND NVL(h.STATUS, 'DRAFT') <> 'CANCELLED'" + pgfH + "\n" +
            "GROUP BY NVL(ba.AREA_CD, '미지정')\n" +
            "ORDER BY TOTAL_TON DESC\n" +
            "FETCH FIRST 10 ROWS ONLY";
        List<Map<String, Object>> regionRows = jdbcTemplate.queryForList(regionSql, range[0], range[1]);

        // 2-3. 평균 적재효율 (전체/ROLL/BOARD)
        String avgSql =
            "SELECT\n" +
            "    NVL(MATERIAL_TYPE, 'ALL') AS MAT_TYPE,\n" +
            "    COUNT(*) AS CAR_CNT,\n" +
            "    ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS AVG_RATE,\n" +
            "    ROUND(MAX(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS MAX_RATE,\n" +
            "    ROUND(MIN(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS MIN_RATE\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H\n" +
            "WHERE RQSHPD >= ? AND RQSHPD <= ?\n" +
            "  AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'" + pgf + "\n" +
            "GROUP BY ROLLUP(MATERIAL_TYPE)\n" +
            "ORDER BY AVG_RATE DESC NULLS LAST";
        List<Map<String, Object>> avgRows = jdbcTemplate.queryForList(avgSql, range[0], range[1]);

        // 2-4. 차종별 평균 적재율
        String cartypeSql =
            "SELECT\n" +
            "    CARTYPE,\n" +
            "    COUNT(*) AS CAR_CNT,\n" +
            "    ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG / LOAD_KG * 100 ELSE NULL END), 1) AS AVG_RATE\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H\n" +
            "WHERE RQSHPD >= ? AND RQSHPD <= ?\n" +
            "  AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'\n" +
            "  AND CARTYPE IS NOT NULL" + pgf + "\n" +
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
        // [제품군 필터] PS/HL 지정 시 SKUG05 조인 EXISTS 조건. ALL/미지정이면 "".
        //   pgf  : 별칭 없는 쿼리용, pgfH : h 별칭(TMS_PS_DISPATCH_H h) 쿼리용(STKNUM 조인 집계).
        String pgf  = productGroupFilter(productGroup, "");
        String pgfH = productGroupFilter(productGroup, "h.");

        // 선택기간 현황 (배차대기 / 배차완료)
        //  [A안 — 사용자 확정] 배차완료 집계 기준을 'SAP 선적생성(STKNUM 채번)'으로 통일한다.
        //    과거엔 STATUS='CONFIRMED' 로 집계했으나, 배차저장은 항상 STATUS='DRAFT' 로만
        //    INSERT 되고 STATUS 를 'CONFIRMED' 로 올리는 흐름이 거의 없어 KPI 배차완료가 상시 0
        //    이었다. 또한 같은 대시보드의 '운송현황(일자별)' 완료는 이미 STKNUM 기준이라 두 지표가
        //    서로 달랐다. → 운송현황 dailySql 과 '동일한' STKNUM 채번 기준으로 맞춰 일관성 확보.
        //    · 배차완료(CONFIRMED) = 해당 배차(DISPATCH_NO)의 TMS_SHPDI 에 STKNUM 이 채번된 건
        //    · 배차대기(PENDING)   = STKNUM 미채번(선적생성 전) 건
        //  ※ 적용 일자 기준 = RQSHPD(요청 출하일). 삭제(CANCELLED)는 집계 제외.
        String todaySql =
            "SELECT\n" +
            "    SUM(CASE WHEN sc.HAS_STKNUM = 1 THEN 0 ELSE 1 END) AS PENDING,\n" +
            "    SUM(CASE WHEN sc.HAS_STKNUM = 1 THEN 1 ELSE 0 END) AS CONFIRMED,\n" +
            "    0 AS CANCELLED,\n" +
            "    COUNT(*) AS TOTAL,\n" +
            "    ROUND(SUM(h.TOTAL_KG)/1000, 2) AS TOTAL_TON\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H h\n" +
            "LEFT JOIN (\n" +
            "    SELECT STDLNR, MAX(CASE WHEN STKNUM IS NOT NULL AND TRIM(STKNUM) <> '' THEN 1 ELSE 0 END) AS HAS_STKNUM\n" +
            "    FROM KNRAWMS.TMS_SHPDI WHERE STDLNR IS NOT NULL AND TRIM(STDLNR) <> '' GROUP BY STDLNR\n" +
            ") sc ON sc.STDLNR = h.DISPATCH_NO\n" +
            "WHERE h.RQSHPD >= ? AND h.RQSHPD <= ?\n" +
            "  AND NVL(h.STATUS, 'DRAFT') <> 'CANCELLED'" + pgfH;
        Map<String, Object> todayRow = safeQueryForMap(todaySql, periodFrom, periodTo);

        // 직전 동일기간 건수 (증감 비교)
        String yestSql = "SELECT COUNT(*) AS TOTAL FROM KNRAWMS.TMS_PS_DISPATCH_H "
                       + "WHERE RQSHPD >= ? AND RQSHPD <= ? AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'" + pgf;
        Map<String, Object> yestRow = safeQueryForMap(yestSql, prevFrom, prevTo);

        // 기간 합계 (총 차량/톤/평균적재율)
        String weekSql =
            "SELECT COUNT(*) AS TOTAL_CAR,\n" +
            "       ROUND(SUM(TOTAL_KG)/1000, 2) AS TOTAL_TON,\n" +
            "       ROUND(AVG(CASE WHEN LOAD_KG > 0 THEN TOTAL_KG/LOAD_KG*100 ELSE NULL END), 1) AS AVG_LOAD_RATE\n" +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H\n" +
            "WHERE RQSHPD >= ? AND RQSHPD <= ?\n" +
            "  AND NVL(STATUS, 'DRAFT') <> 'CANCELLED'" + pgf;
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

        // ── [D] 미출고 건수 — 배차저장됐으나 SAP 선적(STKNUM) 미채번 = '선적 대기' 배차 ──
        //   [수정 — 사용자 확정] 과거엔 STATUS='CONFIRMED' 전제였으나, 배차저장은 항상
        //     STATUS='DRAFT' 로만 INSERT 되고 CONFIRMED 로 올리는 흐름이 거의 없어 미출고가
        //     상시 0 이었다(배차완료를 STKNUM 기준으로 통일한 것과도 기준이 어긋남).
        //   → 'STKNUM 채번' 기준으로 통일: 배차(CANCELLED 제외) 중 해당 DISPATCH_NO 의
        //     TMS_SHPDI 에 STKNUM 이 하나도 없는(=선적생성 안 된) 건을 미출고로 집계한다.
        //     이로써 '배차완료(STKNUM 채번) + 미출고(STKNUM 미채번) = 전체 배차' 로 정합.
        String notShippedSql =
            "SELECT COUNT(*) AS NOT_SHIPPED FROM KNRAWMS.TMS_PS_DISPATCH_H PH " +
            "WHERE PH.RQSHPD>=? AND PH.RQSHPD<=? AND NVL(PH.STATUS,'DRAFT')<>'CANCELLED' " +
            "  AND NOT EXISTS (SELECT 1 FROM KNRAWMS.TMS_SHPDI SI " +
            "      WHERE SI.STDLNR=PH.DISPATCH_NO AND SI.STKNUM IS NOT NULL AND TRIM(SI.STKNUM)<>'')" + pgf;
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
