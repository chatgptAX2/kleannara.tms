package com.company.module.dispatch.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 출고실적 분석 Service
 *
 * <p>PS배차(최적화)의 배차확정(SAP선적) 탭에서 배차확정되어 최종 SAP 전송이 완료된
 * 출고(납품) 결과를 분석/집계한다. "SAP 전송 완료"의 판정 기준은
 * {@code TMS_SHPDI.STKNUM}(SAP 선적번호)이 실제 채번(공백/NULL 아님)된 출고 라인이다.</p>
 *
 * <p>데이터 소스(Oracle 19C KNRAWMS, 모두 읽기 전용 집계):</p>
 * <ul>
 *   <li>TMS_SHPDI (SI) : 출고문서 아이템 — STKNUM/STDLNR/SVBELN/SKUKEY/DESC01/QTSHPO/UOMKEY</li>
 *   <li>TMS_SHPDH (SH) : 출고문서 헤더   — SHPOKY/RQSHPD(납품일)/DPTNKY(납품처)/SHPMTY(출하유형)</li>
 *   <li>TMS_PS_DISPATCH_H (PH) : 배차 헤더 — CARTYPE(차량 톤수), DISPATCH_NO = SI.STDLNR</li>
 *   <li>SKUMA (M) : 품목 마스터 — NETWGT(단중) → 중량(KG) 산출</li>
 *   <li>BZPTN (CT) : 거래처 — NAME01(납품처명)</li>
 * </ul>
 *
 * <p>기존 기능/화면에 영향을 주지 않는 신규 조회 전용 서비스이다.
 * 기존 {@link DashboardService} 와 동일한 tmsJdbcTemplate 패턴을 따른다.</p>
 */
@Slf4j
@Service
public class ShipAnalysisService {

    private final JdbcTemplate jdbcTemplate;

    public ShipAnalysisService(@Qualifier("tmsJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 저적재 판정 임계값(%) — 이 값 미만 적재율을 '저적재'로 본다. (사용자 확정: 50%)
     *  적재효율 요약(저적재 대수/비율)과 저적재 드릴다운 목록이 '동일 기준'을 쓰도록 상수화. */
    private static final int LOW_LOAD_THRESHOLD = 50;

    // ══════════════════════════════════════════════════════════════
    //  [근본대책] '채번됨(값이 비어있지 않음)' 판정 표준 헬퍼
    //    ─ 적용 범위: 본 서비스(ShipAnalysisService) 내부로 한정. 다른 화면/모듈에는
    //      영향을 주지 않는다(요청사항: 출고실적 분석 외 변동 없도록).
    //    ─ 배경: Oracle 은 '' = NULL 이라 `TRIM(col) <> ''` 는 `col <> NULL` → 항상
    //      UNKNOWN → 모든 행 탈락이라는 함정이 있다. STKNUM/SVBELN 등은 NOT NULL
    //      DEFAULT ' '(공백1칸)으로 저장되므로 '값 있음'은 공백1칸과 다른지로 판정해야 한다.
    //    ─ 이 헬퍼로 판정식을 한 곳에 모아 같은 버그가 재발하지 않도록 한다. 헬퍼가
    //      만들어내는 SQL 문자열은 기존(수정 후) 조건과 '완전히 동일'하다(동작 불변).
    /** {col} 값이 채번(비어있지 않음)되었는지 판정하는 SQL 조각. 예: notEmpty("SI.STKNUM"). */
    private static String notEmpty(String col) {
        return col + " IS NOT NULL AND TRIM(" + col + ") <> ' '";
    }

    /** SAP 전송완료 출고 공통 조인/필터(FROM + WHERE 앞부분). 기간 바인딩 2개(start,end) 사용. */
    private static final String BASE_FROM =
        "FROM KNRAWMS.TMS_SHPDI SI " +
        "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
        "LEFT JOIN KNRAWMS.SKUMA M  ON M.SKUKEY  = SI.SKUKEY " +
        "LEFT JOIN KNRAWMS.BZPTN CT ON CT.PTNRKY = SH.DPTNKY AND CT.PTNRTY = 'CT' " +
        "LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = SI.STDLNR ";

    /** SAP 전송완료(STKNUM 채번) + 기간 필터.
     *  [버그수정] 오라클은 '' = NULL 이라 TRIM(X) <> '' 는 'X <> NULL' → 항상 UNKNOWN →
     *    모든 행 탈락(출고실적 전체 0/데이터없음 증상). STKNUM 은 NOT NULL DEFAULT ' '(공백1칸)
     *    이므로 '채번됨'은 공백1칸과 다른지로 판정한다: <> ' '. (주석과 코드가 반대였던 것을 교정) */
    private static final String SAP_DONE_WHERE =
        "WHERE " + notEmpty("SI.STKNUM") + " " +
        "  AND SH.RQSHPD >= ? AND SH.RQSHPD <= ? ";

    /**
     * 제품군(scope) 필터 SQL 조각 — SAP_DONE_WHERE 뒤에 덧붙인다.
     *  · "PS"/"10" → 판지(SKUG05='10'), "HL"/"20" → 생활(SKUG05='20'),
     *    그 외("ALL"/빈값/미지원) → 전체(필터 없음).
     *  FROM 절이 TMS_SHPDI(SI) 를 포함하므로 SI.SKUG05 를 직접 조건에 사용(바인딩 없음).
     */
    private static String scopeFilter(String scope) {
        String s = scope == null ? "" : scope.trim().toUpperCase();
        switch (s) {
            case "PS": case "10": return "  AND TRIM(COALESCE(SI.SKUG05,'')) = '10' ";
            case "HL": case "20": return "  AND TRIM(COALESCE(SI.SKUG05,'')) = '20' ";
            default:              return "";   // ALL/빈값/미지원 → 전체
        }
    }

    /** 라인 중량(KG) 식 — QTSHPO × NETWGT(단중). */
    private static final String LINE_KG = "SI.QTSHPO * COALESCE(M.NETWGT, 0)";

    // ══════════════════════════════════════════════════════════════
    //  1. 요약 KPI (SAP 전송완료 출고 기준)
    // ══════════════════════════════════════════════════════════════
    public Map<String, Object> getSummary(String dateFrom, String dateTo, String scope) {
        String[] r = resolveRange(dateFrom, dateTo, 30);
        String sql =
            "SELECT " +
            "  COUNT(DISTINCT SI.STKNUM) AS SHIPMENT_CNT, " +      // 선적(출고) 건수
            "  COUNT(DISTINCT SI.SVBELN) AS DELIVERY_CNT, " +      // 납품문서 수
            "  COUNT(DISTINCT SH.DPTNKY) AS PARTNER_CNT, " +       // 납품처 수
            "  COUNT(DISTINCT SH.RQSHPD) AS DAY_CNT, " +           // 출고 일수
            "  ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TOTAL_TON, " + // 총 출고중량(톤)
            "  ROUND(SUM(SI.QTSHPO), 0) AS TOTAL_QTY " +           // 총 출고수량
            BASE_FROM + SAP_DONE_WHERE + scopeFilter(scope);
        Map<String, Object> row = safeQueryForMap(sql, r[0], r[1]);

        long shipmentCnt = toLong(row.get("SHIPMENT_CNT"));
        long dayCnt      = toLong(row.get("DAY_CNT"));
        double totalTon  = toDouble(row.get("TOTAL_TON"));
        double avgPerDay = dayCnt > 0 ? Math.round(totalTon / dayCnt * 10.0) / 10.0 : 0.0;
        // [A] 선적 1건당 평균 출고중량(톤) — 선적 규모 지표(실집계: 총톤 / 선적건수)
        double avgTonPerShip = shipmentCnt > 0 ? Math.round(totalTon / shipmentCnt * 100.0) / 100.0 : 0.0;

        // [C-증감] 직전 '동일 길이' 기간과 비교(전기간 대비 총톤 증감률).
        //   · 현재 구간 길이(일수)를 구해 바로 앞 같은 길이 구간을 산출 → 총톤 비교.
        //   · 데이터가 없는(과거) 구간이면 prevTon=0 → 증감률 null 처리(가상값 금지).
        Double tonChangePct = null;
        double prevTon = 0.0;
        try {
            java.time.LocalDate curFrom = java.time.LocalDate.parse(r[0], FMT);
            java.time.LocalDate curTo   = java.time.LocalDate.parse(r[1], FMT);
            long days = java.time.temporal.ChronoUnit.DAYS.between(curFrom, curTo) + 1;
            String prevTo   = curFrom.minusDays(1).format(FMT);
            String prevFrom = curFrom.minusDays(days).format(FMT);
            String prevSql =
                "SELECT ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TOTAL_TON " +
                BASE_FROM + SAP_DONE_WHERE + scopeFilter(scope);
            Map<String, Object> prevRow = safeQueryForMap(prevSql, prevFrom, prevTo);
            prevTon = toDouble(prevRow.get("TOTAL_TON"));
            if (prevTon > 0) tonChangePct = Math.round((totalTon - prevTon) / prevTon * 1000.0) / 10.0;
        } catch (Exception ignore) { /* 파싱/조회 실패 시 증감 생략(null) */ }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rangeFrom",    r[0]);
        out.put("rangeTo",      r[1]);
        out.put("shipmentCnt",  shipmentCnt);
        out.put("deliveryCnt",  toLong(row.get("DELIVERY_CNT")));
        out.put("partnerCnt",   toLong(row.get("PARTNER_CNT")));
        out.put("dayCnt",       dayCnt);
        out.put("totalTon",     totalTon);
        out.put("totalQty",     toLong(row.get("TOTAL_QTY")));
        out.put("avgTonPerDay", avgPerDay);
        out.put("avgTonPerShip", avgTonPerShip);   // [A] 선적 1건당 평균 톤
        out.put("prevTon",       prevTon);          // [C] 직전 동일기간 총톤
        out.put("tonChangePct",  tonChangePct);     // [C] 전기간 대비 증감률(%) — null=비교불가
        return out;
    }

    // ══════════════════════════════════════════════════════════════
    //  2. 집계 — 지역별 / 톤수별 / 일자별 / 출하유형별
    // ══════════════════════════════════════════════════════════════
    public Map<String, Object> getAggregates(String dateFrom, String dateTo, String scope) {
        String[] r = resolveRange(dateFrom, dateTo, 30);
        String scopeF = scopeFilter(scope);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rangeFrom", r[0]);
        out.put("rangeTo",   r[1]);

        // ── 지역별 출고비율 ──
        //   [기준 통일 — 대시보드 PR#702 와 동일] 과거엔 납품처코드 앞2자리(SUBSTR(DPTNKY,1,2))라
        //     'P2','10' 같은 코드조각이 지역으로 떠 의미가 없었다. 진짜 권역은 납품처 우편번호로
        //     공통코드(CMCDV, CMCDKY='TMS_REGION')에 우편번호 '범위(USARG3~USARG4)'로 매핑돼 있다
        //     (샘플: 46719 → '부산'). BASE_FROM 에 이미 BZPTN CT(PTNRTY='CT') 가 조인돼 있어
        //     CT.POSTCD 로 우편번호를 얻고, 범위에 드는 CDESC2(권역명)를 스칼라 서브쿼리로 구한다.
        //   · POSTCD 미등록/범위밖은 '미지정'.
        String regionExpr =
            "NVL((SELECT MIN(c.CDESC2) FROM KNRAWMS.CMCDV c " +
            "      WHERE c.CMCDKY='TMS_REGION' AND c.USARG3 <= CT.POSTCD AND CT.POSTCD <= c.USARG4), '미지정')";
        String regionSql =
            "SELECT REGION, COUNT(DISTINCT STKNUM) AS SHIP_CNT, ROUND(SUM(LKG)/1000,1) AS TON FROM ( " +
            "  SELECT " + regionExpr + " AS REGION, SI.STKNUM AS STKNUM, " + LINE_KG + " AS LKG " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            ") GROUP BY REGION ORDER BY TON DESC";
        out.put("region", safeQueryList(regionSql, r[0], r[1]));

        // ── 톤수(차량유형)별 출고 비중 ── (배차헤더 CARTYPE)
        String cartypeSql =
            "SELECT NVL(PH.CARTYPE,'미지정') AS CARTYPE, " +
            "  COUNT(DISTINCT SI.STKNUM) AS SHIP_CNT, " +
            "  ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "GROUP BY NVL(PH.CARTYPE,'미지정') ORDER BY TON DESC";
        out.put("cartype", safeQueryList(cartypeSql, r[0], r[1]));

        // ── 일자별 출고량 ── (누락일 0 채움)
        String dailySql =
            "SELECT SH.RQSHPD AS RQSHPD, " +
            "  COUNT(DISTINCT SI.STKNUM) AS SHIP_CNT, " +
            "  ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "GROUP BY SH.RQSHPD ORDER BY SH.RQSHPD";
        out.put("daily", normalizeDaily(safeQueryList(dailySql, r[0], r[1]), r[0], r[1]));

        // ── 출하유형별 분포 ──
        String shpmtySql =
            "SELECT NVL(SH.SHPMTY,'기타') AS SHPMTY, " +
            "  COUNT(DISTINCT SI.STKNUM) AS SHIP_CNT, " +
            "  ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "GROUP BY NVL(SH.SHPMTY,'기타') ORDER BY TON DESC";
        out.put("shpmty", safeQueryList(shpmtySql, r[0], r[1]));

        // ══════════════════════════════════════════════════════════════
        //  [B] 적재효율 분석 — 배차헤더(TMS_PS_DISPATCH_H)의 TOTAL_KG/LOAD_KG 실집계
        //    · 적재율 = TOTAL_KG / LOAD_KG × 100 (LOAD_KG=차량 적재가능중량). LOAD_KG>0 만.
        //    · 출고 라인(SI)과 조인하지 않고, 해당 기간 'SAP 선적완료된 배차'만 대상으로
        //      차종별 집계한다(배차 1건=행 1개라 라인조인 시 중복증식 방지).
        //    · 저적재(LOW_LOAD_THRESHOLD 미만) 차량 비율 → 개선 포인트(합짐/차종 하향 여지) 도출.
        // ══════════════════════════════════════════════════════════════
        // 차종별 적재율: 선적완료(STKNUM 채번)된 배차만. SI→PH 역방향으로 선적완료 배차 식별.
        //   [저적재 기준] 사용자 확정값 50%. 요약/상세 드릴다운과 '동일 기준'으로 통일하기 위해
        //     상수(LOW_LOAD_THRESHOLD)로 관리한다.
        final int LOW = LOW_LOAD_THRESHOLD;   // 저적재 임계(%) = 50
        String loadRateSql =
            "SELECT NVL(PH.CARTYPE,'미지정') AS CARTYPE, " +
            "  COUNT(*) AS CAR_CNT, " +
            "  ROUND(AVG(CASE WHEN PH.LOAD_KG>0 THEN PH.TOTAL_KG/PH.LOAD_KG*100 END),1) AS AVG_RATE, " +
            "  SUM(CASE WHEN PH.LOAD_KG>0 AND PH.TOTAL_KG/PH.LOAD_KG*100 < " + LOW + " THEN 1 ELSE 0 END) AS LOW_CNT " +
            "FROM KNRAWMS.TMS_PS_DISPATCH_H PH " +
            "WHERE PH.RQSHPD >= ? AND PH.RQSHPD <= ? " +
            "  AND NVL(PH.STATUS,'DRAFT') <> 'CANCELLED' " +
            "  AND PH.DISPATCH_NO IN (SELECT DISTINCT STDLNR FROM KNRAWMS.TMS_SHPDI " +
            "        WHERE " + notEmpty("STKNUM") + " AND STDLNR IS NOT NULL) " +
            "  AND PH.CARTYPE IS NOT NULL " +
            "GROUP BY NVL(PH.CARTYPE,'미지정') ORDER BY CAR_CNT DESC";
        List<Map<String, Object>> loadRateRows = safeQueryList(loadRateSql, r[0], r[1]);
        out.put("loadRate", loadRateRows);

        // 전체 적재율 요약(평균/저적재 대수·비율) — 위 결과를 합산(가상값 없이 실측 합산).
        long totCar = 0, totLow = 0; double rateSum = 0; int rateN = 0;
        for (Map<String, Object> m : loadRateRows) {
            long c = toLong(m.get("CAR_CNT")); totCar += c;
            totLow += toLong(m.get("LOW_CNT"));
            Object ar = m.get("AVG_RATE");
            if (ar != null) { rateSum += toDouble(ar) * c; rateN += c; }
        }
        Map<String, Object> loadSummary = new LinkedHashMap<>();
        loadSummary.put("carCnt",      totCar);
        loadSummary.put("avgRate",     rateN > 0 ? Math.round(rateSum / rateN * 10.0) / 10.0 : null);
        loadSummary.put("lowCnt",      totLow);
        loadSummary.put("lowRatePct",  totCar > 0 ? Math.round((double) totLow / totCar * 1000.0) / 10.0 : null);
        loadSummary.put("lowThreshold", LOW);   // 프론트 문구/드릴다운 기준 표시용
        out.put("loadSummary", loadSummary);

        // ── [B-드릴다운] 저적재(LOW% 미만) 배차 상세 목록 ──
        //   "저적재가 어느 선적·납품처인지" 확인용. 적재율 오름차순(가장 낮은 것부터).
        //   차량번호 = 배차단위 PH.NOTE(배차확정 탭과 동일 기준, SHPOKY 단위 폴백 미사용).
        //   SAP선적번호/납품처명은 해당 배차(STDLNR)의 출고라인(SI)·거래처(CT)에서 취득.
        String lowListSql =
            "SELECT * FROM ( " +
            "  SELECT PH.DISPATCH_NO AS STDLNR, " +
            "    NVL(MAX(NULLIF(TRIM(PH.NOTE),' ')), '-') AS CARNO, " +      // 차량번호
            "    NVL(MAX(si.STKNUM), '-') AS STKNUM, " +                       // SAP선적번호
            "    NVL(MAX(si.DPTNM), '-') AS DPTNM, " +                         // 납품처명
            "    NVL(PH.CARTYPE,'미지정') AS CARTYPE, " +                      // 차종(톤수)
            "    ROUND(PH.TOTAL_KG/1000, 2) AS TOTAL_TON, " +                  // 실적재(톤)
            "    ROUND(PH.LOAD_KG/1000, 2)  AS LOAD_TON, " +                   // 최대적재(톤)
            "    ROUND(PH.TOTAL_KG/PH.LOAD_KG*100, 1) AS RATE, " +            // 적재율(%)
            "    MAX(si.RQSHPD) AS RQSHPD " +                                  // 납품요청일
            "  FROM KNRAWMS.TMS_PS_DISPATCH_H PH " +
            "  JOIN ( " +
            "    SELECT SI.STDLNR, MAX(SI.STKNUM) AS STKNUM, " +
            "           MAX(COALESCE(CT.NAME01, SH.DPTNKY)) AS DPTNM, MAX(SH.RQSHPD) AS RQSHPD " +
            "    FROM KNRAWMS.TMS_SHPDI SI " +
            "    JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
            "    LEFT JOIN KNRAWMS.BZPTN CT ON CT.PTNRKY = SH.DPTNKY AND CT.PTNRTY = 'CT' " +
            "    WHERE " + notEmpty("SI.STKNUM") + " AND SI.STDLNR IS NOT NULL AND SI.STDLNR <> ' ' " +
            "    GROUP BY SI.STDLNR " +
            "  ) si ON si.STDLNR = PH.DISPATCH_NO " +
            "  WHERE PH.RQSHPD >= ? AND PH.RQSHPD <= ? " +
            "    AND NVL(PH.STATUS,'DRAFT') <> 'CANCELLED' " +
            "    AND PH.LOAD_KG > 0 AND PH.TOTAL_KG/PH.LOAD_KG*100 < " + LOW + " " +
            "  GROUP BY PH.DISPATCH_NO, PH.CARTYPE, PH.TOTAL_KG, PH.LOAD_KG " +
            "  ORDER BY RATE ASC " +
            ") WHERE ROWNUM <= 100";
        out.put("lowLoadList", safeQueryList(lowListSql, r[0], r[1]));

        // ══════════════════════════════════════════════════════════════
        //  [C] 상위 납품처 Top 10 (톤/선적건수) — 집중도 분석(실집계)
        //    거래처명(BZPTN CT)은 BASE_FROM 에 이미 LEFT JOIN 되어 있어 활용.
        // ══════════════════════════════════════════════════════════════
        String topPartnerSql =
            "SELECT * FROM ( " +
            "  SELECT SH.DPTNKY AS DPTNKY, NVL(MAX(CT.NAME01), SH.DPTNKY) AS PARTNER_NM, " +
            "    COUNT(DISTINCT SI.STKNUM) AS SHIP_CNT, " +
            "    ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "  GROUP BY SH.DPTNKY ORDER BY TON DESC " +
            ") WHERE ROWNUM <= 10";
        out.put("topPartner", safeQueryList(topPartnerSql, r[0], r[1]));

        // ══════════════════════════════════════════════════════════════
        //  [D] 분할 출고 비율 — 같은 SAP 납품문서(SVBELN)가 여러 선적(STKNUM)으로
        //    나뉘어 나간 비율. SVBELN 1개가 STKNUM 2개 이상이면 '분할 출고'로 판정.
        //    (실집계: SVBELN별 DISTINCT STKNUM 개수로 판단 — 가상값 없음)
        //    분할이 잦은 납품처/품목은 포장·발주단위·배차 개선 포인트.
        // ══════════════════════════════════════════════════════════════
        String splitSql =
            "SELECT " +
            "  COUNT(*) AS TOTAL_DLV, " +
            "  SUM(CASE WHEN STK_CNT >= 2 THEN 1 ELSE 0 END) AS SPLIT_DLV " +
            "FROM ( " +
            "  SELECT SI.SVBELN, COUNT(DISTINCT SI.STKNUM) AS STK_CNT " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "    AND " + notEmpty("SI.SVBELN") + " " +
            "  GROUP BY SI.SVBELN " +
            ")";
        Map<String, Object> splitRow = safeQueryForMap(splitSql, r[0], r[1]);
        long totalDlv = toLong(splitRow.get("TOTAL_DLV"));
        long splitDlv = toLong(splitRow.get("SPLIT_DLV"));
        Map<String, Object> splitSummary = new LinkedHashMap<>();
        splitSummary.put("totalDlv",    totalDlv);
        splitSummary.put("splitDlv",    splitDlv);
        splitSummary.put("splitRatePct", totalDlv > 0 ? Math.round((double) splitDlv / totalDlv * 1000.0) / 10.0 : null);
        out.put("splitSummary", splitSummary);

        return out;
    }

    // ══════════════════════════════════════════════════════════════
    //  3. 예측(디지털 트윈) — 빈도 분석 + 이동평균 기반 다음날 출고량 예측
    // ══════════════════════════════════════════════════════════════
    public Map<String, Object> getForecast(String dateFrom, String dateTo, String scope) {
        String[] r = resolveRange(dateFrom, dateTo, 30);
        String scopeF = scopeFilter(scope);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rangeFrom", r[0]);
        out.put("rangeTo",   r[1]);

        // ── 차량(톤수)별 출고 빈도 — 선적 건수/총중량/점유율 ──
        String carFreqSql =
            "SELECT NVL(PH.CARTYPE,'미지정') AS CARTYPE, " +
            "  COUNT(DISTINCT SI.STKNUM) AS SHIP_CNT, " +
            "  ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "GROUP BY NVL(PH.CARTYPE,'미지정') ORDER BY SHIP_CNT DESC";
        out.put("vehicleFreq", safeQueryList(carFreqSql, r[0], r[1]));

        // ── 품목별 출고 빈도 (상위 15) — 출고라인 수/총수량/총중량 ──
        String itemFreqSql =
            "SELECT * FROM ( " +
            "  SELECT SI.SKUKEY AS SKUKEY, MAX(SI.DESC01) AS DESC01, " +
            "    COUNT(*) AS LINE_CNT, ROUND(SUM(SI.QTSHPO),0) AS QTY, " +
            "    ROUND(SUM(" + LINE_KG + ")/1000, 1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "  GROUP BY SI.SKUKEY ORDER BY LINE_CNT DESC " +
            ") WHERE ROWNUM <= 15";
        out.put("itemFreq", safeQueryList(itemFreqSql, r[0], r[1]));

        // ── 요일별 평균 출고량(톤) — 주간 패턴(디지털 트윈 기반) ──
        //   TO_CHAR(..,'D') : 1=일 … 7=토 (NLS 무관하게 요일 숫자 산출 위해 보정)
        String dowSql =
            "SELECT DOW, ROUND(AVG(TON),1) AS AVG_TON, COUNT(*) AS DAYS FROM ( " +
            "  SELECT SH.RQSHPD AS RQSHPD, " +
            "    TO_CHAR(TO_DATE(SH.RQSHPD,'YYYYMMDD'),'D') AS DOW, " +
            "    SUM(" + LINE_KG + ")/1000 AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "  GROUP BY SH.RQSHPD, TO_CHAR(TO_DATE(SH.RQSHPD,'YYYYMMDD'),'D') " +
            ") GROUP BY DOW ORDER BY DOW";
        out.put("dowAvg", safeQueryList(dowSql, r[0], r[1]));

        // ── 일자별 출고량(톤) 시계열 → 이동평균 예측 ──
        String dailySql =
            "SELECT SH.RQSHPD AS RQSHPD, ROUND(SUM(" + LINE_KG + ")/1000,1) AS TON " +
            BASE_FROM + SAP_DONE_WHERE + scopeF +
            "GROUP BY SH.RQSHPD ORDER BY SH.RQSHPD";
        List<Map<String, Object>> daily = normalizeDaily(safeQueryList(dailySql, r[0], r[1]), r[0], r[1]);
        out.put("daily", daily);
        out.put("forecast", buildForecast(daily, 7));   // 향후 7일 예측

        return out;
    }

    /**
     * [개선] 요일 계절성(seasonality) + 추세 반영 출고량 예측.
     *
     * <p>업무 참고용 정확도를 높이기 위해 과거의 '간단 이동평균'을 아래로 개선했다:</p>
     * <ol>
     *   <li><b>출고일만으로 베이스라인 산출</b> — 출고가 없는 날(주말·휴무, TON=0)이
     *       평균을 끌어내려 과소예측하던 왜곡을 제거(0 인 날은 기준선 계산에서 제외).</li>
     *   <li><b>요일별 계수(seasonality)</b> — 각 요일의 '출고일 평균'을 전체 '출고일 평균'으로
     *       나눈 계수를 구해, 예측일의 요일 패턴(월~금 많고 주말 적음 등)을 반영.
     *       출고가 한 번도 없던 요일은 계수 0 → 그 요일은 0 에 가깝게 예측.</li>
     *   <li><b>추세(선형회귀 기울기)</b> — 출고일 시계열에 최소제곱 회귀로 완만한 증감 추세를
     *       반영(외삽 과열 방지 계수 0.5 유지).</li>
     * </ol>
     * <p>예측값 = (베이스라인 + 추세보정) × 해당요일계수, 음수는 0 으로 절삭.
     *    데이터가 적어 요일계수를 못 구하면(출고일 &lt; 3) 과거 방식(이동평균+추세)으로 폴백.</p>
     */
    private List<Map<String, Object>> buildForecast(List<Map<String, Object>> daily, int days) {
        List<Map<String, Object>> fc = new ArrayList<>();
        if (daily == null || daily.isEmpty()) return fc;

        // ── 0) 마지막 실적일(예측 시작 기준) ──
        String lastDate = String.valueOf(daily.get(daily.size() - 1).get("RQSHPD"));
        LocalDate lastD;
        try { lastD = LocalDate.parse(lastDate, FMT); }
        catch (Exception e) { lastD = LocalDate.now(); }

        // ── 1) 출고일(TON>0)만 추출 — 베이스라인/추세 왜곡 방지 ──
        List<Double> shipTons = new ArrayList<>();      // 출고일 톤
        List<Integer> shipIdx = new ArrayList<>();      // 전체 시계열 내 인덱스(추세 회귀용 x)
        // 요일별 합계/건수(요일 계수용). 1=월 … 7=일 (ISO) 로 통일.
        double[] dowSum = new double[8];
        int[]    dowCnt = new int[8];
        for (int i = 0; i < daily.size(); i++) {
            double ton = toDouble(daily.get(i).get("TON"));
            if (ton <= 0) continue;                      // 출고 없는 날 제외
            shipTons.add(ton);
            shipIdx.add(i);
            try {
                int dow = LocalDate.parse(String.valueOf(daily.get(i).get("RQSHPD")), FMT)
                              .getDayOfWeek().getValue();   // 1=월 … 7=일
                dowSum[dow] += ton; dowCnt[dow]++;
            } catch (Exception ignore) { /* 날짜 파싱 실패 시 요일 집계 생략 */ }
        }

        // ── 2) 베이스라인 = 최근 출고일들의 평균(최대 10 출고일) ──
        int n = shipTons.size();
        if (n == 0) return fc;                           // 출고 전무 → 예측 불가(빈 결과)
        int w = Math.min(10, n);
        double base = 0.0;
        for (int i = n - w; i < n; i++) base += shipTons.get(i);
        base /= w;

        // ── 3) 추세 = 출고일 시계열의 최소제곱 회귀 기울기(완만 반영) ──
        double slope = 0.0;
        if (n >= 2) {
            double mx = 0, my = 0;
            for (int i = 0; i < n; i++) { mx += shipIdx.get(i); my += shipTons.get(i); }
            mx /= n; my /= n;
            double num = 0, den = 0;
            for (int i = 0; i < n; i++) {
                double dx = shipIdx.get(i) - mx;
                num += dx * (shipTons.get(i) - my);
                den += dx * dx;
            }
            if (den > 0) slope = num / den;              // 인덱스(일) 1당 톤 변화
        }

        // ── 4) 요일 계수 = 요일평균 / 전체출고일평균 (seasonality) ──
        //   출고일 전체 평균(요일 무관)
        double allAvg = 0.0; for (double t : shipTons) allAvg += t; allAvg /= n;
        double[] dowFactor = new double[8];
        boolean useSeasonality = n >= 3 && allAvg > 0;    // 데이터 적으면 폴백
        if (useSeasonality) {
            for (int d = 1; d <= 7; d++) {
                dowFactor[d] = (dowCnt[d] > 0) ? (dowSum[d] / dowCnt[d]) / allAvg : 0.0;
                // 과도한 튐 방지(0 ~ 2.0 clamp): 특정 요일 한두건이 과대 반영되는 것 억제
                if (dowFactor[d] > 2.0) dowFactor[d] = 2.0;
            }
        }

        // ── 4-1) 예측 밴드용 변동성(표준편차 σ) ──
        //   [신뢰구간] 과거 '출고일 실적'이 그 요일 기대값(base×요일계수) 대비 얼마나
        //     흩어졌는지(잔차)로 σ 를 구한다. 요일 패턴을 반영한 잔차라 밴드가 과대하지 않다.
        //     계절성 미사용(폴백) 시에는 출고일 톤의 단순 표준편차를 사용.
        //   80% 신뢰구간 → z=1.2816. 예측이 멀어질수록 불확실성이 커지므로 √(단계) 로 소폭 확대.
        double sigma = 0.0;
        if (n >= 2) {
            double ss = 0.0;
            for (int i = 0; i < n; i++) {
                double expected;
                if (useSeasonality) {
                    int dw = 0;
                    try { dw = LocalDate.parse(String.valueOf(daily.get(shipIdx.get(i)).get("RQSHPD")), FMT)
                                   .getDayOfWeek().getValue(); } catch (Exception ignore) {}
                    expected = (dw >= 1 && dw <= 7) ? base * dowFactor[dw] : allAvg;
                } else {
                    expected = allAvg;
                }
                double resid = shipTons.get(i) - expected;
                ss += resid * resid;
            }
            sigma = Math.sqrt(ss / (n - 1));              // 표본 표준편차
        }
        final double Z80 = 1.2816;                        // 80% 양측 신뢰구간 z 값

        // ── 5) 향후 days 일 예측 (+ 80% 신뢰구간 밴드) ──
        LocalDate cur = lastD;
        for (int i = 1; i <= days; i++) {
            cur = cur.plusDays(1);
            // 추세 보정은 과열 방지 위해 0.5 계수(기존 정책 유지)
            double trended = base + slope * i * 0.5;
            double factor = 1.0;
            if (useSeasonality) {
                int dow = cur.getDayOfWeek().getValue();  // 1=월 … 7=일
                factor = dowFactor[dow];
            }
            double pred = trended * factor;               // 요일 패턴 반영(폴백 시 factor=1)
            if (pred < 0) pred = 0;

            // 밴드폭: σ × z × 요일계수 × √단계(멀수록 소폭 확대). 출고 없는 요일(factor=0)은 밴드도 0.
            double half = sigma * Z80 * factor * Math.sqrt(i);
            double lower = pred - half; if (lower < 0) lower = 0;
            double upper = pred + half;

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("RQSHPD",    cur.format(FMT));
            m.put("TON",       Math.round(pred  * 10.0) / 10.0);
            m.put("TON_LOWER", Math.round(lower * 10.0) / 10.0);   // 80% 신뢰 하한
            m.put("TON_UPPER", Math.round(upper * 10.0) / 10.0);   // 80% 신뢰 상한
            m.put("FORECAST",  true);
            fc.add(m);
        }
        return fc;
    }

    // ══════════════════════════════════════════════════════════════
    //  유틸
    // ══════════════════════════════════════════════════════════════
    private String[] resolveRange(String from, String to, int defaultDays) {
        String end   = (to   != null && !to.isBlank())   ? to.replaceAll("-", "")
                                                         : LocalDate.now().format(FMT);
        String start = (from != null && !from.isBlank()) ? from.replaceAll("-", "")
                                                         : LocalDate.now().minusDays(defaultDays - 1).format(FMT);
        return new String[]{start, end};
    }

    /** 일자 범위 내 누락 날짜를 TON=0, SHIP_CNT=0 으로 채워 반환. */
    private List<Map<String, Object>> normalizeDaily(List<Map<String, Object>> rows, String from, String to) {
        Map<String, Map<String, Object>> byDate = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) byDate.put(String.valueOf(r.get("RQSHPD")), r);
        List<Map<String, Object>> result = new ArrayList<>();
        LocalDate cur, end;
        try { cur = LocalDate.parse(from, FMT); end = LocalDate.parse(to, FMT); }
        catch (Exception e) { return rows; }
        // 너무 긴 범위(>120일)는 그대로 반환(0 채움 비용 방지)
        if (cur.plusDays(120).isBefore(end)) return rows;
        while (!cur.isAfter(end)) {
            String key = cur.format(FMT);
            if (byDate.containsKey(key)) {
                result.add(byDate.get(key));
            } else {
                Map<String, Object> zero = new LinkedHashMap<>();
                zero.put("RQSHPD",   key);
                zero.put("SHIP_CNT", 0);
                zero.put("TON",      0);
                result.add(zero);
            }
            cur = cur.plusDays(1);
        }
        return result;
    }

    private List<Map<String, Object>> safeQueryList(String sql, Object... args) {
        try { return jdbcTemplate.queryForList(sql, args); }
        catch (Exception e) {
            log.warn("[ShipAnalysis] query failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, Object> safeQueryForMap(String sql, Object... args) {
        try {
            List<Map<String, Object>> list = jdbcTemplate.queryForList(sql, args);
            return list.isEmpty() ? Collections.emptyMap() : list.get(0);
        } catch (Exception e) {
            log.warn("[ShipAnalysis] query(map) failed: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private long toLong(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0L; }
    }

    private double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return 0.0; }
    }
}
