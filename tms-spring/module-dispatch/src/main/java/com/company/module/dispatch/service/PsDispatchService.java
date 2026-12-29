package com.company.module.dispatch.service;

import com.company.module.dispatch.dto.*;
import com.company.module.dispatch.entity.PsDispatchH;
import com.company.module.dispatch.entity.PsDispatchI;
import com.company.module.dispatch.repository.PsDispatchHRepository;
import com.company.module.dispatch.repository.PsDispatchIRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * PS배차 서비스
 * Flask: api_ps_dispatch_search / api_ps_dispatch_save / api_ps_dispatch_list
 *        / api_ps_dispatch_confirm 대응
 *
 * ■ DataSource 라우팅
 *   - em     (wmsPU, Oracle KNRAWMS): TMS_SHPDI, TMS_SHPDH, BZPTN, CMCDV, SKUMA, RECDI
 *   - tmsEm  (tmsPU, Oracle KNRAWMS): TMS_PS_DISPATCH_H, TMS_PS_DISPATCH_D, TMS_DS_VEHICLE
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, transactionManager = "tmsTransactionManager")
public class PsDispatchService {

    private final PsDispatchHRepository dispatchHRepo;
    private final PsDispatchIRepository dispatchIRepo;

    /** Oracle WMS — KNRAWMS.TMS_SHPDI / TMS_SHPDH / BZPTN / CMCDV / SKUMA / RECDI */
    @PersistenceContext(unitName = "wmsPU")
    private EntityManager em;

    /** Oracle KNRAWMS TMS — TMS_PS_DISPATCH_H / TMS_PS_DISPATCH_D / TMS_DS_VEHICLE */
    @PersistenceContext(unitName = "tmsPU")
    private EntityManager tmsEm;

    // ──────────────────────────────────────────────────────────────────────────
    // SKUKEY 파싱 헬퍼 (Flask _ps_* 함수 Java 포팅)
    // ──────────────────────────────────────────────────────────────────────────

    // ★ 인치 판별 코드 — AutoDispatchService.INCH12/INCH3 및 프론트(PSOP_INCH12/PSOP_INCH3)와 동일하게 통일.
    //   과거 세트(s12/p12/...)에는 sr1 등 실제 원지 코드가 누락되어 인치 미표시 버그 발생 → 정본 세트로 교체.
    private static final Set<String> INCH12_CODES = Set.of(
        "a11","ab1","ag1","am1","111","s11","i11","k11","sm1",
        "s12","i12","k12","a12",
        "st1","su1","sh1","ks1","kc1");
    private static final Set<String> INCH3_CODES  = Set.of(
        "ar1","ae1","aj1","al1","sr1","ir1","rw1",
        "s72","i72","s32","s31","sp2","sz2","sc2",
        "sn1","sy2","b42","b41","s51","l41",
        "ra1","rp1","rs1","rg1");

    private String psGetInch(String skukey) {
        if (skukey == null || skukey.length() < 5) return "";
        String m = skukey.toLowerCase().substring(2, 5);
        if (INCH12_CODES.contains(m)) return "12인치";
        if (INCH3_CODES.contains(m))  return "3인치";
        return "";
    }

    private String psGetGrm(String skukey) {
        try {
            int g = Integer.parseInt(skukey.substring(5, 8));
            return g >= 300 ? "GE300" : "LT300";
        } catch (Exception e) {
            return "LT300";
        }
    }

    private boolean psIsRoll(String skukey) {
        if (skukey == null || skukey.length() < 17) return false;
        if (!"-".equals(skukey.substring(8, 9))) return false;
        return "0000".equals(skukey.substring(13, 17));
    }

    private boolean psIsBoard(String skukey) {
        if (skukey == null || skukey.length() < 17) return false;
        if (!"-".equals(skukey.substring(8, 9))) return false;
        String lp = skukey.substring(13, 17);
        return !"0000".equals(lp) && lp.chars().allMatch(Character::isDigit);
    }

    /** (gsm, width_mm) 파싱 – SKUKEY[5:8], SKUKEY[9:13] */
    private int[] psParseSkukeyDims(String skukey) {
        if (skukey == null || skukey.length() < 17) return null;
        try {
            int gsm = Integer.parseInt(skukey.substring(5, 8));
            int w   = Integer.parseInt(skukey.substring(9, 13));
            return new int[]{gsm, w};
        } catch (Exception e) { return null; }
    }

    /** (width_mm, length_mm) 파싱 – 판지 전용 */
    private int[] psParseboardDims(String skukey) {
        if (skukey == null || skukey.length() < 17) return null;
        if (!"-".equals(skukey.substring(8, 9))) return null;
        try {
            int w = Integer.parseInt(skukey.substring(9, 13));
            int l = Integer.parseInt(skukey.substring(13, 17));
            return new int[]{w, l};
        } catch (Exception e) { return null; }
    }

    private double psCalcRollCbmPerRoll(int gsm, int widthMm, double rollSingleKg) {
        // 직경 계산: D = sqrt(4 * 총면적 / (π × 지폭)) 단위 mm
        // 총면적(m²) = rollSingleKg / (gsm/1e6)
        double areaMm2 = (rollSingleKg / (gsm / 1_000_000.0));
        double dMm = Math.sqrt(4.0 * areaMm2 / (Math.PI * widthMm));
        double rM  = (dMm / 2.0) / 1000.0;
        double wM  = widthMm / 1000.0;
        return Math.round(Math.PI * rM * rM * wM * 10000.0) / 10000.0;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 배차번호 채번 (Flask _ps_next_dispatch_no)
    // MariaDB TMS_PS_DISPATCH_H 에서 채번 → tmsTransactionManager
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public String nextDispatchNo(String yyyymmdd) {
        String dt = yyyymmdd == null ? "" : yyyymmdd.replace("-", "");
        String yymmdd = dt.length() == 8 ? dt.substring(2) : (dt.length() >= 6 ? dt.substring(dt.length() - 6) : dt);
        String prefix = yymmdd;
        Optional<String> maxOpt = dispatchHRepo.findMaxDispatchNoByPrefix(prefix);
        // ★[버그수정 — 1000번째 채번 충돌] 과거엔 length()==10 + substring(6,9)(3자리 고정)로
        //   파싱해, 하루 배차가 1000건을 넘으면(예:2608061000T, 11자리) 조건 불충족→seq=1 리셋→
        //   이미 존재하는 번호를 재채번→UK_PS_DISPATCH_H_NO 위반(저장 실패)이 발생했다.
        //   → 접두(yymmdd) 제거 + 끝 'T' 제거한 '가운데 숫자부'를 자릿수 무관하게 파싱한다.
        //   (MAX 조회도 숫자 기준으로 수정됨 → '999T>1000T' 문자열 역전 문제 동시 해소)
        int seq = 1;
        if (maxOpt.isPresent() && maxOpt.get() != null) {
            String mx = maxOpt.get().trim();
            if (mx.startsWith(yymmdd) && mx.endsWith("T") && mx.length() > yymmdd.length() + 1) {
                String mid = mx.substring(yymmdd.length(), mx.length() - 1);   // 가운데 숫자부(자릿수 무관)
                try { seq = Integer.parseInt(mid) + 1; }
                catch (Exception ignored) {}
            }
        }
        // %03d 는 '최소 3자리'이므로 seq>=1000 이면 자동으로 4자리(1000)로 확장된다.
        return String.format("%s%03dT", yymmdd, seq);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 납품문서 검색 (Flask api_ps_dispatch_search)
    // Oracle WMS: TMS_SHPDI, TMS_SHPDH, BZPTN, CMCDV, SKUMA, RECDI → em(wmsPU)
    //
    // ■ 동적 WHERE 설계 (소프트파싱용 '? IS NULL OR ...' 고정조건 제거)
    //   기존에는 Shared Pool 재사용(소프트파싱)을 위해 모든 조건을
    //   (? IS NULL OR col ...) 형태로 항상 SQL 에 포함했으나,
    //   이 방식은 불필요한 OR 조건 평가로 옵티마이저가 인덱스를 제대로 타지 못해
    //   실제 조회 성능이 저하됐다.
    //   → 값이 존재하는 필터만 WHERE 절에 동적으로 추가하고, 값은 바인드 변수(?)로
    //     전달하여 실행계획이 실제 조건에 맞게 최적화되도록 한다.
    // ──────────────────────────────────────────────────────────────────────────

    // ──────────────────────────────────────────────────────────────────────────
    // [UNION 재설계] 납품문서 검색 = A(원본 TMS_SHPDI) UNION ALL B(TEMP 분할조각 가상행)
    //   · 배경: 자동배차 '미리보기'는 1개 원본문서를 여러 차량으로 분할한 '조각' 수만큼
    //     노출되지만, 임시저장(TEMP)은 TMS_SHPDI 에 분할행을 만들지 않으므로(가선적 할당 전),
    //     조회 목록에는 원본 1행만 보여 '미리보기 59 ↔ 저장(공유목록) 52' 불일치가 발생했다.
    //   · 해결: 조회 SQL 단계에서 TEMP 분할조각(TMS_PS_DISPATCH_D, STATUS='TEMP',
    //     ORG_SHPOKY<>' ')을 '가상 납품문서 행'으로 UNION ALL 하여 분할된 만큼 노출한다.
    //     (Java 후처리가 아닌 DB-side UNION → 여러 TMS 사용자가 동일 결과를 보장받는다.)
    //   · 중복 방지: A측은 'TEMP 분할된 원본(SHPOKY,SHPOIT)'을 NOT EXISTS 로 제외한다
    //     (원본 1행 + 조각 N행 = 원본 중복 노출 방지). DRAFT/확정 배차는 이미 실제 TMS_SHPDI
    //     분할행이 존재하므로 TEMP 만 대상으로 한다(이중 카운트 방지).
    //   · 가상행 키: SHPOIT 는 TEMP_D 에 저장된 임시 SHPOIT(900001 등) 를 그대로 사용한다.
    //
    //   [래핑 구조]  SELECT * FROM ( A  UNION ALL  B ) t  WHERE <동적필터>  ORDER BY <t.*>
    //     · 고정조건(WAREKY/SKUG05/STATIT/STATDO/수량>0)은 A/B '내부' WHERE 에 둔다.
    //       (WAREKY 는 SELECT 29컬럼에 없으므로 바깥에서 참조 불가 → 내부 바인딩 필수)
    //     · 가변필터(날짜·납품처·SVBELN·SHPMTY)는 바깥 래퍼에서 't.*'(SELECT 별칭)로 1회 적용.
    //     · ORDER BY 도 바깥 별칭(t.RQSHPD, t.DPTNKY, t.SHPOKY, t.SHPOIT)으로 변경.
    //   [바인딩 순서] A내부(WAREKY,SKUG05) → B내부(WAREKY,SKUG05) → 바깥 가변필터.
    // ──────────────────────────────────────────────────────────────────────────

    // (A) 원본 납품문서 조회 SELECT/FROM/JOIN 베이스 (내부 고정 WHERE 포함, 바깥 래핑용)
    private static final String SEARCH_DOCS_BASE_SQL =
        "SELECT * FROM (" +
        "SELECT i.SHPOKY, i.SHPOIT, i.SKUKEY, i.DESC01," +
        "       TRIM(COALESCE(i.SVBELN,'')) AS SVBELN," +
        "       i.UOMKEY," +
        // QTSHPO 납품수량: PS(판지'10' 등)는 i.QTSHPO 그대로, HL(생활'20')은 i.QTYORG(주문수량) 값을 사용.
        "       CASE WHEN TRIM(COALESCE(i.SKUG05,''))='20'" +
        "            THEN CAST(COALESCE(i.QTYORG,0) AS NUMBER(18,4))" +
        "            ELSE CAST(COALESCE(i.QTSHPO,0) AS NUMBER(18,4)) END AS QTSHPO," +
        "       TRIM(COALESCE(i.SKUG05,'')) AS SKUG05," +
        "       h.DPTNKY," +
        "       TRIM(COALESCE(b.NAME01,'')) AS DPTNM," +
        "       h.DOCDAT, h.RQSHPD, h.SHPMTY," +
        "       TRIM(COALESCE(c.CDESC1,'')) AS SHPMTY_NM," +
        "       COALESCE(m.GRSWGT, 0) AS GRSWGT," +
        "       TRIM(COALESCE(i.LOTA03,'')) AS LOTA03," +
        // ── [원지 롤수 정확도] UNIT_WEIGHT = 원지 1롤 단중 ──────────────
        //   기존 MAX(QTYRCV) 는 같은 SKU 의 여러 입고건 중 최댓값(여러 롤 합산분)을
        //   잡아 1롤 단중을 과대평가(예:6380kg) → 롤수 과소산정(3롤→1롤) 버그.
        //   출고예정정보 PLT당개수(PLT_PER_UNIT) 와 '동일 패턴'으로 정정:
        //   RECDI 최근 입고 1건(LOTA01/LOTA02 일치, STATIT='FRV', RECVKY 최신).
        //   로트 불일치 시 최신 입고 1건으로 폴백(그래도 없으면 0 → 프론트 fallback).
        "       COALESCE(" +
        "         (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "           WHERE rd.SKUKEY = i.SKUKEY AND rd.STATIT = 'FRV'" +
        "             AND rd.LOTA01 = i.LOTA01 AND rd.LOTA02 = i.LOTA02)," +
        "         (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "           WHERE rd.SKUKEY = i.SKUKEY AND rd.STATIT = 'FRV')," +
        "         0) AS UNIT_WEIGHT," +
        "       TRIM(COALESCE(i.SPOSNR,'')) AS SPOSNR," +
        // 연동구분: DESC02='OFFLINE'=미연동(테스트), 'ONLINE'=연동, 그 외/공백=기존
        "       TRIM(COALESCE(i.DESC02,'')) AS TMS_LINK_YN," +
        // ── 배차완료 정보(STDLNR/STKNUM)를 메인 SELECT 에 직접 포함 ──
        //   STDLNR(가선적번호)/STKNUM(SAP선적번호)은 동일 TMS_SHPDI(i) 행의 컬럼이므로
        //   별도 배차완료 조회(loadDispatchedKeys, IN 절 반복 바인딩) 없이 한 번에 읽는다.
        //   ★[증상2-방식B-1] SAP 납품분할 '신규행'은 i.STDLNR 이 공백(미배차)으로 남아
        //     좌측 목록에 '미작업'처럼 보인다. 이 신규행은 TMS_PS_DISPATCH_SPLIT 에
        //     (NEW_SVBELN/NEW_SPOSNR) 로 등록되어 있고, 매핑행 s.STDLNR 이 실제 가선적번호다.
        //     → i.STDLNR 공백이면 매핑 STDLNR 을 '승계'해 배차상태로 표시한다(배차상태 통일).
        //     (분할 원본행은 아래 NOT EXISTS 로 목록에서 제외 → 중복 해소)
        "       COALESCE(NULLIF(TRIM(COALESCE(i.STDLNR,'')),'')," +
        "                (SELECT MAX(TRIM(sp.STDLNR)) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp" +
        "                  WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN)" +
        // ★[SPOSNR 매칭 제거 — 다중품목 분할 미배차 수정] 과거 'AND NEW_SPOSNR=i.SPOSNR' 는
        //   다중품목(SPOSNR 000010/000020/000030) 납품문서가 SAP 분할될 때, WMS 가 신규문서를
        //   TMS_SHPDI 에 INSERT 하며 SPOSNR 을 '재부여'(예: 매핑 NEW_SPOSNR=000020 인데 실제
        //   TMS_SHPDI 행은 SPOSNR=000010)해, SPOSNR 매칭이 어긋나 STDLNR 을 승계 못 받고
        //   신규문서가 '미배차'로 노출됐다(실DB 확정: 066496 매핑=000020, TMS_SHPDI=000010 →
        //   SPOSNR포함=공백 / SPOSNR제외=2608061049T). SAP 분할 신규문서는 '1 SVBELN=1 문서'로
        //   유니크하고 매핑도 NEW_SVBELN 당 1건이므로, SVBELN 단독 매칭이 정확하고 안전하다
        //   (원본 숨김 PR#745 가 동일 논리로 ORG_SPOSNR 조건을 제거한 것과 대칭).
        "                    AND TRIM(COALESCE(sp.NEW_SVBELN,'')) <> TRIM(COALESCE(sp.ORG_SVBELN,''))" +
        // ★[Oracle 빈문자열=NULL 버그 수정] 과거 'AND TRIM(COALESCE(sp.STDLNR,'')) <> '''' 는
        //   Oracle 이 빈 문자열('')을 NULL 로 취급 → 'X <> NULL' = UNKNOWN(거짓) 이 되어
        //   STDLNR 이 '260806958T' 처럼 멀쩡히 있어도 이 조건이 '항상 거짓'이 되었다.
        //   그 결과 SAP 분할 신규행(i.STDLNR 공백)의 PENDING 매핑 STDLNR 을 '전혀 승계하지 못해'
        //   신규행이 '미배차'로 노출되는 좌/우 집계 불일치(8건)가 발생했다(DUAL 실측:
        //   TRIM('260806958T') <> '' → N, IS NOT NULL → Y, LENGTH>0 → Y 로 확정).
        //   → 'IS NOT NULL AND LENGTH(TRIM(...))>0' 로 교정해 '값 있음'을 정확히 판정한다.
        "                    AND sp.STDLNR IS NOT NULL AND LENGTH(TRIM(sp.STDLNR)) > 0" +
        // 배차삭제 후 번호가 재사용되면 옛 매핑이 남으므로, 현재 배차상세에 담긴 문서만 승계한다.
        "                    AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D md" +
        "                          JOIN KNRAWMS.TMS_PS_DISPATCH_H mh ON mh.DISPATCH_NO = md.DISPATCH_NO" +
        "                         WHERE md.DISPATCH_NO = TRIM(sp.STDLNR)" +
        "                           AND TRIM(md.SVBELN) = TRIM(sp.NEW_SVBELN)" +
        "                           AND COALESCE(mh.STATUS,' ') NOT IN ('CANCELLED','TEMP'))))" +
        "         AS STDLNR," +
        "       TRIM(COALESCE(i.STKNUM,'')) AS STKNUM," +
        // ── [3D 일치] 적재뷰(3D) 계산 필드를 sapItems(배차확정 탭) 와 '동일 산식'으로 제공 ──
        //   배차저장 前(자동배차 items=이 search 결과)과 저장 後(sapItems)의 3D 입력을 맞춰
        //   원지/판지 배치가 일치하도록 추가. ★ 인덱스 밀림 방지를 위해 SELECT 맨 끝에 배치
        //   (r[21]=KG_WEIGHT, r[22]=SOK_PER_R, r[23]=PLT_PER_UNIT, r[24]=THICKNESS).
        //     · KG_WEIGHT : QTSHPO×NETWGT (원지 롤수·판지 totalKg)
        //     · SOK_PER_R : 1R당 SOK 환산계수(MEASI, 판지 속단위)
        //     · PLT_PER_UNIT : 판지(SKUG05='10') RECDI 최근입고 QTYRCV(LOTA 일치, STATIT='FRV')
        //     · THICKNESS : TMS_THICKNESS(µm) — 판지 1단(1PLT) 높이 산출
        "       ROUND(i.QTSHPO * COALESCE(m.NETWGT,0), 1) AS KG_WEIGHT," +
        "       COALESCE((SELECT ME.QTAUOM FROM KNRAWMS.MEASI ME" +
        "                  WHERE ME.WAREKY=h.WAREKY AND ME.MEASKY=i.MEASKY" +
        "                    AND ME.UOMKEY='SOK' AND ROWNUM=1), 0) AS SOK_PER_R," +
        "       CASE WHEN i.SKUG05='10' THEN" +
        "            COALESCE((SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "                       WHERE rd.SKUKEY = i.SKUKEY" +
        "                         AND rd.STATIT = 'FRV'" +
        "                         AND rd.LOTA01 = i.LOTA01" +
        "                         AND rd.LOTA02 = i.LOTA02" +
        // [PLT당개수 신뢰도] 730일 이내 입고건만 사용 — 오래된 입고(단위변경/이상치) 혼입 방지
        "                         AND rd.CREDAT >= TO_CHAR(SYSDATE-730,'YYYYMMDD')), 0)" +
        "            WHEN i.SKUG05='20' THEN" +
        "            COALESCE((SELECT CASE WHEN COALESCE(MBX.QTPUOM,0)=0 THEN 0" +
        "                                  ELSE MPA.QTPUOM / MBX.QTPUOM END" +
        "                        FROM KNRAWMS.MEASI MPA" +
        "                        JOIN KNRAWMS.MEASI MBX" +
        "                          ON MBX.WAREKY=MPA.WAREKY AND MBX.MEASKY=MPA.MEASKY AND MBX.UOMKEY='BOX'" +
        "                       WHERE MPA.WAREKY=h.WAREKY AND MPA.MEASKY=i.SKUKEY AND MPA.UOMKEY='PAL'" +
        "                         AND ROWNUM=1), 0)" +
        "            ELSE 0 END AS PLT_PER_UNIT," +
        "       COALESCE((SELECT CASE WHEN REGEXP_LIKE(TRIM(CV.CDESC1),'^[0-9]+(\\.[0-9]+)?$')" +
        "                             THEN TO_NUMBER(TRIM(CV.CDESC1)) ELSE 0 END" +
        "                  FROM KNRAWMS.CMCDV CV" +
        "                  WHERE CV.CMCDKY='TMS_THICKNESS'" +
        "                    AND CV.CMCDVL=SUBSTR(i.SKUKEY,3,6)" +
        "                    AND ROWNUM=1), 0) AS THICKNESS," +
        // [HL 전용] 납품수량(PLT)(ORD_PLTQTY): 제품군 '생활'(SKUG05='20')만 SZF_GET_CONVERT_QTY 로 PAL 환산.
        //   그 외 제품군(판지'10' 등 PS)은 NULL → 기존 PS 배차 조회/데이터 무영향.
        "       CASE WHEN TRIM(COALESCE(i.SKUG05,''))='20'" +
        "            THEN TRIM(KNRAWMS.SZF_GET_CONVERT_QTY(h.WAREKY, i.SKUKEY, i.QTYORG, i.UOMKEY, 'PAL'))" +
        "            ELSE NULL END AS ORD_PLTQTY," +
        // ── [PR-B 고정차량 조회 — 배차단위] 차량번호 및 고정차량 여부(VHCMA.FIX_YN) ──
        //   ★ 차량번호는 '배차(STDLNR) 단위'로 저장된 TMS_PS_DISPATCH_H.NOTE 에서 가져온다.
        //     (기존 TMS_SHPDH.CARNO=SHPOKY 단위는 같은 납품처가 여러 배차로 나뉠 때 번져서,
        //      1.4톤 배차에 18톤 고정차량번호가 조회되는 버그가 있었음 → 배차단위로 교체)
        //   · pd.NOTE(차량번호)를 이 납품문서의 가선적번호(i.STDLNR)로 조인해 가져오고,
        //     그 차량번호로 VHCMA 를 조인해 FIX_YN 을 얻는다. 매칭 없으면 공백(무영향).
        //     · r[26]=CARNO, r[27]=FIX_YN
        //   [PR-B22] 폴백 제거 — 오직 '배차단위' pd.NOTE 만 사용한다(h.CARNO 폴백 완전 제거).
        //     이유: h.CARNO 는 SHPOKY(납품문서) 단위라, 같은 납품처가 1.4톤+18톤 등 여러 배차로
        //     나뉘면 1.4톤 배차(고정차량 미배정이 정상)에도 h.CARNO 폴백으로 18톤 차량번호가
        //     번져(bleed) 중복 표시됐다(PR#525/#526 폴백의 부작용 재발). pd.NOTE 는 배차 1건당
        //     1행이라 번짐이 원천 차단된다. 레거시(NOTE 공백) 배차는 재배차 시 NOTE 가 채워지며 정상화.
        "       TRIM(COALESCE(pd.NOTE,'')) AS CARNO," +
        // [PR-D 고정차량 영구저장] 고정여부는 '저장값(pd.FIX_YN)' 을 우선 사용한다.
        //   · 배차저장 시 TMS_PS_DISPATCH_H.FIX_YN 에 기록된 Y/N 이 1차 소스(수기 고정차량도 유지됨).
        //   · 저장값이 공백/없음(레거시 배차)일 때만 기존 VHCMA 조인값(vh.FIX_YN)으로 폴백.
        "       CASE WHEN TRIM(COALESCE(pd.FIX_YN,'')) IN ('Y','N') THEN TRIM(pd.FIX_YN)" +
        "            ELSE TRIM(COALESCE(vh.FIX_YN,'')) END AS FIX_YN," +
        // [배차차단 색구분] 배차단위 저장값(pd.BLOCKED_YN) 그대로 반환 — 'Y' 이면 프런트 목록에서 해당 납품처 행을 색표시.
        //   저장 없음/레거시 배차는 NULL → COALESCE 로 'N' 처리(무영향).
        "       TRIM(COALESCE(pd.BLOCKED_YN,'N')) AS BLOCKED_YN," +
        // ── [요청: TEMP 배정분도 '배차(임시#)' 표시] TEMP_NO (r[29], SELECT 맨 끝) ──────────
        //   자동배차 미리보기(saveTempDispatch)는 TMS_PS_DISPATCH_H(STATUS='TEMP')+D 만 INSERT 하고
        //   TMS_SHPDI.STDLNR(가선적번호)은 '배차저장(확정)' 때만 채번한다(현 설계). 따라서 자동배차만
        //   한 TEMP 배정분은 i.STDLNR 공백 → 과거엔 '미배차'로 보였다.
        //   → 이 납품문서(SHPOKY/SHPOIT)가 TEMP 배차에 '배정'돼 있으면 그 임시배차번호(DISPATCH_NO)를
        //     TEMP_NO 로 반환해, 프런트가 '배차' 상태 + 가선적번호 자리에 '임시#번호'로 표시하게 한다.
        //     (A측 원본행은 통짜 TEMP 배정분 식별 — d.SHPOKY/SHPOIT 또는 d.ORG_SHPOKY/ORG_SHPOIT 매칭)
        "       (SELECT MAX(dht.DISPATCH_NO) FROM KNRAWMS.TMS_PS_DISPATCH_D dt" +
        "         JOIN KNRAWMS.TMS_PS_DISPATCH_H dht" +
        "           ON dht.DISPATCH_NO = dt.DISPATCH_NO AND dht.STATUS = 'TEMP'" +
        "        WHERE (dt.SHPOKY = i.SHPOKY AND dt.SHPOIT = i.SHPOIT)" +
        "           OR (dt.ORG_SHPOKY = i.SHPOKY AND dt.ORG_SHPOIT = i.SHPOIT" +
        "               AND TRIM(COALESCE(dt.ORG_SHPOKY,'')) <> ' ')) AS TEMP_NO" +
        " FROM KNRAWMS.TMS_SHPDI i" +
        " JOIN KNRAWMS.TMS_SHPDH h ON i.SHPOKY = h.SHPOKY" +
        " LEFT JOIN KNRAWMS.BZPTN b ON b.PTNRKY = h.DPTNKY AND b.PTNRTY = 'CT'" +
        " LEFT JOIN KNRAWMS.CMCDV c ON c.CMCDKY = 'TASOTY' AND c.CMCDVL = h.SHPMTY" +
        " LEFT JOIN KNRAWMS.SKUMA m ON m.SKUKEY = i.SKUKEY" +
        // ★[증상2-방식B-1] 차량정보(CARNO/FIX_YN/BLOCKED_YN) 조인을 '승계 STDLNR' 기준으로.
        //   · 원본행: i.STDLNR 그대로.
        //   · SAP 신규 분할행: i.STDLNR 공백 → 매핑(TMS_PS_DISPATCH_SPLIT.NEW_*)의 STDLNR 로 승계.
        //   동일 승계식을 pd 조인에 재사용해 신규행에도 차량번호/고정/차단 정보가 채워지도록 한다.
        " LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H pd" +
        "   ON pd.DISPATCH_NO = COALESCE(NULLIF(TRIM(COALESCE(i.STDLNR,'')),'')," +
        "        (SELECT MAX(TRIM(sp2.STDLNR)) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp2" +
        "          WHERE TRIM(sp2.NEW_SVBELN)=TRIM(i.SVBELN)" +
        // ★[SPOSNR 매칭 제거 — 위 STDLNR 승계식(L229)과 동일 교정] pd(차량정보) 조인의 승계 STDLNR
        //   계산도 다중품목 분할 시 SPOSNR 재부여로 매칭이 어긋나 차량번호/고정/차단 정보가 안 채워졌다.
        //   신규 SVBELN 은 유니크하므로 SVBELN 단독 매칭이 정확·안전(동일 논리 대칭 적용).
        "            AND TRIM(COALESCE(sp2.NEW_SVBELN,'')) <> TRIM(COALESCE(sp2.ORG_SVBELN,''))" +
        // ★[Oracle 빈문자열=NULL 버그 수정] 위 STDLNR 승계식(L231)과 동일한 교정.
        //   pd(차량정보) 조인의 승계 STDLNR 계산도 '<> '''' 가 항상 UNKNOWN(거짓)이 되어
        //   신규 분할행에 차량번호/고정/차단 정보가 안 채워졌다. 동일하게 'IS NOT NULL + LENGTH>0' 로 교정.
        "            AND sp2.STDLNR IS NOT NULL AND LENGTH(TRIM(sp2.STDLNR)) > 0" +
        // 배차삭제 후 번호가 재사용되면 옛 매핑이 남으므로, 현재 배차상세에 담긴 문서만 승계한다.
        "                    AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D md" +
        "                          JOIN KNRAWMS.TMS_PS_DISPATCH_H mh ON mh.DISPATCH_NO = md.DISPATCH_NO" +
        "                         WHERE md.DISPATCH_NO = TRIM(sp2.STDLNR)" +
        "                           AND TRIM(md.SVBELN) = TRIM(sp2.NEW_SVBELN)" +
        "                           AND COALESCE(mh.STATUS,' ') NOT IN ('CANCELLED','TEMP'))))" +
        // [PR-B22] VHCMA 조인도 pd.NOTE(배차단위)로만 매칭 → bleed 원천 차단. NOTE 공백이면 조인 대상 없음(FIX_YN 공백).
        " LEFT JOIN KNRAWMS.VHCMA vh ON TRIM(vh.VEHICLE_NO) = TRIM(pd.NOTE)" +
        "       AND TRIM(COALESCE(pd.NOTE,'')) <> ''" +
        // ── A측 내부 고정 WHERE (WAREKY/SKUG05 바인딩 + 취소/수량 제외) ──────────────
        //   · WAREKY 는 SELECT 29컬럼에 없으므로 바깥 래퍼에서 참조 불가 → 내부에서 바인딩.
        //   · 가변필터(날짜·납품처·SVBELN·SHPMTY)는 바깥 래퍼에서 적용(여기 포함하지 않음).
        " WHERE h.WAREKY = ? AND i.SKUG05 = ?" +
        "   AND i.STATIT NOT IN ('FCO', 'FCN')" +
        "   AND h.STATDO <> 'OCN'" +
        "   AND (CASE WHEN TRIM(COALESCE(i.SKUG05,''))='20'" +
        "             THEN COALESCE(i.QTYORG,0)" +
        "             ELSE COALESCE(i.QTSHPO,0) END) > 0" +
        // ── [UNION 중복방지] TEMP 로 분할된 '원본(SHPOKY,SHPOIT)' 은 A측에서 제외 ──────
        //   원본 1행 + 조각 N행 동시 노출(이중 카운트) 방지. STATUS='TEMP' 만 대상
        //   (DRAFT/확정은 이미 실제 TMS_SHPDI 분할행 존재 → 이중 제외 금지).
        //   Oracle 공백트랩: ORG_SHPOKY 는 NOT NULL DEFAULT ' ' 이므로 '값 있음'은 <> ' '.
        "   AND NOT EXISTS (" +
        "       SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D d" +
        "        JOIN KNRAWMS.TMS_PS_DISPATCH_H dh" +
        "          ON dh.DISPATCH_NO = d.DISPATCH_NO AND dh.STATUS = 'TEMP'" +
        "        WHERE d.ORG_SHPOKY = i.SHPOKY AND d.ORG_SHPOIT = i.SHPOIT" +
        "          AND TRIM(COALESCE(d.ORG_SHPOKY,'')) <> ' ')" +
        // ── [증상2-방식B-1] SAP 납품분할된 '원본행' 제외 ──────────────────────────
        //   SAP 납품분할이 일어나면 TMS_PS_DISPATCH_SPLIT 에 (ORG_SVBELN/ORG_SPOSNR)=원본,
        //   (NEW_SVBELN/NEW_SPOSNR)=신규 매핑이 생기고, 실제 유효 납품문서는 '신규행'이다.
        //   그런데 원본행(i.SVBELN=ORG_SVBELN)이 TMS_SHPDI 에 아직 살아있으면
        //   (원본행=배차됨) + (신규행=미배차)가 '동시 노출'되어 목록이 중복된다(사용자 보고).
        //   → 매핑에 원본(ORG)으로 등록된 TMS_SHPDI 행은 A측에서 제외한다(신규행만 남겨 배차상태 승계).
        //   · ORG≠NEW(자기참조 제외) 매핑만 대상. ORG_SVBELN(SAP 납품문서번호) 단독 매칭(Oracle 공백안전 TRIM).
        //   ★[버그수정 — 중복 25건 노출] 과거엔 'AND sp.ORG_SPOSNR = i.SPOSNR' 조건을 함께 걸었으나,
        //     로컬 분할(splitTmsShpdiRow)이 1개 원본 SVBELN 을 여러 SHPOIT 행으로 복제하면서
        //     각 행의 i.SPOSNR 과 매핑의 ORG_SPOSNR 이 N:M 으로 어긋나, 원본행 일부가 숨겨지지 않고
        //     SAP 신규행과 '동시 노출'되는 중복이 발생했다(쿼리 실증: ORG_STILL_SHOWN=25건).
        //     분할 원본 SVBELN 은 '그 SVBELN 전체가 신규문서로 대체된 원본'이므로, SPOSNR 무관하게
        //     해당 ORG_SVBELN 의 모든 물리행을 숨기는 것이 정확하다 → ORG_SPOSNR 조건 제거.
        //     (SVBELN=SAP 납품문서번호, 분할 신규문서는 1 SVBELN=1 문서로 유니크 → 안전)
        "   AND NOT EXISTS (" +
        "       SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp" +
        "        WHERE TRIM(sp.ORG_SVBELN) = TRIM(i.SVBELN)" +
        "          AND TRIM(COALESCE(sp.ORG_SVBELN,'')) <> ''" +
        "          AND TRIM(COALESCE(sp.NEW_SVBELN,'')) <> TRIM(COALESCE(sp.ORG_SVBELN,'')))" +
        // ── [좌/우 2 차이 수정] 'D가 신규 SVBELN으로 대체했는데 TMS_SHPDI는 구원본인 분할조각' 제외 ──
        //   SAP 납품분할 후 흐름: TMS_PS_DISPATCH_D.SVBELN 은 신규(066676)로 갱신되지만
        //   TMS_SHPDI.SVBELN 은 구원본(066669)으로 미갱신 → 같은 물리조각(SHPOKY+SHPOIT)이
        //   좌측(SHPDI기반)엔 066669로, WMS가 신규 SHPOKY로 INSERT한 066676도 노출 = 중복(사용자 보고).
        //   → D가 '같은 조각(SHPOKY+SHPOIT)'을 '다른(신규) SVBELN'으로 들고 있으면 구원본 SHPDI행을 숨긴다.
        //   ★안전장치(PR#756 revert 교훈): 아래 조건으로 '유효 잔량문서/전량이관분'은 보존.
        //     · i.STDLNR 존재(가선적 승계된 조각)만 대상 → 미승계 신규행은 영향 없음.
        //     · d.IS_SPLIT=1 (분할조각만).
        //     · d.SVBELN <> i.SVBELN (D가 신규로 대체한 경우만). 전량이관분은 D.SVBELN=구원본이라
        //       이 조건에 안 걸려 '보존'된다(= 066669 9R 유효분 생존). ← PR#756과 결정적 차이.
        //   실증(안전성 SQL): 정확히 5건(066531/566/633/646/669)만 매칭 → 전부 중복행, 9R·정상건 미포함.
        "   AND NOT EXISTS (" +
        "       SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D d" +
        "        WHERE TRIM(TO_CHAR(d.SHPOKY)) = TRIM(TO_CHAR(i.SHPOKY))" +
        "          AND TRIM(TO_CHAR(d.SHPOIT)) = TRIM(TO_CHAR(i.SHPOIT))" +
        "          AND d.IS_SPLIT = 1" +
        "          AND i.STDLNR IS NOT NULL AND LENGTH(TRIM(i.STDLNR)) > 0" +
        "          AND TRIM(COALESCE(d.SVBELN,'')) <> TRIM(COALESCE(i.SVBELN,''))" +
        "          AND LENGTH(TRIM(COALESCE(d.SVBELN,''))) > 0)" +
        // ── (B) TEMP 분할조각 → 가상 납품문서 행 (원본 i 속성 상속 + 조각 SHPOIT/수량) ──
        //   · FROM TMS_PS_DISPATCH_D d (STATUS='TEMP', ORG_SHPOKY<>' ') → 원본 TMS_SHPDI i 조인.
        //   · A측과 '동일 29컬럼·동일 별칭·동일 순서'. 단 SHPOIT/QTSHPO/KG_WEIGHT 는 조각값.
        //     - SHPOIT : d.SHPOIT (TEMP 임시 SHPOIT 900001 등 그대로)
        //     - QTSHPO : d.QTSHPO (조각 수량; HL'20'도 TEMP_D 저장값 그대로 사용)
        //     - KG_WEIGHT(r21) : d.QTSHPO × NETWGT (조각 수량 기준)
        //   · STDLNR/STKNUM/CARNO/FIX_YN/BLOCKED_YN : TEMP(가선적 할당 전)이므로 공백/기본값.
        " UNION ALL " +
        "SELECT i.SHPOKY, d.SHPOIT, i.SKUKEY, i.DESC01," +
        "       TRIM(COALESCE(i.SVBELN,'')) AS SVBELN," +
        "       i.UOMKEY," +
        "       CAST(COALESCE(d.QTSHPO,0) AS NUMBER(18,4)) AS QTSHPO," +
        "       TRIM(COALESCE(i.SKUG05,'')) AS SKUG05," +
        "       h.DPTNKY," +
        "       TRIM(COALESCE(b.NAME01,'')) AS DPTNM," +
        "       h.DOCDAT, h.RQSHPD, h.SHPMTY," +
        "       TRIM(COALESCE(c.CDESC1,'')) AS SHPMTY_NM," +
        "       COALESCE(m.GRSWGT, 0) AS GRSWGT," +
        "       TRIM(COALESCE(i.LOTA03,'')) AS LOTA03," +
        "       COALESCE(" +
        "         (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "           WHERE rd.SKUKEY = i.SKUKEY AND rd.STATIT = 'FRV'" +
        "             AND rd.LOTA01 = i.LOTA01 AND rd.LOTA02 = i.LOTA02)," +
        "         (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "           WHERE rd.SKUKEY = i.SKUKEY AND rd.STATIT = 'FRV')," +
        "         0) AS UNIT_WEIGHT," +
        "       TRIM(COALESCE(i.SPOSNR,'')) AS SPOSNR," +
        "       TRIM(COALESCE(i.DESC02,'')) AS TMS_LINK_YN," +
        // TEMP 가상행: 가선적번호(STDLNR)/SAP선적번호(STKNUM) 미할당 → 공백(미배차로 표시)
        "       '' AS STDLNR," +
        "       '' AS STKNUM," +
        // KG_WEIGHT : 조각 수량(d.QTSHPO) × NETWGT
        "       ROUND(COALESCE(d.QTSHPO,0) * COALESCE(m.NETWGT,0), 1) AS KG_WEIGHT," +
        "       COALESCE((SELECT ME.QTAUOM FROM KNRAWMS.MEASI ME" +
        "                  WHERE ME.WAREKY=h.WAREKY AND ME.MEASKY=i.MEASKY" +
        "                    AND ME.UOMKEY='SOK' AND ROWNUM=1), 0) AS SOK_PER_R," +
        "       CASE WHEN i.SKUG05='10' THEN" +
        "            COALESCE((SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd" +
        "                       WHERE rd.SKUKEY = i.SKUKEY" +
        "                         AND rd.STATIT = 'FRV'" +
        "                         AND rd.LOTA01 = i.LOTA01" +
        "                         AND rd.LOTA02 = i.LOTA02" +
        "                         AND rd.CREDAT >= TO_CHAR(SYSDATE-730,'YYYYMMDD')), 0)" +
        "            WHEN i.SKUG05='20' THEN" +
        "            COALESCE((SELECT CASE WHEN COALESCE(MBX.QTPUOM,0)=0 THEN 0" +
        "                                  ELSE MPA.QTPUOM / MBX.QTPUOM END" +
        "                        FROM KNRAWMS.MEASI MPA" +
        "                        JOIN KNRAWMS.MEASI MBX" +
        "                          ON MBX.WAREKY=MPA.WAREKY AND MBX.MEASKY=MPA.MEASKY AND MBX.UOMKEY='BOX'" +
        "                       WHERE MPA.WAREKY=h.WAREKY AND MPA.MEASKY=i.SKUKEY AND MPA.UOMKEY='PAL'" +
        "                         AND ROWNUM=1), 0)" +
        "            ELSE 0 END AS PLT_PER_UNIT," +
        "       COALESCE((SELECT CASE WHEN REGEXP_LIKE(TRIM(CV.CDESC1),'^[0-9]+(\\.[0-9]+)?$')" +
        "                             THEN TO_NUMBER(TRIM(CV.CDESC1)) ELSE 0 END" +
        "                  FROM KNRAWMS.CMCDV CV" +
        "                  WHERE CV.CMCDKY='TMS_THICKNESS'" +
        "                    AND CV.CMCDVL=SUBSTR(i.SKUKEY,3,6)" +
        "                    AND ROWNUM=1), 0) AS THICKNESS," +
        // ORD_PLTQTY(HL 전용): 조각 수량 기준으로 PAL 환산(생활'20'만, 그 외 NULL)
        "       CASE WHEN TRIM(COALESCE(i.SKUG05,''))='20'" +
        "            THEN TRIM(KNRAWMS.SZF_GET_CONVERT_QTY(h.WAREKY, i.SKUKEY, d.QTSHPO, i.UOMKEY, 'PAL'))" +
        "            ELSE NULL END AS ORD_PLTQTY," +
        // TEMP 가상행: 차량번호/고정여부/차단여부 미확정 → 공백/기본값
        "       '' AS CARNO," +
        "       '' AS FIX_YN," +
        "       'N' AS BLOCKED_YN," +
        // [요청: TEMP 배정분도 '배차(임시#)' 표시] TEMP_NO (r[29]) — B측은 이미 TEMP 헤더(dh) 조인됨 → DISPATCH_NO 직접 사용
        "       dh.DISPATCH_NO AS TEMP_NO" +
        " FROM KNRAWMS.TMS_PS_DISPATCH_D d" +
        " JOIN KNRAWMS.TMS_PS_DISPATCH_H dh" +
        "   ON dh.DISPATCH_NO = d.DISPATCH_NO AND dh.STATUS = 'TEMP'" +
        " JOIN KNRAWMS.TMS_SHPDI i ON i.SHPOKY = d.ORG_SHPOKY AND i.SHPOIT = d.ORG_SHPOIT" +
        " JOIN KNRAWMS.TMS_SHPDH h ON i.SHPOKY = h.SHPOKY" +
        " LEFT JOIN KNRAWMS.BZPTN b ON b.PTNRKY = h.DPTNKY AND b.PTNRTY = 'CT'" +
        " LEFT JOIN KNRAWMS.CMCDV c ON c.CMCDKY = 'TASOTY' AND c.CMCDVL = h.SHPMTY" +
        " LEFT JOIN KNRAWMS.SKUMA m ON m.SKUKEY = i.SKUKEY" +
        // B측 내부 고정 WHERE (WAREKY/SKUG05 바인딩 + 조각 식별 + 취소/수량 제외)
        " WHERE h.WAREKY = ? AND i.SKUG05 = ?" +
        "   AND TRIM(COALESCE(d.ORG_SHPOKY,'')) <> ' '" +
        "   AND i.STATIT NOT IN ('FCO', 'FCN')" +
        "   AND h.STATDO <> 'OCN'" +
        "   AND COALESCE(d.QTSHPO,0) > 0" +
        ") t";

    // 바깥 래퍼 컬럼 별칭(SELECT 별칭) 기준 정렬.
    //   (A/B 를 서브쿼리로 감싸면 바깥에서 h./i. 원본 별칭을 참조할 수 없으므로 t.* 로 변경)
    private static final String SEARCH_DOCS_ORDER_BY =
        " ORDER BY t.RQSHPD, t.DPTNKY, t.SHPOKY, t.SHPOIT";

    // ──────────────────────────────────────────────────────────────────────────
    // 납품문서 검색 (Flask api_ps_dispatch_search)
    // Oracle WMS: TMS_SHPDI, TMS_SHPDH, BZPTN, CMCDV, SKUMA, RECDI → em(wmsPU)
    // ──────────────────────────────────────────────────────────────────────────
    public List<PsDispatchDocResponse> searchDocs(PsDispatchSearchRequest req) {
        String dateFrom  = req.normalizedDateFrom();
        String dateTo    = req.normalizedDateTo();
        String dptnky    = req.getDptnky();
        String shpoky    = req.getShpoky();
        List<String> shpmtyList = req.getShpmty();
        String dispStat  = req.getStatus() == null ? "all" : req.getStatus();

        // ── [PR-1 지연 승계 진단 — SELECT 만, UPDATE 없음] ───────────────────────────
        //   [배경] SAP 납품분할 후 WMS 가 신규 분할문서(SVBELN_O)를 TMS_SHPDI 에 '비동기' INSERT
        //     하는데, 그 신규행은 STDLNR(가선적번호)이 공백이라 납품문서목록에서 '미배차'로 뜬다.
        //     분할 응답 시점(updateTmsSplitDocNo)엔 신규행이 아직 없어 거기서 STDLNR 을 못 준다.
        //     → 분할 응답 시 TMS_PS_DISPATCH_SPLIT 에 매핑(NEW_SVBELN/NEW_SPOSNR→STDLNR, PENDING)을
        //       저장해 두고, 납품문서목록 조회(여기) 시점에 'WMS 가 이미 넣은 신규행'을 찾아
        //       STDLNR 을 지연 승계한다.
        //   [PR-1] 이번엔 '실제 승계(UPDATE)'는 하지 않고, 매핑과 WMS 신규행이 정확히 1:1 로
        //     잡히는지 '진단 SELECT 로그'만 남긴다. 운영 로그로 매칭 정확성 검증 후 PR-2 에서
        //     실제 STDLNR 부여 UPDATE 를 추가한다. (지난 PR#685 의 성급한 UPDATE 로 인한 배차
        //     소실 재발 방지 — 조회만 하므로 데이터 변경/위험 0)
        try {
            // PENDING 매핑 × TMS_SHPDI 신규행(SVBELN=NEW_SVBELN, SPOSNR=NEW_SPOSNR, STDLNR 공백) 조인.
            //   → 승계 대상이 되는 (매핑, 실제행) 쌍을 몇 건 찾는지, 어떤 가선적으로 줄지 로그.
            @SuppressWarnings("unchecked")
            List<Object[]> diagRows = tmsEm.createNativeQuery(
                "SELECT s.NEW_SVBELN, s.NEW_SPOSNR, s.STDLNR, " +
                "       COUNT(i.SHPOKY) AS MATCH_CNT " +
                "  FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT s " +
                "  LEFT JOIN KNRAWMS.TMS_SHPDI i " +
                "    ON i.SVBELN = s.NEW_SVBELN " +
                "   AND i.SPOSNR = s.NEW_SPOSNR " +
                "   AND (i.STDLNR IS NULL OR TRIM(i.STDLNR) = '') " +
                "   AND i.STATIT NOT IN ('FCO','FCN') " +
                " WHERE s.STATUS = 'PENDING' " +
                "   AND TRIM(COALESCE(s.STDLNR,'')) <> '' " +
                " GROUP BY s.NEW_SVBELN, s.NEW_SPOSNR, s.STDLNR " +
                " ORDER BY s.NEW_SVBELN")
                .getResultList();
            int pendingCnt = diagRows.size();
            int matched = 0, unmatched = 0;
            StringBuilder sb = new StringBuilder();
            for (Object[] r : diagRows) {
                String newSvbeln = str(r[0]);
                String newSposnr = str(r[1]);
                String stdlnr    = str(r[2]);
                long   cnt       = r[3] == null ? 0L : ((Number) r[3]).longValue();
                if (cnt > 0) matched++; else unmatched++;
                if (sb.length() < 2000) {
                    sb.append("{NEW_SVBELN=").append(newSvbeln)
                      .append(",SPOSNR=").append(newSposnr)
                      .append(",STDLNR=").append(stdlnr)
                      .append(",WMS신규행=").append(cnt).append("} ");
                }
            }
            log.info("[배차진단-지연승계] PENDING 매핑 {}건 中 WMS신규행 매칭 {}건 / 미도착 {}건 "
                    + "(PR-1 진단전용, UPDATE 미실행). 상세: {}",
                    pendingCnt, matched, unmatched, sb.toString().trim());
        } catch (Exception dex) {
            log.warn("[배차진단-지연승계] 진단 SELECT 실패(무시, 조회 흐름 유지): {}", dex.getMessage());
        }

        // ── [증상2 진단 — SAP 신규행 '미배차 노출' / 원본행 '중복 노출' 실측] (SELECT 전용, UPDATE 없음) ──
        //   [목적] '분할 가선적 납품문서가 실제 생성 납품문서로 대체 안 됨(실제 문서가 미배차로 존재)' 증상을
        //     조회 로직(searchDocs 승계/숨김) 기준으로 '지금' 몇 건이 그러한지 핀포인트한다.
        //   · NEW_SHOWN_NO_STDLNR : SAP 신규행(NEW_SVBELN)이 TMS_SHPDI 에 살아있는데 i.STDLNR 공백이고,
        //       매핑으로도 STDLNR 승계가 안 돼(= 승계 서브쿼리 0건) 화면에 '미배차'로 뜨는 신규행 수.
        //       >0 이면 '실제 생성 납품문서가 미배차로 노출' 증상의 실제 건수.
        //   · ORG_STILL_SHOWN : 분할 원본행(ORG_SVBELN)이 숨김 로직(PR#745, ORG_SVBELN 단독)으로도
        //       안 숨겨지고 노출되는 수. >0 이면 '임시분할행이 아직 남아 중복' 증상.
        //   (진단 전용 — try/catch 로 격리해 조회 흐름/트랜잭션에 영향 없음)
        try {
            @SuppressWarnings("unchecked")
            List<Object[]> symRows = tmsEm.createNativeQuery(
                "SELECT " +
                "  (SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI i " +
                "     JOIN KNRAWMS.TMS_SHPDH hh ON i.SHPOKY=hh.SHPOKY " +
                "    WHERE i.STATIT NOT IN ('FCO','FCN') AND hh.STATDO<>'OCN' " +
                "      AND TRIM(COALESCE(i.STDLNR,''))='' " +
                "      AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                "                   WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN) " +
                "                     AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,''))) " +
                "      AND NOT EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp2 " +
                "                   WHERE TRIM(sp2.NEW_SVBELN)=TRIM(i.SVBELN) " +
                "                     AND TRIM(sp2.NEW_SPOSNR)=TRIM(i.SPOSNR) " +
                "                     AND TRIM(COALESCE(sp2.NEW_SVBELN,''))<>TRIM(COALESCE(sp2.ORG_SVBELN,'')) " +
                "                     AND TRIM(COALESCE(sp2.STDLNR,''))<>'')) AS NEW_SHOWN_NO_STDLNR, " +
                "  (SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI i " +
                "     JOIN KNRAWMS.TMS_SHPDH hh ON i.SHPOKY=hh.SHPOKY " +
                "    WHERE i.STATIT NOT IN ('FCO','FCN') AND hh.STATDO<>'OCN' " +
                "      AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                "                   WHERE TRIM(sp.ORG_SVBELN)=TRIM(i.SVBELN) " +
                "                     AND TRIM(COALESCE(sp.ORG_SVBELN,''))<>'' " +
                "                     AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,'')))) AS ORG_STILL_SHOWN " +
                "FROM DUAL")
                .getResultList();
            if (symRows != null && !symRows.isEmpty()) {
                Object[] r = symRows.get(0);
                long newShownNoStdlnr = r[0] == null ? 0L : ((Number) r[0]).longValue();
                long orgStillShown    = r[1] == null ? 0L : ((Number) r[1]).longValue();
                log.info("[배차진단-증상2] 실제생성 납품문서 '미배차 노출'(NEW_SHOWN_NO_STDLNR)={}건, "
                        + "분할 원본행 '중복 노출'(ORG_STILL_SHOWN)={}건 "
                        + "(SELECT 전용). 둘 다 0이면 대체 정상, >0이면 그 수만큼 증상 발생.",
                        newShownNoStdlnr, orgStillShown);
                // 미배차로 뜨는 신규행 상세(최대 20건) — 어느 NEW_SVBELN 이 왜 승계 실패인지 핀포인트
                if (newShownNoStdlnr > 0) {
                    @SuppressWarnings("unchecked")
                    List<Object[]> detail = tmsEm.createNativeQuery(
                        "SELECT i.SVBELN, i.SHPOIT, i.SPOSNR, " +
                        "       (SELECT MIN(sp.ORG_SVBELN) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                        "         WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN) " +
                        "           AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,''))) AS ORG_SVBELN, " +
                        "       (SELECT MIN(sp.NEW_SPOSNR) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                        "         WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN) " +
                        "           AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,''))) AS MAP_NEW_SPOSNR, " +
                        "       (SELECT MIN(sp.STDLNR) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                        "         WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN) " +
                        "           AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,''))) AS MAP_STDLNR " +
                        "  FROM KNRAWMS.TMS_SHPDI i " +
                        "  JOIN KNRAWMS.TMS_SHPDH hh ON i.SHPOKY=hh.SHPOKY " +
                        " WHERE i.STATIT NOT IN ('FCO','FCN') AND hh.STATDO<>'OCN' " +
                        "   AND TRIM(COALESCE(i.STDLNR,''))='' " +
                        "   AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                        "                WHERE TRIM(sp.NEW_SVBELN)=TRIM(i.SVBELN) " +
                        "                  AND TRIM(COALESCE(sp.NEW_SVBELN,''))<>TRIM(COALESCE(sp.ORG_SVBELN,''))) " +
                        "   AND NOT EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp2 " +
                        "                WHERE TRIM(sp2.NEW_SVBELN)=TRIM(i.SVBELN) " +
                        "                  AND TRIM(sp2.NEW_SPOSNR)=TRIM(i.SPOSNR) " +
                        "                  AND TRIM(COALESCE(sp2.NEW_SVBELN,''))<>TRIM(COALESCE(sp2.ORG_SVBELN,'')) " +
                        "                  AND TRIM(COALESCE(sp2.STDLNR,''))<>'') " +
                        " FETCH FIRST 20 ROWS ONLY")
                        .getResultList();
                    StringBuilder db = new StringBuilder();
                    for (Object[] d : detail) {
                        db.append("{NEW_SVBELN=").append(str(d[0]))
                          .append(",SHPDI_SPOSNR=").append(str(d[2]))
                          .append(",ORG_SVBELN=").append(str(d[3]))
                          .append(",MAP_NEW_SPOSNR=").append(str(d[4]))
                          .append(",MAP_STDLNR=").append(str(d[5])).append("} ");
                    }
                    log.warn("[배차진단-증상2] ★미배차 노출 신규행 상세(승계실패): {}", db.toString().trim());
                }
            }
        } catch (Exception sx) {
            log.warn("[배차진단-증상2] 진단 SELECT 실패(무시, 조회 흐름 유지): {}", sx.getMessage());
        }

        // ── [중복진단-3안] 'TMS 원본분할행 ↔ SAP 신규행' 중복쌍 정밀 집계 (SELECT 전용, UPDATE 없음) ──
        //   [배경] 배차저장(saveDispatch)은 TMS_SHPDI 에 TMS 자체 분할행(ORG_SVBELN 유지, STDLNR 채번)을
        //     만들고, 이후 SAP 납품분할 결과를 WMS 가 '신규 SVBELN(NEW_SVBELN)' 행으로 TMS_SHPDI 에
        //     비동기 INSERT 한다. 이때 TMS 원본분할행이 '대체(승계)'되지 못하면, 조회 목록에
        //     (TMS가 만든 ORG_SVBELN 행) + (SAP가 돌려준 NEW_SVBELN 행) 이 '둘 다' 살아남아
        //     납품문서 목록이 중복으로 보인다(사용자 보고: 사용자/시점마다 건수 상이).
        //   [목적] 이 중복쌍이 실제로 몇 건/어느 문서에서 발생하는지 '운영 로그'로 정량 확보한다.
        //     여기서는 데이터를 전혀 변경하지 않는다(과거 성급한 UPDATE 로 인한 배차소실 재발 방지).
        //   [판정] TMS_PS_DISPATCH_SPLIT 의 (ORG_SVBELN/ORG_SPOSNR)=TMS원본, (NEW_SVBELN/NEW_SPOSNR)=SAP신규.
        //     · 원본행 생존: oi.SVBELN=ORG_SVBELN AND oi.SPOSNR=ORG_SPOSNR, STATIT 정상, 수량>0
        //     · 신규행 생존: ni.SVBELN=NEW_SVBELN AND ni.SPOSNR=NEW_SPOSNR, STATIT 정상, 수량>0
        //     · 두 행이 '동시 생존' = 중복쌍.  Oracle 공백/NULL 안전 위해 TRIM(COALESCE(...)) 비교.
        try {
            @SuppressWarnings("unchecked")
            List<Object[]> dupRows = tmsEm.createNativeQuery(
                "SELECT s.ORG_SVBELN, s.ORG_SPOSNR, s.NEW_SVBELN, s.NEW_SPOSNR, s.STDLNR, " +
                "       TRIM(COALESCE(oi.STDLNR,'')) AS ORG_STDLNR, " +
                "       TRIM(COALESCE(ni.STDLNR,'')) AS NEW_STDLNR " +
                "  FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT s " +
                // 원본(TMS 분할)행: ORG_SVBELN/ORG_SPOSNR 로 생존 조인
                "  JOIN KNRAWMS.TMS_SHPDI oi " +
                "    ON TRIM(oi.SVBELN) = TRIM(s.ORG_SVBELN) " +
                "   AND TRIM(oi.SPOSNR) = TRIM(s.ORG_SPOSNR) " +
                "   AND oi.STATIT NOT IN ('FCO','FCN') " +
                "   AND (CASE WHEN TRIM(COALESCE(oi.SKUG05,''))='20' THEN COALESCE(oi.QTYORG,0) " +
                "             ELSE COALESCE(oi.QTSHPO,0) END) > 0 " +
                // 신규(SAP 수신)행: NEW_SVBELN/NEW_SPOSNR 로 생존 조인
                "  JOIN KNRAWMS.TMS_SHPDI ni " +
                "    ON TRIM(ni.SVBELN) = TRIM(s.NEW_SVBELN) " +
                "   AND TRIM(ni.SPOSNR) = TRIM(s.NEW_SPOSNR) " +
                "   AND ni.STATIT NOT IN ('FCO','FCN') " +
                "   AND (CASE WHEN TRIM(COALESCE(ni.SKUG05,''))='20' THEN COALESCE(ni.QTYORG,0) " +
                "             ELSE COALESCE(ni.QTSHPO,0) END) > 0 " +
                // 원본≠신규(동일 SVBELN 자기참조 제외)인 '서로 다른 두 행'만 중복으로 집계
                "  WHERE TRIM(COALESCE(s.ORG_SVBELN,'')) <> TRIM(COALESCE(s.NEW_SVBELN,'')) " +
                "     OR TRIM(COALESCE(s.ORG_SPOSNR,'')) <> TRIM(COALESCE(s.NEW_SPOSNR,'')) " +
                "  ORDER BY s.ORG_SVBELN, s.NEW_SVBELN")
                .getResultList();
            int dupCnt = dupRows.size();
            StringBuilder dsb = new StringBuilder();
            for (Object[] r : dupRows) {
                if (dsb.length() >= 3000) { dsb.append("…(이하 생략)"); break; }
                dsb.append("{원본(TMS)=").append(str(r[0])).append("/").append(str(r[1]))
                   .append("[STDLNR=").append(str(r[5])).append("]")
                   .append(" ↔ 신규(SAP)=").append(str(r[2])).append("/").append(str(r[3]))
                   .append("[STDLNR=").append(str(r[6])).append("]")
                   .append(" 매핑STDLNR=").append(str(r[4])).append("} ");
            }
            log.info("[중복진단-3안] 'TMS원본분할행 ↔ SAP신규행' 동시생존(중복) {}건 "
                    + "(SELECT 전용, 데이터 변경 없음). 상세: {}",
                    dupCnt, dsb.length() == 0 ? "(중복 없음)" : dsb.toString().trim());
        } catch (Exception dex) {
            log.warn("[중복진단-3안] 중복쌍 진단 SELECT 실패(무시, 조회 흐름 유지): {}", dex.getMessage());
        }

        // ── 동적 WHERE 절 구성 (소프트파싱용 '? IS NULL OR ...' 고정조건 제거) ──
        //   값이 존재하는 필터만 WHERE 에 추가하여 불필요한 조건 평가를 없애고
        //   실행계획이 실제 조건에 맞게 최적화되도록 한다.
        //   wareky/skug05 는 기본값(1100/10)을 항상 적용(등가 조건)한다.
        String vWareky = (req.getWareky() != null && !req.getWareky().isBlank())
                         ? req.getWareky().strip() : "1100";
        String vSkug05 = (req.getSkug05() != null && !req.getSkug05().isBlank())
                         ? req.getSkug05().strip() : "10";

        // ── [UNION 래핑] 동적 WHERE 는 '바깥 래퍼(t.*)' 에만 적용한다 ───────────────
        //   · 고정조건(WAREKY/SKUG05/STATIT/STATDO/수량>0)은 A/B '내부' WHERE 로 이동했으므로
        //     여기서는 가변필터(날짜·납품처·SVBELN·SHPMTY)만 't.*'(SELECT 별칭)로 1회 적용한다.
        //   · 바깥에서는 원본 별칭(h./i./b.)이 보이지 않으므로 SELECT 별칭을 참조한다:
        //       h.RQSHPD→t.RQSHPD, h.DPTNKY→t.DPTNKY, b.NAME01→t.DPTNM, i.SVBELN→t.SVBELN,
        //       h.SHPMTY→t.SHPMTY, 표시수량→t.QTSHPO.
        //   · 표시수량 0 제외는 A/B 내부에서 이미 처리(내부 CASE/조각 QTSHPO>0). QTSHPO 별칭(t.QTSHPO)은
        //     A측 CASE(PS=QTSHPO/HL=QTYORG) 산식 결과이므로 바깥에서 추가 수량필터는 두지 않는다.
        //   [바인딩 순서] A내부(WAREKY,SKUG05) → B내부(WAREKY,SKUG05) → 바깥 가변필터.
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        // (1) A측 내부 고정 WHERE 바인딩
        params.add(vWareky);
        params.add(vSkug05);
        // (2) B측 내부 고정 WHERE 바인딩
        params.add(vWareky);
        params.add(vSkug05);

        if (dateFrom != null && !dateFrom.isEmpty()) {
            where.append(" AND t.RQSHPD >= ?");
            params.add(dateFrom);
        }
        if (dateTo != null && !dateTo.isEmpty()) {
            where.append(" AND t.RQSHPD <= ?");
            params.add(dateTo);
        }
        if (dptnky != null && !dptnky.isEmpty()) {
            where.append(" AND (t.DPTNKY LIKE ? OR t.DPTNM LIKE ?)");
            String like = "%" + dptnky + "%";
            params.add(like);
            params.add(like);
        }
        if (shpoky != null && !shpoky.isEmpty()) {
            // 납품문서 검색 조건: SVBELN(납품문서번호) 정확일치(=). SELECT 별칭 t.SVBELN 은
            //   이미 TRIM 적용된 값이므로 파라미터만 strip 하여 등가 비교.
            where.append(" AND t.SVBELN = ?");
            params.add(shpoky.trim());
        }
        if (shpmtyList != null && !shpmtyList.isEmpty()) {
            // shpmty IN (...) : 가변 개수를 플레이스홀더로 전개
            String ph = shpmtyList.stream().map(x -> "?").collect(Collectors.joining(","));
            where.append(" AND t.SHPMTY IN (").append(ph).append(")");
            params.addAll(shpmtyList);
        }

        String searchSql = SEARCH_DOCS_BASE_SQL + where + SEARCH_DOCS_ORDER_BY;

        log.info("[PsDispatch] searchDocs — wareky={}, skug05={}, dateFrom={}, dateTo={}," +
                 " dptnky={}, shpoky={}, shpmty={}, status={}",
                 vWareky, vSkug05, dateFrom, dateTo, dptnky, shpoky, shpmtyList, dispStat);

        // ── 동적 SQL 실행 (값 있는 필터만 WHERE 에 반영) ─────────────────────
        //   ※ 배차완료 키(dispatchedSet) 조회를 메인 검색 뒤로 이동:
        //     기존에는 TMS_SHPDI 전체(WAREKY/일자/문서 필터 없음)를 매번 풀스캔하여
        //     실제 검색결과가 2건이어도 17초 이상 소요됐음.
        //     → 메인 검색 결과의 SHPOKY 목록으로만 배차여부를 조회(인덱스 IN)하도록 변경.
        log.info("[PsDispatch] ==== SQL BEGIN ====\n{}", searchSql);
        log.info("[PsDispatch] params: {}", params);

        var query = em.createNativeQuery(searchSql);
        // JPA 위치 파라미터는 1-based
        for (int i = 0; i < params.size(); i++) {
            query.setParameter(i + 1, params.get(i));
        }

        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        log.info("[PsDispatch] DB \uc870\ud68c \uacb0\uacfc: {}건 (dispStat={})", rows.size(), dispStat);

        // ── 배차완료 정보(STDLNR/STKNUM)는 메인 SELECT(i.STDLNR/i.STKNUM)에서 직접 획득 ──
        //   [성능개선] 기존에는 loadDispatchedKeys() 로 TMS_SHPDI 를 별도 IN 조회(결과 개수의
        //   2배에 달하는 파라미터 반복 바인딩)했으나, STDLNR/STKNUM 은 동일 TMS_SHPDI 행의
        //   컬럼이므로 메인 쿼리에 포함시켜 추가 조회를 제거한다. (r[19]=STDLNR, r[20]=STKNUM)
        //   배차완료 판정(isDisp)도 STDLNR 채번 여부로 행 단위 직접 판단한다.
        List<PsDispatchDocResponse> result = new ArrayList<>();

        // ── [버그수정] 납품문서 컬럼에 출하문서번호(SHPOKY) 표시 문제 — SVBELN SHPOKY 단독 폴백 ──
        //   [원인] 이 조회(하단 납품문서 패널)의 r[4]=TRIM(COALESCE(i.SVBELN,'')) 은 조회 SQL 이
        //     해당 TMS_SHPDI 행을 SHPOIT 까지 정확히 집었을 때만 채워진다. WMS 역방향 I/F 신규
        //     분할행은 SHPOIT=000010~ 로 재채번되어 SHPOIT 이 어긋나면 r[4]=빈값 → 프론트가
        //     SHPOKY(출하문서번호)로 폴백 표시됨. (PR#737 은 getList(선적목록 상세)에만 폴백을
        //     넣어 이 메서드엔 미적용이었음)
        //   [수정] 조회결과 SHPOKY 목록으로 TMS_SHPDI.SVBELN 을 한 번에 조회해 SHPOKY→SVBELN
        //     폴백 맵을 만든다. SHPOKY당 SVBELN 1:1(운영 확인) 이므로 안전. r[4] 가 비면 이 맵으로 보강.
        Map<String, String> svbelnByShpokyFallback = new HashMap<>();
        {
            Set<String> fbShpokys = new LinkedHashSet<>();
            for (Object[] r : rows) { String sko = str(r[0]); if (!sko.isEmpty()) fbShpokys.add(sko); }
            if (!fbShpokys.isEmpty()) {
                final int CHUNK = 1000;   // ORA-01795(IN 1000개 제한) 회피
                List<String> skoList = new ArrayList<>(fbShpokys);
                for (int from = 0; from < skoList.size(); from += CHUNK) {
                    List<String> chunk = skoList.subList(from, Math.min(from + CHUNK, skoList.size()));
                    String ph = chunk.stream().map(x -> "?").collect(Collectors.joining(","));
                    var fbQ = em.createNativeQuery(
                        "SELECT i.SHPOKY, i.SVBELN FROM KNRAWMS.TMS_SHPDI i WHERE i.SHPOKY IN (" + ph + ")");
                    int pi = 1;
                    for (String sko : chunk) fbQ.setParameter(pi++, sko);
                    @SuppressWarnings("unchecked")
                    List<Object[]> fbRows = fbQ.getResultList();
                    for (Object[] fb : fbRows) {
                        String sko = str(fb[0]);
                        String svb = str(fb[1]);
                        if (!svb.isEmpty()) svbelnByShpokyFallback.putIfAbsent(sko, svb);
                    }
                }
            }
        }

        for (Object[] r : rows) {
            String sk      = str(r[2]);
            String svbeln  = str(r[4]);
            // SVBELN 이 비면(조회 SQL 이 SHPOIT 불일치로 못 집음) SHPOKY 단독 폴백으로 보강.
            if (svbeln.isEmpty()) svbeln = svbelnByShpokyFallback.getOrDefault(str(r[0]), "");
            String uomkey  = str(r[5]).strip();
            double qtshpo  = toDouble(r[6]);
            double grswgt  = toDouble(r[14]);
            double unitW   = toDouble(r[16]);

            // ── [3D 일치] sapItems(배차확정 탭) 와 '동일 산식' 3D 필드 (r[21~24]) ──
            //   배차저장 前/後 3D 입력을 맞추기 위해 SELECT 맨 끝에 추가한 컬럼을 읽는다.
            //     r[21]=KG_WEIGHT(QTSHPO×NETWGT) r[22]=SOK_PER_R r[23]=PLT_PER_UNIT r[24]=THICKNESS
            double sapKgWeight = toDouble(r[21]);   // sapItems 정답 KG_WEIGHT (NETWGT 기반)
            double sokPerR     = toDouble(r[22]);
            double pltPerUnit  = toDouble(r[23]);
            double thickness   = toDouble(r[24]);
            // [HL 전용] 납품수량(PLT)(ORD_PLTQTY, r[25]) — SKUG05='20'(생활)만 값, 그 외 NULL → PS 무영향
            String ordPltqty   = str(r[25]);

            // 배차완료 정보: 같은 행의 STDLNR(가선적번호)/STKNUM(SAP선적번호)
            String  stdlnrVal = str(r[19]);
            String  stknumVal = str(r[20]);
            // [요청] TEMP 배정분 임시배차번호(r[29]) — 자동배차만 한(저장 전) 배차 표시용
            String  tempNoVal = str(r[29]);
            // 배차완료(배차저장=STDLNR 채번) 또는 TEMP 배정(임시배차번호 존재) 모두 '배차'로 간주
            boolean isDisp = !stdlnrVal.isEmpty() || !tempNoVal.isEmpty();
            if ("dispatched".equals(dispStat) && !isDisp) continue;
            if ("undispatched".equals(dispStat) && isDisp) continue;

            String skuType = psIsRoll(sk) ? "roll" : psIsBoard(sk) ? "board" : "other";

            // 판지 GRSWGT 역산 (SKUMA 미등록 시)
            if (grswgt <= 0 && "R".equals(uomkey) && psIsBoard(sk)) {
                int[] dims   = psParseSkukeyDims(sk);
                int[] bDims  = psParseboardDims(sk);
                if (dims != null && bDims != null) {
                    grswgt = Math.round(500.0 * (dims[0] / 1_000_000.0) * bDims[0] * bDims[1] / 1000.0 * 100.0) / 100.0;
                }
            }

            // ── [3D 일치] KG_WEIGHT 는 sapItems 정답값(QTSHPO×NETWGT, r[21]) 우선 ──
            //   저장 前(searchDocs)/後(sapItems)의 원지 롤수·판지 totalKg 를 맞추기 위해
            //   sapKgWeight 가 있으면 그대로 사용(롤수/CBM 계산 로컬 변수까지 통일).
            //   NETWGT 미등록(0) 이면 기존 산식으로 fallback.
            double kgWeight;
            if (sapKgWeight > 0) kgWeight = sapKgWeight;
            else if ("R".equals(uomkey) && grswgt > 0) kgWeight = Math.round(qtshpo * grswgt * 100.0) / 100.0;
            else kgWeight = qtshpo;

            double rollSingleKg = unitW > 0 ? unitW : 600.0;
            int rollCount = 0;
            if ("roll".equals(skuType)) {
                rollCount = "R".equals(uomkey) ? (int) qtshpo
                        : (kgWeight > 0 ? (int) Math.ceil(kgWeight / rollSingleKg) : 0);
            }

            double rollCbm = 0.0;
            if ("roll".equals(skuType)) {
                int[] dims = psParseSkukeyDims(sk);
                if (dims != null) {
                    rollCbm = psCalcRollCbmPerRoll(dims[0], dims[1], rollSingleKg) * rollCount;
                }
            }

            double boardCbm = 0.0;
            if ("board".equals(skuType)) {
                int[] bDims = psParseboardDims(sk);
                int[] dims  = psParseSkukeyDims(sk);
                if (bDims != null && dims != null && dims[0] > 0 && grswgt > 0) {
                    double areaMm2  = (double) bDims[0] * bDims[1];
                    double tSheetM  = (dims[0] / 1000.0) / 1200.0;
                    double grswgtG  = grswgt * 1000.0;
                    double gsmPerMm2 = dims[0] / 1_000_000.0;
                    double sheets   = gsmPerMm2 * areaMm2 > 0 ? grswgtG / (gsmPerMm2 * areaMm2) : 0;
                    double hPerBm   = sheets * tSheetM;
                    double areaM2   = (bDims[0] / 1000.0) * (bDims[1] / 1000.0);
                    double cbmPerB  = areaM2 * hPerBm;
                    double bundles  = "R".equals(uomkey) ? qtshpo : (grswgt > 0 ? kgWeight / grswgt : 0);
                    boardCbm = Math.round(cbmPerB * bundles * 10000.0) / 10000.0;
                }
            }

            result.add(PsDispatchDocResponse.builder()
                .shpoky(str(r[0]))
                .shpoit(str(r[1]))
                .skukey(sk)
                .desc01(str(r[3]))
                .svbeln(svbeln)
                .sposnr(str(r[17]))
                .uomkey(uomkey)
                .qtshpo(qtshpo)
                .grswgt(grswgt)
                .kgWeight(kgWeight)
                .rollCbm(rollCbm)
                .boardCbm(boardCbm)
                .unitWeight(unitW)
                // [3D 일치] 판지 단수/높이 산출 필드 (sapItems 동일 산식)
                .sokPerR(sokPerR)
                .pltPerUnit(pltPerUnit)
                .thickness(thickness)
                .ordPltqty(ordPltqty)
                .rollCount(rollCount)
                .skug05(str(r[7]))
                .skuType(skuType)
                .dptnky(str(r[8]))
                .dptnm(str(r[9]))
                .docdat(str(r[10]))
                .rqshpd(str(r[11]))
                .shpmty(str(r[12]))
                .shpmtyNm(str(r[13]))
                .inch("board".equals(skuType) ? "" : psGetInch(sk))
                .grmCond(psGetGrm(sk))
                .dispatched(isDisp)                  // 배차됨(배차저장 STDLNR 또는 TEMP 배정) → 목록 '배차' 표시
                .isSaved(!stdlnrVal.isEmpty())        // ★ 배차저장(확정) 완료는 STDLNR 채번된 경우만 (TEMP 제외)
                .stdlnr(stdlnrVal)                   // 가선적번호 (재조회 시에도 유지)
                .tempNo(tempNoVal)                   // ★ TEMP 임시배차번호 (자동배차만 한 저장 전 배정분) → 프런트 '임시#' 표시
                .stknum(stknumVal)                   // SAP 선적번호 (선적생성 완료 시)
                .lota03(str(r[15]))
                .isSplit(str(r[0]).contains("-S"))   // 분할문서 여부
                .linkYn(str(r[18]))                  // 연동구분(DESC02): 'OFFLINE'=미연동, 'ONLINE'=연동
                .carno(str(r[26]))                   // [PR-B] 차량번호(TMS_SHPDH.CARNO)
                .fixYn(str(r[27]))                   // [PR-B] 고정차량 여부(VHCMA.FIX_YN)
                .blockedYn(str(r[28]))               // [배차차단] 높이초과 배차차단 여부('Y'/'N') → 프런트 행 색표시
                .build());
        }
        return result;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // [PR-G TEMP공유] 자동배차 결과 '임시저장'(배차저장 전 공유)
    //   · TMS_PS_DISPATCH_H(STATUS='TEMP') + TMS_PS_DISPATCH_D 만 INSERT 한다.
    //   · ★ TMS_SHPDI.STDLNR(가선적번호)는 '채번하지 않는다'(가선적 할당 전 상태 유지).
    //     → 기존 배차탭/배차확정탭 조회(STDLNR 기반)에 전혀 섞이지 않고, 다른 사용자는
    //       별도 TEMP 조회 API(listTemp)로 공유 열람한다.
    //   · 반환: 각 차량에 발급된 DISPATCH_NO 목록(프론트가 보관 → 배차저장 시 DRAFT 전환에 사용).
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public List<String> saveTempDispatch(PsDispatchSaveRequest req) {
        String today = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        List<String> savedNos = new ArrayList<>();
        if (req.getVehicles() == null) return savedNos;

        for (PsDispatchSaveRequest.VehicleBlock veh : req.getVehicles()) {
            String dt         = veh.getRqshpd() == null ? today : veh.getRqshpd().replace("-", "");
            String dispatchNo = nextDispatchNo(dt);
            double totalKg    = veh.getTotalKg() == null ? 0.0 : veh.getTotalKg();
            int    totalCnt   = veh.getItems() == null ? 0 : veh.getItems().size();

            String loadLayoutJson = veh.getLoadLayout();
            if (loadLayoutJson != null && loadLayoutJson.isBlank()) loadLayoutJson = null;

            String vehNoForNote = veh.getVehicleNo();
            vehNoForNote = (vehNoForNote == null || vehNoForNote.isBlank()) ? null : vehNoForNote.strip();
            String fixYnForSave = "Y".equalsIgnoreCase(
                    veh.getFixYn() == null ? "" : veh.getFixYn().strip()) ? "Y" : "N";
            if (vehNoForNote == null) fixYnForSave = "N";
            // [배차방법 저장] 프론트 전달값 정규화: 'MANUAL' 이면 MANUAL, 그 외(기본)는 AUTO.
            String methodForSave = "MANUAL".equalsIgnoreCase(
                    veh.getDispatchMethod() == null ? "" : veh.getDispatchMethod().strip()) ? "MANUAL" : "AUTO";
            // [배차차단 저장] 프론트 전달값 정규화: 'Y' 이면 Y, 그 외(기본)는 N. (Oracle 빈문자='' = NULL 방지)
            String blockedYnForSave = "Y".equalsIgnoreCase(
                    veh.getBlockedYn() == null ? "" : veh.getBlockedYn().strip()) ? "Y" : "N";

            // 헤더 INSERT — STATUS='TEMP'
            tmsEm.createNativeQuery("""
                INSERT INTO KNRAWMS.TMS_PS_DISPATCH_H
                  (DISPATCH_NO, DISPATCH_DT, RQSHPD, DPTNKY, DPTNM,
                   CARTYPE, STATUS, TOTAL_KG, TOTAL_CNT, CREDAT, CREUSR, DISPATCH_TYPE, LOAD_LAYOUT, NOTE, FIX_YN, DISPATCH_METHOD, BLOCKED_YN)
                VALUES (?,?,?,?,?,?,'TEMP',?,?,?,?,'GI',?,?,?,?,?)
                """)
              .setParameter(1,  dispatchNo)
              .setParameter(2,  today)
              .setParameter(3,  dt)
              .setParameter(4,  veh.getDptnky())
              .setParameter(5,  clipBytes(veh.getDptnm(), 100))
              .setParameter(6,  veh.getCartype())
              .setParameter(7,  totalKg)
              .setParameter(8,  totalCnt)
              .setParameter(9,  today)
              .setParameter(10, "SYSTEM")
              .setParameter(11, loadLayoutJson)
              .setParameter(12, vehNoForNote)
              .setParameter(13, fixYnForSave)
              .setParameter(14, methodForSave)
              .setParameter(15, blockedYnForSave)
              .executeUpdate();

            // 디테일 INSERT — ★ TMS_SHPDI.STDLNR 은 건드리지 않는다(분할 선처리도 하지 않음)
            List<PsDispatchSaveRequest.ItemBlock> items = veh.getItems();

            // ★ [중복 예방 — UK_PS_DISPATCH_D(DISPATCH_NO,SHPOKY,SHPOIT) 유니크 위반(ORA-00001) 근본 차단]
            //   ★★[중요] 자동배차 '미리보기' 저장(배차저장 확정 전)은 이 saveTempDispatch 경로로 들어온다.
            //     (프론트 /api/ps-dispatch/save-temp). 같은 차량에 동일 (SHPOKY,SHPOIT)가 2건 담기면
            //     여기서 ORA-00001 이 발생한다. → 확정 저장(saveDispatch)과 '동일한 병합'을 여기서도 수행.
            //   비분할(IS_SPLIT!=1) 항목을 (SHPOKY,SHPOIT) 기준 병합, 중복이면 수량 합산 후 1건만 INSERT.
            //   (saveTempDispatch 는 분할 선처리를 하지 않으므로 분할/비분할 구분 없이 전체 병합해도
            //    안전하지만, 확정 저장과 로직을 일치시키기 위해 IS_SPLIT=1 은 동일하게 개별 보존한다.)
            if (items != null && items.size() > 1) {
                java.util.LinkedHashMap<String, PsDispatchSaveRequest.ItemBlock> mergedMap =
                        new java.util.LinkedHashMap<>();
                java.util.List<PsDispatchSaveRequest.ItemBlock> deduped = new ArrayList<>();
                int mergedCount = 0;
                for (PsDispatchSaveRequest.ItemBlock it : items) {
                    boolean isSplitChunk0 = (it.getIsSplit() != null && it.getIsSplit() == 1);
                    if (isSplitChunk0) { deduped.add(it); continue; }
                    String k1 = firstNonBlank(it.getShpoky(), it.getOrgShpoky());
                    String k2 = firstNonBlank(it.getShpoit(), it.getOrgShpoit());
                    if (isBlank(k1) || isBlank(k2)) { deduped.add(it); continue; }
                    String mk = k1 + "|" + k2;
                    PsDispatchSaveRequest.ItemBlock prev = mergedMap.get(mk);
                    if (prev == null) {
                        mergedMap.put(mk, it);
                        deduped.add(it);
                    } else {
                        double q  = (prev.getQtshpo()  == null ? 0.0 : prev.getQtshpo())
                                  + (it.getQtshpo()    == null ? 0.0 : it.getQtshpo());
                        double g  = (prev.getGrswgt()  == null ? 0.0 : prev.getGrswgt())
                                  + (it.getGrswgt()    == null ? 0.0 : it.getGrswgt());
                        double kg = (prev.getKgWeight()== null ? 0.0 : prev.getKgWeight())
                                  + (it.getKgWeight()  == null ? 0.0 : it.getKgWeight());
                        prev.setQtshpo(q);
                        prev.setGrswgt(g);
                        prev.setKgWeight(kg);
                        mergedCount++;
                        log.warn("[TEMP저장] 같은 차량 내 중복 품목 병합 — dispatchNo={}, SHPOKY={}, SHPOIT={} "
                                + "(합산 후 QTSHPO={}, KG_WEIGHT={}). UK_PS_DISPATCH_D 위반 예방.",
                                dispatchNo, k1, k2, q, kg);
                    }
                }
                if (mergedCount > 0) {
                    log.info("[TEMP저장] dispatchNo={} 중복 품목 {}건 병합 완료 ({}건 → {}건).",
                            dispatchNo, mergedCount, items.size(), deduped.size());
                    items = deduped;
                    totalCnt = deduped.size();   // 헤더 TOTAL_CNT 는 이미 INSERT 됐으나, 이후 로그 정합성 위해 갱신
                }
            }

            if (items != null) {
                int seq = 1;
                // ★[UK 충돌 방지] TEMP(미리보기 임시저장)는 확정저장과 달리 splitTmsShpdiRow 로
                //   '신규 고유 SHPOIT'를 채번하지 않는다(임시저장이라 TMS_SHPDI 분할 선처리 안 함).
                //   PR#670 으로 분할 조각(IS_SPLIT=1)이 '중복 병합 제외(개별 보존)'되면서, 같은
                //   원본에서 나온 여러 조각이 동일 (DISPATCH_NO,SHPOKY,SHPOIT) 로 INSERT 되어
                //   UK_PS_DISPATCH_D 위반(ORA-00001) → 그 차량 저장 실패 → 미리보기(59)↔저장(53) 불일치.
                //   → TEMP 저장 한정으로, 같은 차량 내 (SHPOKY,SHPOIT) 가 이미 쓰였으면 분할 조각의
                //     SHPOIT 를 '6자리 임시 고유 번호'로 대체해 유니크를 보장한다.
                //   ★[ORA-12899 수정] SHPOIT 컬럼은 최대 6자(예:000010). 과거엔 '-T{seq}_{n}' 접미를
                //     붙여 11자가 되어 'ORA-12899: 값이 너무 큼(실제:11, 최대:6)' 발생. → 접미 대신
                //     6자리 숫자(9xxxxx 대역)로 재채번하여 6자 제약을 지킨다. 9 로 시작하는 높은
                //     번호대라 기존 품목순번(000010 등)과 충돌 가능성이 낮다.
                //     (확정전환 시 TEMP 는 삭제+재저장되며 splitTmsShpdiRow 로 정확히 재채번되므로
                //      TEMP 의 임시 SHPOIT 는 무해 — 조회/공유 목적의 유니크 보장용일 뿐)
                java.util.Set<String> usedKeyInVeh = new java.util.HashSet<>();
                int tempSeq = 900001;   // TEMP 임시 SHPOIT 채번 시작(6자리, 9 대역)
                for (PsDispatchSaveRequest.ItemBlock it : items) {
                    String shpoky = firstNonBlank(it.getShpoky(), it.getOrgShpoky());
                    String shpoit = firstNonBlank(it.getShpoit(), it.getOrgShpoit());
                    if (isBlank(shpoky) || isBlank(shpoit)) {
                        throw new IllegalArgumentException(
                            "임시배차 항목에 납품문서번호(SHPOKY)/품목순번(SHPOIT)이 없습니다. [차량=" + dispatchNo + "]");
                    }
                    // 같은 차량 내 (SHPOKY,SHPOIT) 중복이면 6자리 임시 고유 SHPOIT 로 대체(TEMP 전용)
                    String uniqShpoit = shpoit;
                    if (!usedKeyInVeh.add(shpoky + "|" + uniqShpoit)) {
                        do {
                            uniqShpoit = String.format("%06d", tempSeq++);
                            if (tempSeq > 999999) tempSeq = 900001;   // 6자리 대역 순환(방어)
                        } while (!usedKeyInVeh.add(shpoky + "|" + uniqShpoit));
                    }
                    tmsEm.createNativeQuery("""
                        INSERT INTO KNRAWMS.TMS_PS_DISPATCH_D
                          (DISPATCH_NO,SEQ,SHPOKY,SHPOIT,SKUKEY,DESC01,
                           QTSHPO,UOMKEY,DPTNKY,DPTNM,IS_SPLIT,ORG_SHPOKY,ORG_SHPOIT,
                           GRSWGT,KG_WEIGHT)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """)
                      .setParameter(1,  dispatchNo)
                      .setParameter(2,  seq++)
                      .setParameter(3,  shpoky)
                      .setParameter(4,  uniqShpoit)
                      .setParameter(5,  it.getSkukey())
                      .setParameter(6,  it.getDesc01())
                      .setParameter(7,  it.getQtshpo() == null ? 0.0 : it.getQtshpo())
                      .setParameter(8,  it.getUomkey() == null ? "KG" : it.getUomkey())
                      .setParameter(9,  it.getDptnky())
                      .setParameter(10, clipBytes(it.getDptnm(), 100))
                      .setParameter(11, it.getIsSplit() == null ? 0 : it.getIsSplit())
                      .setParameter(12, it.getOrgShpoky())
                      .setParameter(13, it.getOrgShpoit())
                      .setParameter(14, it.getGrswgt() == null ? 0.0 : it.getGrswgt())
                      .setParameter(15, it.getKgWeight() == null ? 0.0 : it.getKgWeight())
                      .executeUpdate();
                }
            }
            log.info("[TEMP저장] dispatchNo={}, cartype='{}', dptnm='{}', items={}, carno='{}', fix={}",
                     dispatchNo, veh.getCartype(), veh.getDptnm(), totalCnt,
                     vehNoForNote == null ? "(없음)" : vehNoForNote, fixYnForSave);
            savedNos.add(dispatchNo);
        }
        return savedNos;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // [PR-G TEMP공유] TEMP 배차 삭제(자동배차 취소) — 헤더/디테일만 제거.
    //   · STDLNR 미채번이므로 TMS_SHPDI 복원 불필요(건드린 적 없음).
    //   · STATUS='TEMP' 인 행만 삭제(방어 — DRAFT/CONFIRMED 는 보호).
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public int deleteTempDispatch(List<String> dispatchNos) {
        if (dispatchNos == null || dispatchNos.isEmpty()) return 0;
        int deleted = 0;
        for (String no : dispatchNos) {
            if (no == null || no.isBlank()) continue;
            String n = no.strip();

            // ──────────────────────────────────────────────────────────────────
            // [진단 로그 - Task5] (제거됨) TEMP 진단 SELECT 는 TMS_PS_DISPATCH_D 를
            //   DISPATCH_NO=? 로 조회하면서 ORA-00932 를 던졌고, 그 예외가 배차저장
            //   트랜잭션을 rollback-only 로 오염시켜 '배차저장 실패'를 유발했다.
            //   (실제 삭제 DELETE 는 동일 WHERE 로 정상 동작 → 기능 자체는 정상)
            //   임시행 식별에 필요한 데이터는 deleteDispatch 진단/신규분할행 로그에서
            //   이미 확보(CREUSR='WEB')되어 TEMP 경로 진단은 불필요 → 안전하게 제거.
            // ──────────────────────────────────────────────────────────────────

            // 디테일 먼저 삭제(헤더가 TEMP 인 것만)
            tmsEm.createNativeQuery(
                "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_D WHERE DISPATCH_NO = ? " +
                "AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_H h " +
                "            WHERE h.DISPATCH_NO = ? AND h.STATUS = 'TEMP')")
              .setParameter(1, n).setParameter(2, n).executeUpdate();
            int h = tmsEm.createNativeQuery(
                "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO = ? AND STATUS = 'TEMP'")
              .setParameter(1, n).executeUpdate();
            if (h > 0) deleted++;
        }
        log.info("[TEMP삭제] 요청 {}건 중 {}건 삭제", dispatchNos.size(), deleted);
        return deleted;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // [PR-G TEMP공유] TEMP(배차저장 전) 배차 목록 조회 — 다른 사용자도 공유 열람.
    //   · 날짜범위(rqshpd) 로 STATUS='TEMP' 인 배차를 찾아 loadForEdit 와 동일 형태
    //     (vehicles + search_rows + 각 vehicle 의 items)로 반환 → 프론트가 선적목록에 복원.
    //   · getList 는 LIKE/status 필터를 지원하므로 재활용(단, 여기서는 날짜·TEMP 로만 선별).
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public Map<String, Object> listTempDispatch(String dateFrom, String dateTo) {
        PsDispatchListRequest req = new PsDispatchListRequest();
        if (dateFrom != null && !dateFrom.isBlank()) req.setDateFrom(dateFrom.replace("-", "").strip());
        if (dateTo   != null && !dateTo.isBlank())   req.setDateTo(dateTo.replace("-", "").strip());
        req.setStatus("TEMP");                       // STATUS='TEMP' 만
        List<PsDispatchListResponse> found = getList(req);

        // ── [고아 TEMP 자동 정리] 멀티유저 공유 화면에서 '죽은 임시배차'를 제거 ──────────
        //   [문제] 자동배차는 결과를 TEMP(STATUS='TEMP')로 임시저장해 모든 사용자가 공유 열람한다.
        //     그런데 그 TEMP 의 품목이 '다른 가선적번호로 배차저장(STDLNR 채번)' 되거나
        //     배차삭제되면, 해당 TEMP 는 더 이상 유효하지 않은 '고아'가 된다. 하지만 배차삭제는
        //     DRAFT/CONFIRMED 만 지우고 TEMP 는 건드리지 않아, 고아 TEMP 가 배차탭에 '(편집중)'으로
        //     계속 부활하며 모든 사용자 화면에 유령 배차로 남았다(예: 261124001T).
        //   [판정] 한 납품문서는 '한 TEMP 에만' 속하도록 자동배차가 미배차 품목만 대상으로 하므로
        //     (이미 배차/TEMP 에 든 품목은 DISPATCHED 표시로 제외), TEMP 품목의 TMS_SHPDI.STDLNR 이
        //     '비어있지 않고 && 그 TEMP 자신의 번호가 아닌' 다른 번호면 = 이미 다른 배차로 확정된
        //     고아다. (편집 중인 정상 TEMP 는 STDLNR 미채번이라 안전하게 보호됨)
        //   [처리] 고아 TEMP 는 ① 공유 복원 목록에서 제외 + ② deleteTempDispatch 로 DB 정리.
        //     → 한 명이 조회하면 모든 사용자 화면에서 유령이 사라진다(공유 일관성).
        List<String> liveNos  = new ArrayList<>();
        List<String> orphanNos = new ArrayList<>();
        for (PsDispatchListResponse d : found) {
            String tempNo = d.getDispatchNo();
            if (tempNo == null || tempNo.isBlank()) continue;
            boolean orphan = false;
            if (d.getItems() != null) {
                for (PsDispatchListResponse.ItemDetail it : d.getItems()) {
                    String sko = it.getShpoky() == null ? "" : it.getShpoky().strip();
                    String sit = it.getShpoit() == null ? "" : it.getShpoit().strip();
                    if (sko.isEmpty() || sit.isEmpty()) continue;
                    try {
                        // 이 품목(SHPOKY+SHPOIT)이 '이 TEMP 번호가 아닌' 다른 STDLNR 로 채번됐는가?
                        //   (STDLNR 공백/자기번호 = 유효, 다른 번호 = 이미 다른 배차로 확정 → 고아)
                        List<?> rs = tmsEm.createNativeQuery(
                                "SELECT 1 FROM KNRAWMS.TMS_SHPDI " +
                                " WHERE SHPOKY=? AND SHPOIT=? " +
                                "   AND TRIM(COALESCE(STDLNR,'')) <> '' " +
                                "   AND TRIM(STDLNR) <> ? " +
                                " FETCH FIRST 1 ROWS ONLY")
                            .setParameter(1, sko).setParameter(2, sit).setParameter(3, tempNo.strip())
                            .getResultList();
                        if (!rs.isEmpty()) { orphan = true; break; }
                    } catch (Exception ex) {
                        // 조회 실패 시 보수적으로 '유효'로 간주(정상 TEMP 를 실수로 지우지 않음)
                        log.warn("[TEMP고아판정] 조회 실패(유효로 간주) tempNo={}, SHPOKY={}, SHPOIT={} → {}",
                                 tempNo, sko, sit, ex.getMessage());
                    }
                }
            }
            if (orphan) orphanNos.add(tempNo); else liveNos.add(tempNo);
        }

        // 고아 TEMP 실제 DB 정리(STATUS='TEMP' 인 것만 삭제 — DRAFT/CONFIRMED 보호)
        if (!orphanNos.isEmpty()) {
            try {
                int cleared = deleteTempDispatch(orphanNos);
                log.info("[TEMP고아정리] 유효 TEMP {}건 / 고아 TEMP {}건 정리완료({}건 삭제) — 고아={}",
                         liveNos.size(), orphanNos.size(), cleared, orphanNos);
            } catch (Exception ex) {
                log.warn("[TEMP고아정리] 삭제 실패(복원에서만 제외하고 진행): {}", ex.getMessage());
            }
        }

        // loadForEdit 재활용 — '유효 TEMP' 만 vehicles/search_rows/items 동일 포맷으로 구성
        Map<String, Object> out = loadForEdit(liveNos);
        out.put("temp", true);
        out.put("count", liveNos.size());
        out.put("orphan_cleared", orphanNos.size());
        return out;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 배차 저장 (Flask api_ps_dispatch_save)
    // TMS_PS_DISPATCH_H/D → MariaDB tmsEm
    // TMS_SHPDI.STDLNR, TMS_SHPDH.VEHINO 업데이트 → Oracle em
    // ──────────────────────────────────────────────────────────────────────────
    public List<String> saveDispatch(PsDispatchSaveRequest req) {
        // 하위호환: 분할대상 수집이 필요없는 호출(기존 시그니처) — 수집 리스트는 버린다.
        return saveDispatch(req, null);
    }

    // [PR② 배차저장 시 SAP 납품분할] 저장과 '동일 쓰기 트랜잭션' 안에서 분할 대상을
    //   메모리로 직접 수집한다. (기존에는 별도 readOnly 트랜잭션 조회가 커밋 타이밍/격리로
    //   0건이 되어 SAP 분할이 누락됐다 → 트랜잭션 경계 문제 원천 제거)
    //   sapSplitTargetsOut 이 null 이 아니면, 분할이 실제 발생한 행의 SAP 분할 입력
    //   ({SVBELN=원본문서, SPOSNR=원본순번, SKUKEY, split_qty(KG), dispatch_no})을 담는다.
    @Transactional(transactionManager = "tmsTransactionManager")
    public List<String> saveDispatch(PsDispatchSaveRequest req,
                                     List<Map<String, Object>> sapSplitTargetsOut) {
        String today = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE); // yyyyMMdd
        List<String> saved = new ArrayList<>();

        // ★[PR-G TEMP공유] 이 배차저장이 'TEMP(임시저장) 배차'를 확정하는 것이면,
        //   payload 의 각 차량에 dispatch_no(TEMP 번호)가 실려 온다. 기존 TEMP 헤더/디테일을
        //   먼저 삭제한 뒤, 아래의 '검증된 신규 저장(DRAFT INSERT + STDLNR 채번 + 분할/고정차량)'
        //   로직을 그대로 태운다. (TEMP→DRAFT 전환을 별도 UPDATE 로 짜지 않고 '삭제+재저장'으로
        //   처리해 기존 저장 흐름을 100% 재사용 → 회귀 위험 최소화. STDLNR 은 여기서 비로소 채번됨.)
        if (req.getVehicles() != null) {
            List<String> tempNos = req.getVehicles().stream()
                .map(PsDispatchSaveRequest.VehicleBlock::getDispatchNo)
                .filter(n -> n != null && !n.isBlank())
                .map(String::strip)
                .distinct()
                .collect(Collectors.toList());
            if (!tempNos.isEmpty()) {
                int cleared = deleteTempDispatch(tempNos);
                log.info("[배차저장] TEMP 확정 — 선행 TEMP 정리 {}건 (요청 {}건)", cleared, tempNos.size());
            }
        }
        // 미연동(테스트) 배차 여부 → TMS_SHPDI.DESC02 에 연동구분 마커 기록.
        //   ※ 공용 컬럼 신규생성 부담 회피를 위해 기존 DESC02 컬럼을 사용.
        //   미연동='OFFLINE'(SAP/WMS RFC 미호출 테스트), 연동='ONLINE'.
        //   조회 판정은 DESC02='OFFLINE' 여부로 한다.
        final String linkMark = req.isOffline() ? "OFFLINE" : "ONLINE";

        for (PsDispatchSaveRequest.VehicleBlock veh : req.getVehicles()) {
            String dt          = veh.getRqshpd() == null ? today : veh.getRqshpd().replace("-", "");
            String dispatchNo  = nextDispatchNo(dt);
            String carclassCd  = veh.getCarclassCd() == null ? "" : veh.getCarclassCd().strip();
            double totalKg     = veh.getTotalKg() == null ? 0.0 : veh.getTotalKg();
            int    totalCnt    = veh.getItems() == null ? 0 : veh.getItems().size();

            // ── [대시보드 지표] 적재가능중량(LOAD_KG) 산출 ─────────────────────────
            //   적재율(=TOTAL_KG/LOAD_KG) 계산의 분모. 차량유형관리(TMS_DS_VEHICLE)의
            //   실제 적재가능중량(LOAD_TON, ton)을 CARTYPE 로 조회해 ×1000(KG) 저장.
            //   (기존엔 미저장 → LOAD_KG NULL → 적재율/적재효율 지표가 '데이터없음'/0% 였음)
            Double loadKg = resolveLoadKgByCartype(veh.getCartype());

            // ── [대시보드 지표] 출하유형(MATERIAL_TYPE) 산출 ───────────────────────
            //   품목(SKUKEY) 기준 ROLL(원지 롤)/BOARD(판지) 판정. 혼재/미상은 OTHER.
            //   (출하유형별 집계용. 대시보드 '출하유형별 총물량' 은 CARTYPE 기준으로 별도 집계)
            String materialType = resolveMaterialType(veh.getItems());

            // TMS_PS_DISPATCH_H INSERT → MariaDB tmsEm
            // DISPATCH_TYPE : PS(판매/이송) 배차 저장 시 'GI'(출고) 로 고정
            //   ─ 반품 배차(배차(반품) 탭)는 별도 저장 경로에서 'GR' 로 저장한다.
            // 적재뷰(3D) 배치 스냅샷 — 배차 당시 PS제약조건 3D 물리검증 결과(JSON)를 그대로 저장.
            //   SAP선적탭 조회 시 되돌려 3D를 배차 당시 그대로 재현(이슈2).
            //   미전송/빈값이면 NULL 로 저장(Oracle 은 ''=NULL 이므로 CLOB 에 null 바인딩).
            String loadLayoutJson = veh.getLoadLayout();
            if (loadLayoutJson != null && loadLayoutJson.isBlank()) loadLayoutJson = null;

            // ★ [PR-B 고정차량 — 배차단위 저장] 차량번호를 '배차(DISPATCH_NO=STDLNR) 단위'로
            //   TMS_PS_DISPATCH_H.NOTE 에 저장한다.
            //   ■ 왜 NOTE 인가: 기존엔 TMS_SHPDH.CARNO(=SHPOKY/납품문서 단위)에만 저장했는데,
            //     같은 납품처의 문서가 여러 배차(예: 1.4톤+18톤)로 나뉘면 CARNO 가 SHPOKY 교차로
            //     '번져' 1.4톤 배차에도 18톤 고정차량번호가 조회되는 버그가 있었다(문제1).
            //     NOTE 는 배차 1건당 1행(TMS_PS_DISPATCH_H)이라 번짐이 원천 차단된다.
            //   ■ NOTE 는 현재 실데이터 미사용(INSERT 시 공란) 컬럼이라 재활용해도 무영향.
            String vehNoForNote = veh.getVehicleNo();
            vehNoForNote = (vehNoForNote == null || vehNoForNote.isBlank()) ? null : vehNoForNote.strip();
            // ★[PR-D 고정차량 영구저장] 고정차량 여부(Y/N)를 배차단위로 TMS_PS_DISPATCH_H.FIX_YN 에 저장.
            //   · 프론트가 보낸 fix_yn 을 정규화(대문자 'Y' 만 'Y', 그 외 전부 'N').
            //   · 차량번호가 없으면 고정일 수 없으므로 강제 'N'(모순 방지).
            //   · 컬럼은 NOT NULL DEFAULT 'N' 이므로 항상 'Y'/'N' 중 하나를 바인딩한다.
            String fixYnForSave = "Y".equalsIgnoreCase(
                    veh.getFixYn() == null ? "" : veh.getFixYn().strip()) ? "Y" : "N";
            if (vehNoForNote == null) fixYnForSave = "N";
            // [배차방법 저장] 'MANUAL'(수기배차) 이면 MANUAL, 그 외(기본)는 AUTO 로 저장.
            //   TEMP→DRAFT 전환 시에도 프론트가 보존한 배차방법 값이 payload 로 전달되어 그대로 유지된다.
            String methodForSave = "MANUAL".equalsIgnoreCase(
                    veh.getDispatchMethod() == null ? "" : veh.getDispatchMethod().strip()) ? "MANUAL" : "AUTO";
            // [배차차단 저장] 프론트 전달값 정규화: 'Y' 이면 Y, 그 외(기본)는 N. (Oracle 빈문자='' = NULL 방지)
            //   TEMP→DRAFT 전환(삭제+재저장)시에도 프론트가 보존한 dispatch_blocked 값이 payload 로 전달돼 그대로 유지.
            String blockedYnForSave = "Y".equalsIgnoreCase(
                    veh.getBlockedYn() == null ? "" : veh.getBlockedYn().strip()) ? "Y" : "N";
            tmsEm.createNativeQuery("""
                INSERT INTO KNRAWMS.TMS_PS_DISPATCH_H
                  (DISPATCH_NO, DISPATCH_DT, RQSHPD, DPTNKY, DPTNM,
                   CARTYPE, STATUS, TOTAL_KG, TOTAL_CNT, CREDAT, CREUSR, DISPATCH_TYPE, LOAD_LAYOUT, NOTE, FIX_YN, DISPATCH_METHOD,
                   LOAD_KG, MATERIAL_TYPE, BLOCKED_YN)
                VALUES (?,?,?,?,?,?,'DRAFT',?,?,?,?,'GI',?,?,?,?,?,?,?)
                """)
              .setParameter(1,  dispatchNo)
              .setParameter(2,  today)
              .setParameter(3,  dt)
              .setParameter(4,  veh.getDptnky())
              .setParameter(5,  clipBytes(veh.getDptnm(), 100))   // DPTNM=VARCHAR2(100 BYTE) 초과 방지(ORA-12899)
              .setParameter(6,  veh.getCartype())
              .setParameter(7,  totalKg)
              .setParameter(8,  totalCnt)
              .setParameter(9,  today)
              .setParameter(10, "SYSTEM")
              .setParameter(11, loadLayoutJson)   // null 이면 CLOB NULL 저장
              .setParameter(12, vehNoForNote)     // [PR-B] 배차단위 차량번호(없으면 NULL)
              .setParameter(13, fixYnForSave)     // [PR-D] 배차단위 고정차량 여부('Y'/'N')
              .setParameter(14, methodForSave)    // [배차방법] AUTO/MANUAL
              .setParameter(15, loadKg)           // [대시보드] 적재가능중량(KG)=차량 LOAD_TON×1000
              .setParameter(16, materialType)     // [대시보드] 출하유형(ROLL/BOARD/OTHER)
              .setParameter(17, blockedYnForSave) // [배차차단] 높이초과 배차차단 여부('Y'/'N')
              .executeUpdate();

            // [고정차량저장진단] 각 배차(가선적번호/톤수)에 실제로 저장되는 차량번호(NOTE) 추적.
            //   서버 매칭(진단④)은 18톤에만 배정이지만 1.4톤 배차에도 차량번호가 저장된다면,
            //   프론트 저장 payload(vehicle_no)가 엉뚱한 톤수 배차에 섞여 들어온 것으로 특정된다.
            log.info("[고정차량저장진단] 배차저장 dispatchNo={}, cartype='{}', dptnm='{}', NOTE(차량번호)='{}'",
                     dispatchNo, veh.getCartype(), veh.getDptnm(), vehNoForNote == null ? "(없음)" : vehNoForNote);

            List<PsDispatchSaveRequest.ItemBlock> items = veh.getItems();
            Set<String> shpokySet   = new LinkedHashSet<>();
            List<String[]> shpdiKeys = new ArrayList<>();

            // ★ [중복 예방 — UK_PS_DISPATCH_D(DISPATCH_NO,SHPOKY,SHPOIT) 유니크 위반(ORA-00001) 근본 차단]
            //   같은 차량(dispatchNo) 안에 '동일 납품문서+품목'(SHPOKY,SHPOIT)이 2건 이상 담기면
            //   TMS_PS_DISPATCH_D INSERT 시 유니크 제약을 위반해 저장이 통째로 실패한다.
            //   (원인: 저장 전 수동 드래그로 같은 품목이 한 차량에 중복 투입되거나, 자동배차 결과에
            //    동일 품목이 2줄로 생성되는 경우 등.)
            //   → INSERT 루프에 들어가기 전에 '비분할(IS_SPLIT!=1)' 항목을 (SHPOKY,SHPOIT) 기준으로
            //     병합한다. 중복이면 수량(QTSHPO/GRSWGT/KG_WEIGHT)을 합산하여 1건만 남긴다.
            //   ※ 분할 청크(IS_SPLIT=1)는 이후 splitTmsShpdiRow 로 '신규 고유 SHPOIT'를 채번하므로
            //     여기서 병합하면 안 된다(원래 키가 같아도 저장 시점엔 서로 다른 행이 됨). → 그대로 보존.
            if (items != null && items.size() > 1) {
                java.util.LinkedHashMap<String, PsDispatchSaveRequest.ItemBlock> mergedMap =
                        new java.util.LinkedHashMap<>();
                java.util.List<PsDispatchSaveRequest.ItemBlock> deduped = new ArrayList<>();
                int mergedCount = 0;
                for (PsDispatchSaveRequest.ItemBlock it : items) {
                    boolean isSplitChunk0 = (it.getIsSplit() != null && it.getIsSplit() == 1);
                    if (isSplitChunk0) {
                        // 분할 청크는 병합 대상에서 제외(개별 보존)
                        deduped.add(it);
                        continue;
                    }
                    String k1 = firstNonBlank(it.getShpoky(), it.getOrgShpoky());
                    String k2 = firstNonBlank(it.getShpoit(), it.getOrgShpoit());
                    if (isBlank(k1) || isBlank(k2)) {
                        // 키 미비 항목은 병합 불가 → 그대로 전달(이후 루프에서 검증/예외 처리)
                        deduped.add(it);
                        continue;
                    }
                    String mk = k1 + "|" + k2;
                    PsDispatchSaveRequest.ItemBlock prev = mergedMap.get(mk);
                    if (prev == null) {
                        mergedMap.put(mk, it);
                        deduped.add(it);
                    } else {
                        // 동일 (SHPOKY,SHPOIT) 중복 → 수량 합산하여 1건으로 병합
                        double q  = (prev.getQtshpo()  == null ? 0.0 : prev.getQtshpo())
                                  + (it.getQtshpo()    == null ? 0.0 : it.getQtshpo());
                        double g  = (prev.getGrswgt()  == null ? 0.0 : prev.getGrswgt())
                                  + (it.getGrswgt()    == null ? 0.0 : it.getGrswgt());
                        double kg = (prev.getKgWeight()== null ? 0.0 : prev.getKgWeight())
                                  + (it.getKgWeight()  == null ? 0.0 : it.getKgWeight());
                        prev.setQtshpo(q);
                        prev.setGrswgt(g);
                        prev.setKgWeight(kg);
                        mergedCount++;
                        log.warn("[배차저장] 같은 차량 내 중복 품목 병합 — dispatchNo={}, SHPOKY={}, SHPOIT={} "
                                + "(합산 후 QTSHPO={}, KG_WEIGHT={}). UK_PS_DISPATCH_D 위반 예방.",
                                dispatchNo, k1, k2, q, kg);
                    }
                }
                if (mergedCount > 0) {
                    log.info("[배차저장] dispatchNo={} 중복 품목 {}건 병합 완료 ({}건 → {}건).",
                            dispatchNo, mergedCount, items.size(), deduped.size());
                    items = deduped;
                }
            }

            // ★★[근본수정 v2 — 강등 제거] 과거 PR #674 는 '같은 원본의 마지막 분할 조각'을
            //   IS_SPLIT=0 으로 강등해 원본행(원본 SHPOIT)을 그대로 STDLNR 대상으로 썼다.
            //   그러나 '같은 원본 SHPOKY/SHPOIT 를 여러 차량이 나눠 싣는' 경우(원지 1롤 원본을
            //   3~4대로 분할), 각 차량이 모두 '같은 물리 원본행(예 000010)'을 자기 STDLNR 로
            //   UPDATE 해 서로 덮어쓴다. 결과적으로 마지막 차량만 원본행을 차지하고 앞 차량들은
            //   원본행을 뺏겨 STDLNR 이 소실된다(자가검증은 커밋전 COUNT 라 각 2건으로 보이지만
            //   커밋 후엔 1건). 로그 검증: 2004731711/000010 을 261T·262T·263T 가 공유 →
            //   각 1건씩 총 7건 소실 → 미리보기 59대 ↔ 저장 53대.
            //   ⇒ 강등을 '제거'한다. 모든 분할 조각은 splitTmsShpdiRow 로 '각자 고유 신규행'을
            //      갖게 하여 차량 간 원본행 공유/덮어쓰기를 원천 차단한다. 원본잔량행 미배차는
            //      splitTmsShpdiRow 내부에서 '원본 전량 요청(splitQty>=원본잔량) 조각은 원본행을
            //      신규 SHPOIT 로 이관(rename)'하여 해결한다(아래 메서드 참조).
            //   (강등 블록 전체 삭제 — IS_SPLIT 은 호출측이 보낸 값 그대로 유지)

            if (items != null) {
                int seq = 1;
                for (PsDispatchSaveRequest.ItemBlock it : items) {
                    // ── SHPOKY / SHPOIT 검증 및 보정 ──────────────────────────────
                    //  TMS_PS_DISPATCH_D.SHPOKY / SHPOIT 는 NOT NULL(Oracle).
                    //  프론트 키 대소문자 불일치 등으로 null 이 들어오면 ORA-01400 발생.
                    //  1) shpoky 가 비어있고 orgShpoky 가 있으면 원본 값으로 보정
                    //  2) 그래도 비어있으면 어떤 항목이 잘못됐는지 명시하여 예외 → 전체 롤백
                    String shpoky = firstNonBlank(it.getShpoky(), it.getOrgShpoky());
                    String shpoit = firstNonBlank(it.getShpoit(), it.getOrgShpoit());
                    // ★[INSERT SVBELN] TMS_PS_DISPATCH_D.SVBELN(SAP 납품문서번호) 저장용 값.
                    //   · 분할행(IS_SPLIT=1): 아래 분할 분기에서 newKey[2](원본 TMS_SHPDI SVBELN DB 직조회)로 설정
                    //   · 비분할행: INSERT 직전에 shpoky(출하문서번호)로 TMS_SHPDI 를 1:1 조회(SHPOKY당 SVBELN 1:1 운영 확인)해 보강
                    //   payload it.getSvbeln() 이 있으면 우선 사용(프론트 전달값), 없으면 DB 조회값.
                    String svbelnForInsert = str(it.getSvbeln());
                    if (isBlank(shpoky) || isBlank(shpoit)) {
                        throw new IllegalArgumentException(
                            "배차 항목에 납품문서번호(SHPOKY) 또는 품목순번(SHPOIT)이 없습니다. " +
                            "[차량=" + dispatchNo + ", SKUKEY=" + str(it.getSkukey()) +
                            ", SHPOKY=" + str(it.getShpoky()) + ", SHPOIT=" + str(it.getShpoit()) + "]");
                    }

                    // ★ [분할 선처리 — 옵션 A] 이 항목이 분할 청크(IS_SPLIT=1)면, STDLNR UPDATE 전에
                    //   원본 TMS_SHPDI 에서 분할수량(QTSHPO)만큼 떼어낸 '신규 행'을 먼저 생성한다.
                    //   → 이후 STDLNR UPDATE 대상 키를 신규 행(고유 SHPOIT)으로 바꿔, 여러 차량이
                    //     동일 원본 행에 STDLNR 을 덮어써 소실되던 문제(104대→85건)를 근본 해결.
                    //   원본 미존재/수량초과 등으로 분할 불가하면 원본 키로 fallback(기존 동작 유지).
                    boolean isSplitChunk = (it.getIsSplit() != null && it.getIsSplit() == 1);
                    if (isSplitChunk) {
                        String orgSk = firstNonBlank(it.getOrgShpoky(), it.getShpoky());
                        String orgSi = firstNonBlank(it.getOrgShpoit(), it.getShpoit());
                        double splitQty = it.getQtshpo() == null ? 0.0 : it.getQtshpo();
                        String[] newKey = splitTmsShpdiRow(orgSk, orgSi, splitQty, linkMark);
                        if (newKey != null) {
                            shpoky = newKey[0];   // 신규 분할 행 SHPOKY(원본과 동일)
                            shpoit = newKey[1];   // 신규 분할 행 SHPOIT(원본 최대 +10 채번)
                            // ★[INSERT SVBELN] 분할행의 SVBELN(SAP 납품문서번호)은 원본 TMS_SHPDI 에서
                            //   DB 직조회한 newKey[2] 를 우선 사용(payload it.getSvbeln() 유실돼도 정확).
                            if (newKey.length > 2 && !isBlank(newKey[2])) svbelnForInsert = newKey[2];
                        }

                        // ── [PR② SAP 납품분할 대상 수집 — 쓰기 트랜잭션 내부에서 직접] ──────────
                        //   분할 청크(IS_SPLIT=1)는 '같은 SAP 납품문서(SVBELN)를 여러 가선적이
                        //   공유'하는 상태다(로컬 분할이 SVBELN 을 복제함). 이 상태로는 SAP 선적생성이
                        //   거부되므로, SAP 납품분할(Z_TMS_DELIVERY_SPLIT)로 떼어낼 대상을 수집한다.
                        //
                        //   ★[핵심] SAP 납품분할은 '원본에서 일부를 떼어내 신규 문서 생성'이다.
                        //     N대로 나눠 실으려면 '1대는 원본 유지, N-1대만 분할'해야 한다.
                        //     (예: 20376KG 원본을 12735+7641 2대로 → 7641만 분할, 원본엔 12735 잔류)
                        //     로컬 분할 splitTmsShpdiRow 는 '원본에서 떼어낸 조각'일 때만 신규행을
                        //     만들어 newKey!=null 을 반환하고, '원본 전량(마지막 잔량)' 청크는
                        //     분할 불필요라 newKey==null(원본 그대로 사용) 이다.
                        //     ⇒ newKey!=null 인 청크(=실제로 떼어낸 조각)만 SAP 분할 대상에 담으면
                        //       정확히 N-1건이 되어 '원본 유지분 1건'은 SAP 분할에서 제외된다.
                        //     [버그] 과거엔 IS_SPLIT=1 '모든' 청크를 담아, 같은 원본 품목(SPOSNR)을
                        //       2번(합계=원본 전량) 분할 요청 → SAP 'E: 대상 품목을 찾을 수 없습니다'.
                        //
                        //   ★[버그수정] SVBELN 은 'SAP 납품문서번호'(예:0062360825)여야 한다.
                        //     과거엔 orgSk(=ORG_SHPOKY=출하문서번호, 예:2004724442)를 보내 SAP 에
                        //     출하문서번호가 전송돼 'E: 대상 품목을 찾을 수 없습니다' 오류 발생.
                        //     SHPOKY(출하문서)와 SVBELN(납품문서)은 TMS_SHPDI 의 별개 컬럼이다.
                        //   ★[근본수정] SVBELN 우선순위:
                        //        ① newKey[2] = splitTmsShpdiRow 가 원본 TMS_SHPDI 에서 DB 직조회한 SVBELN
                        //           (가장 신뢰 가능 — 저장 payload 의 it.svbeln 이 프론트 경로에서
                        //            유실돼도 DB 원본값이라 항상 정확)
                        //        ② it.getSvbeln() = 저장 payload 로 넘어온 SVBELN
                        //        ③ (폴백 금지) 출하문서번호(orgSk)는 SAP 에 보내면 100% 오류이므로
                        //           SVBELN 을 끝내 못 구하면 '대상에서 제외'하고 경고 로그만 남긴다.
                        //   · SPOSNR   : 원본행의 SAP 품목번호(TMS_SHPDI.SPOSNR, 없으면 ORG_SHPOIT)
                        //   · SKUKEY   : 자재코드
                        //   · split_qty: 떼어낼 수량(KG) = 이 청크 QTSHPO (PR#569 로 KG 단위 정정)
                        // ★[SAP 분할 N-1 보장] 전량이관 조각(newKey[3]=="WHOLE")은 '원본 문서 자체'
                        //   이므로 SAP 납품분할 대상에서 제외한다. 포함하면 원본을 0으로 만드는 분할이
                        //   되어 SAP 가 'E: 수량변경 실패'로 거부한다(원본은 분할하지 않고 유지해야 함).
                        //   → 같은 원본 SVBELN 의 N조각 중 N-1개(실제 떼어낸 조각)만 SAP 분할 요청됨.
                        boolean isWholeRow = (newKey != null && newKey.length > 3
                                              && "WHOLE".equals(newKey[3]));
                        if (sapSplitTargetsOut != null && newKey != null && !isWholeRow
                                && !isBlank(orgSi)) {
                            String svbelnFromDb  = (newKey.length > 2) ? newKey[2] : null;   // ① DB 직조회
                            String svbelnForSap  = firstNonBlank(svbelnFromDb, it.getSvbeln());  // ①→②
                            if (!isBlank(svbelnForSap)) {
                                Map<String, Object> tgt = new LinkedHashMap<>();
                                tgt.put("SVBELN",      svbelnForSap.strip());
                                tgt.put("SPOSNR",      firstNonBlank(newKey[4], orgSi).strip());
                                tgt.put("SKUKEY",      str(it.getSkukey()));
                                tgt.put("split_qty",   toQty(it.getQtshpo()));
                                tgt.put("dispatch_no", dispatchNo);
                                // ★[분할 1:1 매칭 — ORA-00001(UK_PS_DISPATCH_D) 근본수정] 조각 고유키 전달.
                                //   같은 원본(SVBELN/SPOSNR)이 N개로 분할되면 조각들은 SPOSNR(=ORG_SHPOIT)이
                                //   전부 동일(예:000010)하다. SAP 응답(SVBELN_O)을 TMS_PS_DISPATCH_D 에 반영할 때
                                //   updateTmsSplitDocNo 가 ORG_SHPOIT 로만 매칭하면 '같은 원본의 모든 조각행'이
                                //   한꺼번에 매칭되어 첫 SVBELN_O 로 여러 행을 덮어써 UK(DISPATCH_NO,SHPOKY,SHPOIT)
                                //   위반(ORA-00001) → 분할 차량 1대 소실(59→58)이 발생했다.
                                //   splitTmsShpdiRow 가 조각마다 '고유 SHPOIT'(원본 MAX+10)를 채번해 그 키로
                                //   TMS_PS_DISPATCH_D 에 INSERT 하므로, 그 고유키(shpoky/shpoit)를 함께 넘겨
                                //   갱신 WHERE 가 '조각 1건 = 1행' 으로 정확히 매칭하도록 한다.
                                //   (NEW_SHPOKY/NEW_SHPOIT 는 SAP RFC T_DATA 입력에는 쓰이지 않는 패스스루 필드)
                                tgt.put("NEW_SHPOKY", shpoky);
                                tgt.put("NEW_SHPOIT", shpoit);
                                sapSplitTargetsOut.add(tgt);
                            } else {
                                // ③ SVBELN(납품문서번호)을 끝내 확보하지 못함 → 출하문서번호로 폴백하면
                                //    SAP 가 반드시 오류를 내므로, 요청 대상에서 제외하고 경고만 남긴다.
                                log.warn("[PsDispatch] SAP 분할대상 제외 — SVBELN(납품문서번호) 확보 실패 "
                                        + "(dispatch_no={}, ORG_SHPOKY={}, ORG_SHPOIT={}, SKUKEY={}). "
                                        + "출하문서번호 폴백은 SAP 오류를 유발하므로 전송하지 않음.",
                                        dispatchNo, orgSk, orgSi, str(it.getSkukey()));
                            }
                        }
                    }

                    // ★[INSERT SVBELN — 비분할행 보강] payload/분할분기에서 SVBELN 을 못 구했으면
                    //   (대부분 비분할 일반행) 최종 확정된 shpoky(출하문서번호)로 TMS_SHPDI 를 조회해
                    //   SVBELN(SAP 납품문서번호)을 채운다. SHPOKY당 SVBELN 1:1(운영 확인) 이므로 안전.
                    //   ※ 조회 실패/미존재 시 공백 유지(기존 동작) — INSERT 는 그대로 진행.
                    if (isBlank(svbelnForInsert) && !isBlank(shpoky)) {
                        svbelnForInsert = lookupSvbeln(shpoky, shpoit);
                    }

                    // TMS_PS_DISPATCH_D INSERT → MariaDB tmsEm
                    //  ★[중복 방어/정리] UK_PS_DISPATCH_D(DISPATCH_NO,SHPOKY,SHPOIT) 유니크 위반(ORA-00001)
                    //    등 INSERT 오류가 나면, 이 차량(dispatchNo)에 '부분 저장된' TMS_PS_DISPATCH_D/H 를
                    //    즉시 삭제(정리)한 뒤 런타임 예외를 던져 전체 트랜잭션을 롤백시킨다.
                    //    (원인: 자동배차 원지 납품분할 시 같은 원본에서 나온 조각이 같은 차량에 담겨
                    //     동일 (SHPOKY,SHPOIT) 가 중복될 수 있음. 중복 레코드가 남지 않도록 보장.)
                    try {
                        tmsEm.createNativeQuery("""
                            INSERT INTO KNRAWMS.TMS_PS_DISPATCH_D
                              (DISPATCH_NO,SEQ,SHPOKY,SHPOIT,SVBELN,SKUKEY,DESC01,
                               QTSHPO,UOMKEY,DPTNKY,DPTNM,IS_SPLIT,ORG_SHPOKY,ORG_SHPOIT,
                               GRSWGT,KG_WEIGHT)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """)
                          .setParameter(1,  dispatchNo)
                          .setParameter(2,  seq++)
                          .setParameter(3,  shpoky)
                          .setParameter(4,  shpoit)
                          .setParameter(5,  svbelnForInsert)   // ★SVBELN=SAP 납품문서번호(분할:newKey[2] / 비분할:TMS_SHPDI 조회)
                          .setParameter(6,  it.getSkukey())
                          .setParameter(7,  it.getDesc01())
                          .setParameter(8,  it.getQtshpo() == null ? 0.0 : it.getQtshpo())
                          .setParameter(9,  it.getUomkey() == null ? "KG" : it.getUomkey())
                          .setParameter(10, it.getDptnky())
                          .setParameter(11, clipBytes(it.getDptnm(), 100))   // DPTNM=VARCHAR2(100 BYTE) 초과 방지(ORA-12899)
                          .setParameter(12, it.getIsSplit() == null ? 0 : it.getIsSplit())
                          .setParameter(13, it.getOrgShpoky())
                          .setParameter(14, it.getOrgShpoit())
                          .setParameter(15, it.getGrswgt() == null ? 0.0 : it.getGrswgt())
                          .setParameter(16, it.getKgWeight() == null ? 0.0 : it.getKgWeight())
                          .executeUpdate();
                    } catch (RuntimeException insEx) {
                        // 이 차량에 부분 저장된 D/H 정리(삭제) — 중복 쓰레기 레코드 잔존 방지
                        cleanupDispatchRows(dispatchNo);
                        log.error("[배차저장] TMS_PS_DISPATCH_D INSERT 실패 → dispatchNo={} 정리(삭제) 후 롤백. "
                                + "중복키 의심: SHPOKY={}, SHPOIT={}, SKUKEY={}. 원인: {}",
                                dispatchNo, shpoky, shpoit, str(it.getSkukey()),
                                insEx.getMessage(), insEx);
                        throw new IllegalStateException(
                            "배차저장 중 중복 품목(납품문서=" + shpoky + ", 품목순번=" + shpoit
                            + ")으로 저장에 실패했습니다. 같은 차량에 동일 납품문서+품목이 중복되지 않는지 "
                            + "확인 후 다시 시도해 주세요. [차량=" + dispatchNo + "]", insEx);
                    }

                    // key[2] = SVBELN(SAP 납품문서번호) — STDLNR 매칭 3차 폴백용
                    shpdiKeys.add(new String[]{shpoky, shpoit, str(it.getSvbeln())});
                    shpokySet.add(shpoky);
                }
            }

            // TMS_SHPDI.STDLNR = DISPATCH_NO (Oracle KNRAWMS.TMS_SHPDI 업데이트)
            // ※ saveDispatch 는 @Transactional(transactionManager="tmsTransactionManager")
            //   컨텍스트에서 실행되므로, wmsPU(em)로 executeUpdate() 하면 해당 EM의
            //   트랜잭션이 없어 TransactionRequiredException 이 발생한다.
            //   TMS_SHPDI/TMS_SHPDH/PS_DISPATCH_* 는 모두 동일한 Oracle KNRAWMS DB에 존재하므로,
            //   활성 트랜잭션(tmsPU)에 속한 tmsEm 으로 갱신하여 단일 트랜잭션 일관성을 확보한다.
            // ※ 가선적 성공 시, 요청에 포함된 TMS_SHPDI(SHPOKY, SHPOIT) 행의 STDLNR 에
            //   가선적번호(dispatchNo)를 반드시 기록해야 한다.
            //   기존 'STATIT = ''NEW''' 조건은 이미 상태가 전이된 행의 STDLNR 갱신을
            //   누락시키므로 제거하고, 요청 키(SHPOKY+SHPOIT) 기준으로 갱신한다.
            int shpdiUpdated = 0;
            List<String[]> notMatched = new ArrayList<>();
            for (String[] key : shpdiKeys) {
                // 1차: 정확 매칭(SHPOKY + SHPOIT)
                //   미연동/연동 구분(DESC02: OFFLINE/ONLINE)도 함께 기록.
                int n = tmsEm.createNativeQuery("""
                    UPDATE KNRAWMS.TMS_SHPDI
                    SET STDLNR  = ?,
                        DESC02 = ?,
                        LMODAT  = TO_CHAR(SYSDATE, 'YYYYMMDD'),
                        LMOUSR  = 'WEB'
                    WHERE SHPOKY = ? AND SHPOIT = ?
                    """)
                  .setParameter(1, dispatchNo)
                  .setParameter(2, linkMark)
                  .setParameter(3, key[0])
                  .setParameter(4, key[1])
                  .executeUpdate();

                // 2차 폴백: 앞뒤 공백/좌측 0패딩 차이로 정확매칭 실패 시
                //   TRIM 및 숫자비교(SHPOIT)로 재시도 (TMS_SHPDI.SHPOIT 이 '0010' vs '10' 등
                //   포맷 차이가 있어도 동일 품목 순번을 안전하게 매칭)
                // ★★[근본수정 — 7건 소실/53대 방지] 이미 '이번 dispatchNo'로 STDLNR 이 부여된
                //   행은 다시 매칭하지 않는다(STDLNR <> ? 가드).
                //   [배경] 원지 분할 저장은 같은 원본(예 2004731301/000010)에서 신규행
                //     000030~000090 을 채번하고, PR #674 강등으로 마지막 조각은 원본행(000010)을
                //     그대로 쓴다. 이때 숫자비교 폴백 TO_NUMBER(SHPOIT)=TO_NUMBER(?) 는 '같은
                //     SHPOKY 안'에서 번호가 겹치는 다른 분할행/원본행을 '교차 매칭'할 수 있어,
                //     한 물리행이 서로 다른 key 의 UPDATE 로 두 번 덮어써진다. 그 결과 자가검증
                //     COUNT(커밋 전)=8 이지만 최종 고유행=7 로 '1건 소실'(배차된 품목이 다른
                //     차량번호로 덮여 사라짐) → 로그상 59대 저장이지만 좌측 목록 미배차 + 체감 53대.
                //     (로그 검증: 소실 7건 전부 강등 차량에서 각 1건, 정상 차량은 1차 정확매칭이라 무관.)
                //   [해결] 폴백 UPDATE 가 '이미 이번 dispatchNo 가 찍힌 행'을 다시 잡지 못하게
                //     STDLNR <> dispatchNo 조건을 추가 → 교차 덮어쓰기 차단. 1차(정확매칭)는
                //     그대로라 정상 저장 경로 영향 없음.
                if (n == 0) {
                    n = tmsEm.createNativeQuery("""
                        UPDATE KNRAWMS.TMS_SHPDI
                        SET STDLNR  = ?,
                            DESC02 = ?,
                            LMODAT  = TO_CHAR(SYSDATE, 'YYYYMMDD'),
                            LMOUSR  = 'WEB'
                        WHERE SHPOKY = ?
                          AND (STDLNR IS NULL OR TRIM(STDLNR) = '' OR STDLNR <> ?)
                          AND (SHPOIT = ?
                               OR (REGEXP_LIKE(SHPOIT, '^[0-9]+$')
                                   AND REGEXP_LIKE(?, '^[0-9]+$')
                                   AND TO_NUMBER(SHPOIT) = TO_NUMBER(?)))
                        """)
                      .setParameter(1, dispatchNo)
                      .setParameter(2, linkMark)
                      .setParameter(3, key[0] == null ? null : key[0].strip())
                      .setParameter(4, dispatchNo)                                  // STDLNR <> 이번 dispatchNo
                      .setParameter(5, key[1] == null ? null : key[1].strip())
                      .setParameter(6, key[1] == null ? null : key[1].strip())
                      .setParameter(7, key[1] == null ? null : key[1].strip())
                      .executeUpdate();
                }

                // 3차 폴백: SHPOKY 매칭 실패 시 SVBELN(SAP 납품문서번호) 기준 매칭.
                //   [개선] SAP 납품분할로 신규 생성된 문서는 프론트가 보유한 SHPOKY 와
                //   TMS_SHPDI 실제 SHPOKY 가 어긋날 수 있으나(분할 반영 타이밍/키 포맷 차이),
                //   SVBELN + SHPOIT 는 동일하므로 이를 기준으로 STDLNR 을 부여한다.
                //   → 분할문서 배차저장이 "갱신 0건"으로 전체 롤백되던 문제를 방지.
                if (n == 0 && key.length > 2 && !isBlank(key[2])) {
                    // ★[근본수정 동일 가드] SVBELN 기준 폴백도 '이미 이번 dispatchNo 가 찍힌 행'은
                    //   제외(STDLNR <> ?). 같은 SVBELN(원본+분할신규행이 SVBELN 을 공유)에서
                    //   숫자비교 폴백이 다른 분할행을 교차 매칭해 덮어쓰는 것을 차단.
                    n = tmsEm.createNativeQuery("""
                        UPDATE KNRAWMS.TMS_SHPDI
                        SET STDLNR  = ?,
                            DESC02 = ?,
                            LMODAT  = TO_CHAR(SYSDATE, 'YYYYMMDD'),
                            LMOUSR  = 'WEB'
                        WHERE SVBELN = ?
                          AND (STDLNR IS NULL OR TRIM(STDLNR) = '' OR STDLNR <> ?)
                          AND (SHPOIT = ?
                               OR (REGEXP_LIKE(SHPOIT, '^[0-9]+$')
                                   AND REGEXP_LIKE(?, '^[0-9]+$')
                                   AND TO_NUMBER(SHPOIT) = TO_NUMBER(?)))
                        """)
                      .setParameter(1, dispatchNo)
                      .setParameter(2, linkMark)
                      .setParameter(3, key[2] == null ? null : key[2].strip())
                      .setParameter(4, dispatchNo)                                  // STDLNR <> 이번 dispatchNo
                      .setParameter(5, key[1] == null ? null : key[1].strip())
                      .setParameter(6, key[1] == null ? null : key[1].strip())
                      .setParameter(7, key[1] == null ? null : key[1].strip())
                      .executeUpdate();
                    if (n > 0) {
                        log.info("[PsDispatch] saveDispatch STDLNR 3차 폴백(SVBELN) 매칭 성공 "
                                 + "svbeln={}, shpoit={} → {}건", key[2], key[1], n);
                    }
                }

                shpdiUpdated += n;
                if (n == 0) notMatched.add(key);
            }

            // 진단 로그: 저장 성공 toast 는 떴는데 미배차로 돌아오고 SAP선적탭에 안 뜨는
            //   증상의 원인 추적용 — TMS_SHPDI.STDLNR 실제 갱신 건수를 남긴다.
            log.info("[PsDispatch] saveDispatch dispatchNo={} 요청항목={} TMS_SHPDI.STDLNR 갱신={}건",
                     dispatchNo, shpdiKeys.size(), shpdiUpdated);
            if (!notMatched.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String[] k : notMatched) {
                    sb.append("[SHPOKY=").append(k[0]).append(", SHPOIT=").append(k[1])
                      .append(", SVBELN=").append(k.length > 2 ? k[2] : "").append(']');
                }
                log.warn("[PsDispatch] saveDispatch dispatchNo={} TMS_SHPDI 매칭 실패(STDLNR 미부여) {}건 → {} "
                         + "(배차완료 표시/ SAP선적탭 조회가 누락될 수 있음)",
                         dispatchNo, notMatched.size(), sb);
            }

            // ★ 저장 무결성 강제: TMS_SHPDI.STDLNR 이 한 건도 갱신되지 않았다면(=가선적번호 미부여)
            //   TMS_PS_DISPATCH_H/D 만 저장되고 배차완료 판정/ SAP선적탭 조회의 유일 기준인
            //   STDLNR 이 비어 결국 "저장 성공 toast 후 미배차로 복귀" 불일치가 발생한다.
            //   → 이 경우 예외를 던져 전체 트랜잭션을 롤백하고, 프론트에 명확한 오류를 반환한다.
            //   (기존에는 로그만 남기고 커밋되어 조용히 유령 저장이 됐음)
            if (!shpdiKeys.isEmpty() && shpdiUpdated == 0) {
                StringBuilder keyInfo = new StringBuilder();
                for (String[] k : shpdiKeys) {
                    keyInfo.append("[SHPOKY=").append(k[0]).append(", SHPOIT=").append(k[1])
                           .append(", SVBELN=").append(k.length > 2 ? k[2] : "").append(']');
                }
                throw new IllegalStateException(
                    "배차저장 실패: TMS_SHPDI 가선적번호(STDLNR) 갱신 대상이 없습니다. " +
                    "납품문서 키(SHPOKY/SHPOIT/SVBELN)가 TMS_SHPDI 와 일치하지 않습니다. " +
                    "[dispatchNo=" + dispatchNo + ", 요청항목=" + shpdiKeys.size() + "건] " + keyInfo);
            }

            // ★ 저장 직후 자가검증(SELECT): 방금 채번한 dispatchNo 로 TMS_SHPDI 에서
            //   STDLNR 이 실제로 채워졌는지 tmsEm 으로 즉시 재조회하여 로그에 남긴다.
            //   (커밋 전 상태이지만 동일 트랜잭션 내라 반영 여부 확인 가능 →
            //    UPDATE 성공/실패 및 실제 반영 건수를 운영 로그로 100% 특정)
            try {
                Object verifyCnt = tmsEm.createNativeQuery(
                        "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE STDLNR = ?")
                    .setParameter(1, dispatchNo)
                    .getSingleResult();
                log.info("[PsDispatch] saveDispatch 자가검증 — TMS_SHPDI.STDLNR='{}' 반영 행수={}",
                         dispatchNo, verifyCnt);
            } catch (Exception ve) {
                log.warn("[PsDispatch] saveDispatch 자가검증 SELECT 실패 dispatchNo={} : {}",
                         dispatchNo, ve.getMessage());
            }

            // TMS_SHPDH.VEHINO = carclass_cd (Oracle KNRAWMS.TMS_SHPDH 업데이트 → tmsEm, 위와 동일 사유)
            // ※ TMS_SHPDH 의 VEHINO/CARTON/CARNO/DRIVER/DRIVERCEL 컬럼은 Oracle 에서 NOT NULL 제약이
            //   걸려 있어 NULL 을 세팅하면 ORA-01407 이 발생한다.
            //   → NVL(?, ' ') / 리터럴 ' ' 로 NULL 을 공백 1칸으로 치환하여 제약 위반을 방지한다.
            if (!shpokySet.isEmpty()) {
                // [PR-B 고정차량 저장] CARNO 에 자동배차 후처리로 매칭된 차량번호(VHCMA.VEHICLE_NO)를 기록.
                //   · payload 에 vehicle_no 가 있으면 그 값을, 없으면(수기배차 등) 기존처럼 공백(' ') 저장.
                //   · CARNO 는 Oracle NOT NULL 이므로 NVL(?, ' ') 로 공백 치환(기존 동작 호환).
                //   → 배차확정탭 조회 시 h.CARNO 로 VHCMA 를 조인해 FIX_YN(고정차량 여부)을 가져온다.
                String vehNo = veh.getVehicleNo();
                vehNo = (vehNo == null || vehNo.isBlank()) ? null : vehNo.strip();
                String ph = shpokySet.stream().map(x -> "?").collect(Collectors.joining(","));
                var q = tmsEm.createNativeQuery(
                    "UPDATE KNRAWMS.TMS_SHPDH SET VEHINO=NVL(?, ' '), CARTON=NVL(?, ' ')," +
                    " CARNO=NVL(?, ' '), DRIVER=' ', DRIVERCEL=' '," +
                    " LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR='WEB' WHERE SHPOKY IN (" + ph + ")"
                );
                q.setParameter(1, carclassCd.isEmpty() ? null : carclassCd);
                q.setParameter(2, carclassCd.isEmpty() ? null : carclassCd);
                q.setParameter(3, vehNo);
                int idx = 4;
                for (String sk : shpokySet) { q.setParameter(idx++, sk); }
                q.executeUpdate();
            }

            saved.add(dispatchNo);
        }
        if (sapSplitTargetsOut != null) addSharedDocTargets(saved, sapSplitTargetsOut);
        return saved;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 커밋 후 검증 — SAP선적탭 미조회 근본원인 진단/방어용
    //
    // saveDispatch 는 tmsEm(tmsPU, HikariPool-TMS) 트랜잭션에서 TMS_SHPDI.STDLNR 을
    // 갱신·커밋한다. SAP선적탭은 wmsJdbc/em(wmsPU, HikariPool-WMS) 로 TMS_SHPDI 를 읽는다.
    // 두 datasource 는 동일 물리 DB(KNMESWMS/KNRATMS)이므로, tms 트랜잭션이 정상
    // 커밋되었다면 wms 읽기경로에서도 STDLNR 이 반드시 보여야 한다.
    //
    // 이 메서드는 saveDispatch **커밋 완료 후** 별도 wms 읽기경로(em)로 STDLNR 반영
    // 건수를 재조회하여, "tms 에는 썼는데 wms 경로에는 0건" 상황(=커밋 미반영/격리
    // /가상 저장)을 운영 로그로 100% 특정한다.
    //
    // ※ REQUIRES_NEW + wmsTransactionManager 로 별도 트랜잭션을 열어, 방금 커밋된
    //   최신 상태를 wms 커넥션에서 조회한다.
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "wmsTransactionManager",
                   propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
                   readOnly = true)
    public int verifyStdlnrViaWms(List<String> dispatchNos) {
        if (dispatchNos == null || dispatchNos.isEmpty()) return 0;
        int total = 0;
        for (String no : dispatchNos) {
            try {
                Object cnt = em.createNativeQuery(
                        "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE STDLNR = ?")
                    .setParameter(1, no)
                    .getSingleResult();
                int n = cnt == null ? 0 : ((Number) cnt).intValue();
                total += n;
                if (n > 0) {
                    log.info("[PsDispatch] 커밋후검증(wms경로) — TMS_SHPDI.STDLNR='{}' 조회 {}건 (정상: SAP탭 노출 가능)", no, n);
                } else {
                    log.error("[PsDispatch] 커밋후검증(wms경로) — TMS_SHPDI.STDLNR='{}' 조회 0건! "
                            + "tms 트랜잭션이 커밋됐는데도 wms 읽기경로에 보이지 않음 → "
                            + "커밋 미반영/트랜잭션 롤백/서로 다른 물리DB 의심", no);
                }
            } catch (Exception e) {
                log.warn("[PsDispatch] 커밋후검증(wms경로) 실패 dispatchNo={} : {}", no, e.getMessage());
            }
        }
        return total;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 배차 삭제 (배차대기/대시보드 물량 실시간 반영)
    //
    // ■ 문제
    //   배차 삭제 시 TMS_PS_DISPATCH_H/D 와 TMS_SHPDI.STDLNR(가선적번호)이 그대로 남아
    //   대시보드(오늘 총 물량/이번주 총 차량/운송현황/운송효율성)에 삭제분이
    //   계속 누적 집계되었다. (기존에는 delete API 자체가 없어 프론트 인메모리에서만
    //   제거되고 DB 는 정리되지 않았음)
    //
    // ■ 개선
    //   1) TMS_SHPDI.STDLNR = dispatchNo 인 행의 STDLNR 을 NULL 로 원복 → 미배차 전환
    //      (배차저장 시 STDLNR=dispatchNo 로 세팅한 것을 역방향으로 되돌림)
    //   2) TMS_SHPDH.VEHINO 원복(공백) → 저장 시 세팅한 차량정보 해제
    //   3) TMS_PS_DISPATCH_D → TMS_PS_DISPATCH_H 물리 삭제 → 대시보드 집계에서 완전히 제외
    //
    //   ※ saveDispatch 와 동일하게 tmsTransactionManager 컨텍스트에서 실행하여
    //     동일 물리 Oracle DB 를 단일 트랜잭션으로 정리한다.
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public int deleteDispatch(List<String> dispatchNos) {
        if (dispatchNos == null || dispatchNos.isEmpty()) return 0;

        int deleted = 0;
        for (String rawNo : dispatchNos) {
            String dispatchNo = rawNo == null ? "" : rawNo.strip();
            if (dispatchNo.isEmpty()) continue;

            // [정합성 방어] SAP 선적생성된 배차(STKNUM 존재)는 배차삭제를 차단한다.
            //   ■ 원칙
            //     - SAP 선적이 생성된 상태(STKNUM 채번)에서 배차만 삭제하면, SAP 에는 선적이
            //       남아있는데 TMS 는 그 연결(STDLNR/STKNUM)을 잃어 SAP↔TMS 정합성이 깨진다.
            //     - 따라서 SAP 선적이 있는 배차는 반드시 '배차확정(SAP선적) 탭 > SAP 선적삭제'로
            //       SAP 선적을 먼저 삭제(shipmentDelete: RFC I_GUBUN='D')해야 하며,
            //       일반 배차삭제 경로에서는 SAP 선적을 건드리지 않고 삭제 자체를 거부한다.
            //   ■ 구현: 삭제 전 TMS_SHPDI 에서 이 배차(STDLNR=dispatchNo)의 STKNUM 잔존을 확인,
            //     하나라도 있으면 예외를 던져 트랜잭션을 롤백하고 명확한 메시지를 반환한다.
            try {
                @SuppressWarnings("unchecked")
                List<Object> stknumRows = tmsEm.createNativeQuery(
                        "SELECT DISTINCT TRIM(COALESCE(STKNUM,'')) FROM KNRAWMS.TMS_SHPDI " +
                        "WHERE STDLNR = ? AND TRIM(COALESCE(STKNUM,'')) <> ''")
                    .setParameter(1, dispatchNo)
                    .getResultList();
                if (stknumRows != null && !stknumRows.isEmpty()) {
                    String stknums = stknumRows.stream().map(this::str)
                        .filter(s -> !s.isEmpty()).collect(Collectors.joining(", "));
                    log.warn("[PsDispatch] deleteDispatch 차단 dispatchNo={} — SAP선적번호(STKNUM={}) 존재. "
                           + "SAP 선적삭제를 먼저 수행해야 함(정합성 보호).", dispatchNo, stknums);
                    throw new IllegalStateException(
                        "SAP 선적이 생성된 배차(가선적번호 " + dispatchNo + ", SAP선적번호 " + stknums + ")는 "
                        + "배차삭제할 수 없습니다. '배차확정(SAP선적)' 탭에서 SAP 선적삭제를 먼저 수행하세요. "
                        + "(SAP↔TMS 정합성 보호를 위해 일반 배차삭제로는 SAP 선적을 삭제하지 않습니다.)");
                }
            } catch (IllegalStateException ise) {
                throw ise;   // 차단 메시지는 그대로 상위로 전파
            } catch (Exception diagEx) {
                log.warn("[PsDispatch] deleteDispatch STKNUM 확인 조회 실패(무시하고 진행): {}", diagEx.getMessage());
            }

            // ──────────────────────────────────────────────────────────────────
            // [진단 로그 - Task5] (제거됨) 배차삭제 직전의 TMS_SHPDI/TMS_PS_DISPATCH_D
            //   진단 SELECT 는 TMS_PS_DISPATCH_D 를 DISPATCH_NO=? 로 조회하면서 ORA-00932
            //   를 던졌고(실제 삭제 UPDATE/DELETE 는 성공하지만), 그 예외가 배차취소
            //   트랜잭션을 rollback-only 로 오염시켜 '배차취소 오류'를 유발했다.
            //   진단 SELECT 의 정확한 실패 토큰을 샌드박스(Oracle 미연결)에서 특정할 수
            //   없어 추측 수정이 반복되므로, 진단 목적(식별마커 CREUSR='WEB' vs
            //   'INTERFACE' 확보)이 이미 달성된 이 시점에 진단 블록을 안전하게 제거한다.
            //   (실제 삭제/원복 로직은 아래 1)~3) 에서 그대로 수행 → 기능 무영향)
            // ──────────────────────────────────────────────────────────────────

            // 1) TMS_SHPDI.STDLNR 원복 (가선적번호 해제 → 미배차 전환)
            //    저장 시 STDLNR = dispatchNo 로 기록했으므로 동일 값 기준으로 되돌린다.
            //    [버그수정] 연동구분(DESC02='OFFLINE', 미연동 배지 근거)도 함께 공백으로
            //    초기화한다. 그렇지 않으면 배차삭제로 미배차가 되어도 '미연동' 배지가
            //    납품문서 목록에 그대로 남는다. (DESC02 는 NOT NULL DEFAULT ' ' → ' ' 로 원복)
            //    [버그수정] STDLNR 은 NOT NULL 컬럼이라 NULL 로 업데이트하면 ORA-01407 발생.
            //    DESC02 와 동일하게 공백(' ') 으로 원복한다. (미배차 판정은 공백/빈값 기준)
            //    ※ STKNUM(SAP선적번호)은 여기서 건드리지 않는다. SAP 선적이 있는 배차는
            //      위 방어에서 이미 차단되므로, 이 지점에 도달한 배차는 STKNUM 이 비어 있다.
            //      (SAP 선적삭제는 오직 shipmentDelete 경로에서만 STKNUM 을 초기화한다.)
            int shpdiReverted = tmsEm.createNativeQuery("""
                UPDATE KNRAWMS.TMS_SHPDI
                SET STDLNR  = ' ',
                    DESC02  = ' ',
                    LMODAT  = TO_CHAR(SYSDATE, 'YYYYMMDD'),
                    LMOUSR  = 'WEB'
                WHERE STDLNR = ?
                """)
              .setParameter(1, dispatchNo)
              .executeUpdate();

            // 2) TMS_SHPDH.VEHINO 원복 — 삭제 배차에 속한 SHPOKY 들의 차량정보 해제
            //    TMS_PS_DISPATCH_D 에서 이 배차의 SHPOKY 목록을 구해 TMS_SHPDH 를 원복한다.
            @SuppressWarnings("unchecked")
            List<Object> shpokyRows = tmsEm.createNativeQuery(
                    "SELECT DISTINCT SHPOKY FROM KNRAWMS.TMS_PS_DISPATCH_D WHERE DISPATCH_NO = ?")
                .setParameter(1, dispatchNo)
                .getResultList();
            Set<String> shpokySet = new LinkedHashSet<>();
            for (Object o : shpokyRows) {
                String sk = str(o);
                if (!sk.isEmpty()) shpokySet.add(sk);
            }
            if (!shpokySet.isEmpty()) {
                String ph = shpokySet.stream().map(x -> "?").collect(Collectors.joining(","));
                var q = tmsEm.createNativeQuery(
                    "UPDATE KNRAWMS.TMS_SHPDH SET VEHINO=' ', CARTON=' '," +
                    " CARNO=' ', DRIVER=' ', DRIVERCEL=' '," +
                    " LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR='WEB' WHERE SHPOKY IN (" + ph + ")"
                );
                int idx = 1;
                for (String sk : shpokySet) { q.setParameter(idx++, sk); }
                q.executeUpdate();
            }

            // 3) TMS_PS_DISPATCH_D → TMS_PS_DISPATCH_H 물리 삭제 (자식 먼저)
            tmsEm.createNativeQuery(
                    "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_D WHERE DISPATCH_NO = ?")
                .setParameter(1, dispatchNo)
                .executeUpdate();
            int hDeleted = tmsEm.createNativeQuery(
                    "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO = ?")
                .setParameter(1, dispatchNo)
                .executeUpdate();

            deleted += hDeleted;
            log.info("[PsDispatch] deleteDispatch dispatchNo={} 삭제완료 "
                     + "(TMS_SHPDI.STDLNR/STKNUM 원복={}건, TMS_SHPDH 원복 SHPOKY={}건, TMS_PS_DISPATCH_H 삭제={}건)",
                     dispatchNo, shpdiReverted, shpokySet.size(), hDeleted);
        }
        return deleted;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 배차 목록 조회 (Flask api_ps_dispatch_list)
    // TMS_PS_DISPATCH_H + ds_vehicle → tmsEm
    //
    // ■ 동적 WHERE 설계 (소프트파싱용 '? IS NULL OR ...' 고정조건 제거)
    //   값이 존재하는 필터만 WHERE 절에 동적으로 추가한다.
    // ──────────────────────────────────────────────────────────────────────────

    private static final String GET_LIST_BASE_SQL =
        "SELECT h.DISPATCH_NO, h.DISPATCH_DT, h.RQSHPD," +
        "       h.DPTNKY, h.DPTNM, h.CARTYPE, h.STATUS," +
        "       h.TOTAL_KG, h.TOTAL_CNT, h.NOTE, h.CREDAT," +
        "       COALESCE(v.LOAD_TON, 0) AS LOAD_TON," +
        // [배차방법 조회] r[12] = DISPATCH_METHOD(AUTO/MANUAL). loadForEdit/listTemp 복원 시 선적목록 배지로 사용.
        "       TRIM(COALESCE(h.DISPATCH_METHOD,'')) AS DISPATCH_METHOD" +
        " FROM KNRAWMS.TMS_PS_DISPATCH_H h" +
        " LEFT JOIN KNRAWMS.TMS_DS_VEHICLE v ON v.CARTYPE = h.CARTYPE";

    private static final String GET_LIST_ORDER_BY =
        " ORDER BY h.RQSHPD DESC, h.DISPATCH_NO";

    public List<PsDispatchListResponse> getList(PsDispatchListRequest req) {
        String dateFrom   = req.normalizedDateFrom();
        String dateTo     = req.normalizedDateTo();
        String dptnky     = req.getDptnky();
        String status     = req.getStatus();
        String dispatchNo = req.getDispatchNo();

        // ── 동적 WHERE 절 구성 (값 있는 필터만 추가) ────────────────────────
        StringBuilder where = new StringBuilder();
        List<Object> params = new ArrayList<>();
        if (dateFrom != null && !dateFrom.isEmpty()) {
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" h.RQSHPD >= ?");
            params.add(dateFrom);
        }
        if (dateTo != null && !dateTo.isEmpty()) {
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" h.RQSHPD <= ?");
            params.add(dateTo);
        }
        if (dptnky != null && !dptnky.isEmpty()) {
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" (h.DPTNKY LIKE ? OR h.DPTNM LIKE ?)");
            String like = "%" + dptnky + "%";
            params.add(like); params.add(like);
        }
        if (status != null && !status.isEmpty()) {
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" h.STATUS = ?");
            params.add(status);
        } else if (dispatchNo == null || dispatchNo.isEmpty()) {
            // ★[PR-G TEMP공유] status 를 명시하지 않은 일반 목록 조회에서는 TEMP(배차저장 전) 를 제외한다.
            //   → 기존 배차목록/확정 흐름에 TEMP 가 섞이지 않도록 보장(무영향).
            //   (status='TEMP' 를 명시한 listTempDispatch 는 위 분기로 TEMP 만 조회 / dispatchNo 정확조회는
            //    loadForEdit 등에서 TEMP 단건 복원이 필요하므로 이 제외를 적용하지 않는다.)
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" h.STATUS <> 'TEMP'");
        }
        if (dispatchNo != null && !dispatchNo.isEmpty()) {
            where.append(where.length() == 0 ? " WHERE" : " AND").append(" h.DISPATCH_NO LIKE ?");
            params.add("%" + dispatchNo + "%");
        }

        String listSql = GET_LIST_BASE_SQL + where + GET_LIST_ORDER_BY;
        var q = tmsEm.createNativeQuery(listSql);
        for (int i = 0; i < params.size(); i++) {
            q.setParameter(i + 1, params.get(i));
        }

        @SuppressWarnings("unchecked")
        List<Object[]> rows = q.getResultList();
        List<PsDispatchListResponse> result = new ArrayList<>();

        for (Object[] r : rows) {
            String dno    = str(r[0]);
            double loadTon = toDouble(r[11]);
            Double loadKg  = loadTon > 0 ? Math.round(loadTon * 1000.0 * 10.0) / 10.0 : null;

            // ── Step 1: TMS_PS_DISPATCH_D → MariaDB tmsEm ──
            @SuppressWarnings("unchecked")
            List<Object[]> details = tmsEm.createNativeQuery("""
                SELECT d.ITEM_ID, d.SEQ, d.SHPOKY, d.SHPOIT, d.SKUKEY, d.DESC01,
                       d.QTSHPO, d.UOMKEY, d.DPTNKY, d.DPTNM,
                       d.IS_SPLIT, d.ORG_SHPOKY, d.ORG_SHPOIT,
                       COALESCE(d.GRSWGT,0), COALESCE(d.KG_WEIGHT,0),
                       TRIM(COALESCE(d.SVBELN,'')) AS SVBELN
                FROM KNRAWMS.TMS_PS_DISPATCH_D d
                WHERE d.DISPATCH_NO = ?
                ORDER BY d.SEQ
                """)
              .setParameter(1, dno)
              .getResultList();

            // ── Step 2: SKUKEY 목록으로 Oracle KNRAWMS.RECDI 별도 조회 ──
            Map<String, Double> recdiMap = new HashMap<>();
            if (!details.isEmpty()) {
                Set<String> skukeys = new LinkedHashSet<>();
                for (Object[] d : details) {
                    String sk = str(d[4]);
                    if (!sk.isEmpty()) skukeys.add(sk);
                }
                if (!skukeys.isEmpty()) {
                    // Oracle IN 절 1,000개 제한(ORA-01795) 회피: 1,000개 단위 청크 분할
                    final int CHUNK = 1000;
                    List<String> skList = new ArrayList<>(skukeys);
                    for (int from = 0; from < skList.size(); from += CHUNK) {
                        List<String> chunk = skList.subList(from, Math.min(from + CHUNK, skList.size()));
                        String skPh = chunk.stream().map(x -> "?").collect(Collectors.joining(","));
                        // ── [원지 롤수 정확도] SKU별 '최신 입고 1건'의 QTYRCV = 원지 1롤 단중 ──
                        //   기존엔 SKUKEY IN 조회 후 recdiMap.put 이 마지막 행으로 덮어써져
                        //   어떤 입고건이 채택될지 비결정적(이상치 혼입 가능)이었다.
                        //   배차확정 D(TMS_PS_DISPATCH_D)에는 LOTA 가 저장되지 않으므로
                        //   여기선 STATIT='FRV' 최신 입고(RECVKY DESC) 1건으로 결정적 선택
                        //   (searchDocs/sapItems 의 A안 로트조회와 동일 취지: 여러 롤 합산분 MAX 회피).
                        // [자투리재고 과소평가 방지] 최신 입고 1건(RECVKY DESC, RN=1)은 자투리(잔여)
                        //   입고 수량을 1롤 단중으로 오판할 수 있어 SKU별 MAX(QTYRCV)로 변경.
                        var recdiQ = em.createNativeQuery(
                            "SELECT rd.SKUKEY, MAX(COALESCE(rd.QTYRCV,0)) AS QTYRCV" +
                            "  FROM KNRAWMS.RECDI rd" +
                            "  WHERE rd.STATIT='FRV' AND rd.SKUKEY IN (" + skPh + ")" +
                            "  GROUP BY rd.SKUKEY"
                        );
                        int pi = 1;
                        for (String sk : chunk) recdiQ.setParameter(pi++, sk);

                        @SuppressWarnings("unchecked")
                        List<Object[]> recdiRows = recdiQ.getResultList();
                        for (Object[] rd : recdiRows) {
                            recdiMap.put(str(rd[0]), toDouble(rd[1]));
                        }
                    }
                }
            }

            // ── Step 2.5: SHPOKY+SHPOIT → Oracle KNRAWMS.TMS_SHPDI.SVBELN 별도 조회 ──
            //   [버그수정] 배차탭 '납품문서' 컬럼에 SHPOKY(출하문서번호)가 표시되던 문제.
            //     저장 테이블 TMS_PS_DISPATCH_D 에는 SVBELN(납품문서번호) 컬럼이 없어
            //     재조회 시 프론트가 SHPOKY 로 폴백(it.SVBELN||it.SHPOKY)해 출하문서번호가 보였다.
            //     SVBELN 은 TMS_SHPDI(SHPOKY+SHPOIT)의 별개 컬럼이므로 여기서 복원한다.
            //   ※ 로컬 분할행(IS_SPLIT=1)은 splitTmsShpdiRow 가 신규 SHPOIT 로 TMS_SHPDI 에
            //     원본 SVBELN 을 복제 INSERT 하므로, 저장된 SHPOKY+SHPOIT 로 동일하게 조회된다.
            Map<String, String> svbelnMap = new HashMap<>();   // key = SHPOKY|SHPOIT (정확 매칭)
            Map<String, String> svbelnByShpoky = new HashMap<>(); // key = SHPOKY (폴백: SHPOKY당 SVBELN 1:1 확인됨)
            if (!details.isEmpty()) {
                Set<String> shpokys = new LinkedHashSet<>();
                for (Object[] d : details) {
                    String sko = str(d[2]);
                    if (!sko.isEmpty()) shpokys.add(sko);
                }
                if (!shpokys.isEmpty()) {
                    final int CHUNK = 1000;   // Oracle IN 절 1,000개 제한(ORA-01795) 회피
                    List<String> skoList = new ArrayList<>(shpokys);
                    for (int from = 0; from < skoList.size(); from += CHUNK) {
                        List<String> chunk = skoList.subList(from, Math.min(from + CHUNK, skoList.size()));
                        String ph = chunk.stream().map(x -> "?").collect(Collectors.joining(","));
                        var svQ = em.createNativeQuery(
                            "SELECT i.SHPOKY, i.SHPOIT, i.SVBELN" +
                            "  FROM KNRAWMS.TMS_SHPDI i" +
                            "  WHERE i.SHPOKY IN (" + ph + ")"
                        );
                        int pi = 1;
                        for (String sko : chunk) svQ.setParameter(pi++, sko);
                        @SuppressWarnings("unchecked")
                        List<Object[]> svRows = svQ.getResultList();
                        for (Object[] sv : svRows) {
                            String sko2 = str(sv[0]);
                            String svb  = str(sv[2]);
                            String key = sko2 + "|" + str(sv[1]);
                            svbelnMap.put(key, svb);
                            // SHPOKY 단독 폴백 맵: SHPOKY당 SVBELN 1:1(운영 쿼리 확인)이므로 값 있는 것으로 채움.
                            //   (저장행 SHPOIT 와 TMS_SHPDI SHPOIT 가 어긋나 정확 키 매칭이 실패할 때 사용)
                            if (!svb.isEmpty()) svbelnByShpoky.putIfAbsent(sko2, svb);
                        }
                    }
                }
            }

            // ── Step 3: 결과 조립 ──
            int totalRoll = 0;
            List<PsDispatchListResponse.ItemDetail> items = new ArrayList<>();
            for (Object[] d : details) {
                String sk  = str(d[4]);
                String uom = str(d[7]).strip();
                double kgW = toDouble(d[14]);
                double unitW = recdiMap.getOrDefault(sk, 0.0);

                if (psIsRoll(sk)) {
                    if ("R".equals(uom))        totalRoll += (int) toDouble(d[6]);
                    else if ("KG".equals(uom)) {
                        double singleW = unitW > 0 ? unitW : 600.0;
                        if (kgW > 0) totalRoll += (int) Math.ceil(kgW / singleW);
                    }
                }

                items.add(PsDispatchListResponse.ItemDetail.builder()
                    .itemId(toLong(d[0]))
                    .seq(toInt(d[1]))
                    .shpoky(str(d[2]))
                    // SVBELN(납품문서번호) 복원 우선순위:
                    //   ★① 저장값 d.SVBELN(TMS_PS_DISPATCH_D.SVBELN, d[15]) — INSERT 시점에 채워진 값(PR#740~).
                    //       저장 테이블이 1차 진실원본이므로 가장 신뢰 가능(TMS_SHPDI 재조회 불필요/실패 무관).
                    //   ② SHPOKY|SHPOIT 정확 매칭(svbelnMap) — 구버전 저장분(d.SVBELN 공백) 폴백.
                    //   ③ SHPOKY 단독 폴백(svbelnByShpoky) — SHPOIT 어긋남(WMS 재채번) 대비. SHPOKY당 SVBELN 1:1(운영 확인).
                    //   [버그수정] 과거엔 저장된 d.SVBELN 을 안 읽고 TMS_SHPDI 재조회에만 의존 → 매핑 실패 시
                    //     납품문서번호 컬럼이 '-'(빈값)로 표시되던 문제. 저장값 1순위로 근본 해결.
                    .svbeln(
                        !str(d.length > 15 ? d[15] : "").isEmpty()
                            ? str(d[15])
                            : (!svbelnMap.getOrDefault(str(d[2]) + "|" + str(d[3]), "").isEmpty()
                                ? svbelnMap.get(str(d[2]) + "|" + str(d[3]))
                                : svbelnByShpoky.getOrDefault(str(d[2]), "")))
                    .shpoit(str(d[3]))
                    .skukey(sk)
                    .desc01(str(d[5]))
                    .qtshpo(toDouble(d[6]))
                    .uomkey(uom)
                    .dptnky(str(d[8]))
                    .dptnm(str(d[9]))
                    .isSplit(toInt(d[10]))
                    .orgShpoky(str(d[11]))
                    .orgShpoit(str(d[12]))
                    .grswgt(toDouble(d[13]))
                    .kgWeight(kgW)
                    .unitWeight(unitW)
                    .build());
            }

            result.add(PsDispatchListResponse.builder()
                .dispatchNo(dno)
                .dispatchDt(str(r[1]))
                .rqshpd(str(r[2]))
                .dptnky(str(r[3]))
                .dptnm(str(r[4]))
                .cartype(str(r[5]))
                .status(str(r[6]))
                .totalKg(toDouble(r[7]))
                .totalCnt(toInt(r[8]))
                .note(str(r[9]))
                .credat(str(r[10]))
                .loadTon(loadTon)
                .loadKg(loadKg)
                .rollCount(totalRoll)
                .dispatchMethod(str(r[12]))   // [배차방법] AUTO/MANUAL
                .items(items)
                .build());
        }
        // ★[배차진단-선적목록] 배차목록(getList) 반환 차량 수 + 적용 필터 로그.
        //   화면 '선적목록' 차량 수(예:54)가 저장 차량 수(예:59)와 다를 때,
        //   어떤 조건으로 몇 대가 반환되는지 핀포인트하기 위한 진단.
        log.info("[배차진단-선적목록] getList 반환 차량수={} (dateFrom={}, dateTo={}, status={}, dptnky={}, dispatchNo={}) — status 미지정 시 STATUS<>'TEMP' 자동적용",
                result.size(), dateFrom, dateTo,
                (status == null || status.isEmpty() ? "(미지정)" : status),
                (dptnky == null || dptnky.isEmpty() ? "(없음)" : dptnky),
                (dispatchNo == null || dispatchNo.isEmpty() ? "(없음)" : dispatchNo));
        // ★[배차진단-선적목록] 같은 날짜범위의 STATUS별 차량 수 분포 — '빠진 N대'가 어느 STATUS인지 즉시 확인.
        try {
            if (dateFrom != null && !dateFrom.isEmpty() && dateTo != null && !dateTo.isEmpty()) {
                @SuppressWarnings("unchecked")
                List<Object[]> dist = tmsEm.createNativeQuery(
                        "SELECT NVL(STATUS,'(NULL)') AS ST, COUNT(*) AS CNT " +
                        "FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE RQSHPD >= ? AND RQSHPD <= ? " +
                        "GROUP BY NVL(STATUS,'(NULL)') ORDER BY ST")
                    .setParameter(1, dateFrom).setParameter(2, dateTo)
                    .getResultList();
                StringBuilder sb = new StringBuilder();
                for (Object[] d : dist) sb.append(str(d[0])).append("=").append(str(d[1])).append(" ");
                log.info("[배차진단-선적목록] 날짜범위({}~{}) STATUS별 차량수 분포: {} (선적목록은 TEMP 제외 → DRAFT+CONFIRMED+기타 합계가 화면 수치)",
                        dateFrom, dateTo, sb.toString().trim());
            }
        } catch (Exception e) {
            log.warn("[배차진단-선적목록] STATUS 분포 조회 실패: {}", e.getMessage());
        }
        return result;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 배차 확정 (Flask api_ps_dispatch_confirm)
    // TMS_PS_DISPATCH_H.STATUS 업데이트 → MariaDB tmsEm
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public int confirmDispatch(PsDispatchConfirmRequest req) {
        List<String> nos = req.getDispatchNos();
        String ph = nos.stream().map(x -> "?").collect(Collectors.joining(","));
        var q = tmsEm.createNativeQuery(
            "UPDATE KNRAWMS.TMS_PS_DISPATCH_H SET STATUS='CONFIRMED' WHERE DISPATCH_NO IN (" + ph + ")"
        );
        for (int i = 0; i < nos.size(); i++) q.setParameter(i + 1, nos.get(i));
        return q.executeUpdate();
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 저장배차 불러오기 (편집용)
    // Flask: POST /api/ps-dispatch/load-for-edit
    //   입력 : { dispatch_nos: ["260728001T", ...] }
    //   출력 : { ok, count, vehicles:[...], search_rows:[...] }
    //
    // ※ 프론트(psopMergeRestoredVehicles / psopBuildVehicleCard)는 UPPERCASE 키를
    //    사용하므로 여기서 대문자 키 Map 으로 조립하여 반환한다.
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> loadForEdit(List<String> dispatchNos) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> vehicles   = new ArrayList<>();
        List<Map<String, Object>> searchRows = new ArrayList<>();

        if (dispatchNos == null || dispatchNos.isEmpty()) {
            out.put("ok", true);
            out.put("count", 0);
            out.put("vehicles", vehicles);
            out.put("search_rows", searchRows);
            return out;
        }

        for (String no : dispatchNos) {
            if (no == null || no.isBlank()) continue;

            // getList() 재활용 — dispatchNo 정확 일치 조회
            PsDispatchListRequest req = new PsDispatchListRequest();
            req.setDispatchNo(no.strip());
            List<PsDispatchListResponse> found = getList(req);

            // getList 는 LIKE 검색이므로 정확히 일치하는 건만 선별
            PsDispatchListResponse h = found.stream()
                .filter(x -> no.strip().equals(x.getDispatchNo()))
                .findFirst().orElse(null);
            if (h == null) continue;

            // ── items → UPPERCASE 키 Map 리스트 ──
            List<Map<String, Object>> items = new ArrayList<>();
            if (h.getItems() != null) {
                for (PsDispatchListResponse.ItemDetail it : h.getItems()) {
                    Map<String, Object> im = new LinkedHashMap<>();
                    im.put("SHPOKY",     it.getShpoky());
                    im.put("SVBELN",     it.getSvbeln());   // ★납품문서번호(SAP) — 선적목록 납품문서 패널 '납품문서번호' 컬럼 표시용(누락 시 화면 '-')
                    im.put("SHPOIT",     it.getShpoit());
                    im.put("SKUKEY",     it.getSkukey());
                    im.put("DESC01",     it.getDesc01());
                    im.put("QTSHPO",     it.getQtshpo());
                    im.put("UOMKEY",     it.getUomkey());
                    im.put("DPTNKY",     it.getDptnky());
                    im.put("DPTNM",      it.getDptnm());
                    im.put("IS_SPLIT",   it.getIsSplit());
                    im.put("ORG_SHPOKY", it.getOrgShpoky());
                    im.put("ORG_SHPOIT", it.getOrgShpoit());
                    im.put("GRSWGT",     it.getGrswgt());
                    im.put("KG_WEIGHT",  it.getKgWeight());
                    im.put("UNIT_WEIGHT",it.getUnitWeight());
                    items.add(im);

                    // search_rows (미배차 문서 테이블 동기화용)
                    Map<String, Object> sr = new LinkedHashMap<>();
                    sr.put("SHPOKY",     it.getShpoky());
                    sr.put("SVBELN",     it.getSvbeln());   // ★납품문서번호(SAP) — 미배차 문서 동기화 행에도 보존(화면 '-' 방지)
                    sr.put("SHPOIT",     it.getShpoit());
                    sr.put("SKUKEY",     it.getSkukey());
                    sr.put("DESC01",     it.getDesc01());
                    sr.put("QTSHPO",     it.getQtshpo());
                    sr.put("UOMKEY",     it.getUomkey());
                    sr.put("DPTNKY",     it.getDptnky());
                    sr.put("DPTNM",      it.getDptnm());
                    sr.put("KG_WEIGHT",  it.getKgWeight());
                    sr.put("DISPATCHED", true);
                    searchRows.add(sr);
                }
            }

            // ── [PR-B 고정차량 복원] 이 배차의 차량번호(CARNO)·고정차량여부(FIX_YN) 조회 ──
            //   ★ 차량번호는 '배차(DISPATCH_NO) 단위'로 저장된 TMS_PS_DISPATCH_H.NOTE 에서
            //     직접 가져온다(저장과 동일 단위). 기존 TMS_SHPDH.CARNO(=SHPOKY 단위)는
            //     같은 납품처가 여러 배차로 나뉠 때 차량번호가 번지는 버그가 있어 교체.
            //   · NOTE(차량번호)로 VHCMA.FIX_YN 을 조인해 고정여부 복원. (조회 전용 — 저장/엔진 무영향)
            String carnoVal = "";
            String fixYnVal  = "";
            String blockedYnVal = "N";   // [배차차단] 기본 'N' (조회 실패/레거시 무영향)
            try {
                @SuppressWarnings("unchecked")
                // [PR-B22] 폴백 제거 — 오직 '배차단위' pd.NOTE 만 사용(h.CARNO/sh.CARNO 폴백 완전 제거).
                //   이유: sh.CARNO 는 SHPOKY 단위라 같은 납품처가 여러 배차로 나뉠 때 번져(bleed),
                //   1.4톤 배차(고정 미배정 정상)에도 18톤 차량번호가 복원되어 중복 표시됐다.
                //   pd.NOTE 는 배차 1건당 1행이라 번짐이 원천 차단된다. 레거시(NOTE 공백)는 재배차 시 정상화.
                // [PR-D 고정차량 영구저장] 고정여부는 저장값(pd.FIX_YN) 우선, 레거시(공백)만 VHCMA 폴백.
                // [배차차단] BLOCKED_YN 도 함께 조회 — TEMP/DRAFT 공통으로 DISPATCH_NO 로 직접 읽는다.
                //   (searchDocs 는 i.STDLNR 조인이라 STDLNR 미채번 TEMP 는 BLOCKED_YN 을 못 가져옴 → 여기서 보강)
                List<Object[]> cf = tmsEm.createNativeQuery(
                    "SELECT TRIM(COALESCE(pd.NOTE,'')) AS CARNO, " +
                    "       CASE WHEN TRIM(COALESCE(pd.FIX_YN,'')) IN ('Y','N') THEN TRIM(pd.FIX_YN) " +
                    "            ELSE TRIM(COALESCE(vh.FIX_YN,'')) END AS FIX_YN, " +
                    "       TRIM(COALESCE(pd.BLOCKED_YN,'N')) AS BLOCKED_YN " +
                    "FROM KNRAWMS.TMS_PS_DISPATCH_H pd " +
                    "LEFT JOIN KNRAWMS.VHCMA vh ON TRIM(vh.VEHICLE_NO) = TRIM(pd.NOTE) " +
                    "     AND TRIM(COALESCE(pd.NOTE,'')) <> '' " +
                    "WHERE pd.DISPATCH_NO = ?")
                    .setParameter(1, no.strip())
                    .getResultList();
                if (cf != null && !cf.isEmpty()) {
                    carnoVal = str(cf.get(0)[0]);
                    fixYnVal = str(cf.get(0)[1]);
                    blockedYnVal = "Y".equalsIgnoreCase(str(cf.get(0)[2])) ? "Y" : "N";
                }
            } catch (Exception cfEx) {
                log.warn("[PsDispatch] loadForEdit CARNO/FIX_YN/BLOCKED_YN 조회 실패(무시) dispatchNo={} : {}",
                         no, cfEx.getMessage());
            }

            // [배차차단] 이 배차의 BLOCKED_YN 을 각 search_row 에 소급 반영 →
            //   프런트 목록(psopRenderDocTable)이 r.BLOCKED_YN='Y' 행을 주황색으로 표시.
            //   (sr 생성은 items 루프 안(위)에서 끝났으므로, 이 배차가 만든 행들에 지금 채운다)
            if ("Y".equals(blockedYnVal)) {
                for (Map<String, Object> srRow : searchRows) {
                    srRow.putIfAbsent("BLOCKED_YN", "Y");
                }
            }

            // ── vehicle 헤더 → UPPERCASE 키 Map ──
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("DISPATCH_NO", h.getDispatchNo());
            v.put("cartype",     h.getCartype());
            v.put("carclass_cd", "");
            v.put("rqshpd",      h.getRqshpd());
            v.put("dptnky",      h.getDptnky());
            v.put("dptnm",       h.getDptnm());
            v.put("total_kg",    h.getTotalKg());
            v.put("total_cnt",   h.getTotalCnt());
            v.put("load_kg",     h.getLoadKg());
            v.put("status",      h.getStatus());
            // [PR-B] 고정차량 복원 — 프론트가 v.vehicle_no / v.fix_yn 로 읽음
            v.put("vehicle_no",  carnoVal);
            v.put("fix_yn",      fixYnVal.isEmpty() ? "N" : fixYnVal);
            // [배차방법 복원] 저장된 DISPATCH_METHOD(AUTO/MANUAL) 를 프론트가 v.dispatch_method 로 읽어
            //   선적목록 '배차방법' 배지(자동/수기)로 표시. 값 없으면 기본 AUTO.
            v.put("dispatch_method",
                  (h.getDispatchMethod() == null || h.getDispatchMethod().isBlank()) ? "AUTO" : h.getDispatchMethod());
            // [배차차단] 복원 vehicle 에 BLOCKED_YN 포함 → 프런트가 TEMP 복원 시 searchRows 행에 세팅.
            v.put("blocked_yn",  blockedYnVal);
            v.put("BLOCKED_YN",  blockedYnVal);
            v.put("items",       items);
            vehicles.add(v);
        }

        out.put("ok", true);
        out.put("count", vehicles.size());
        out.put("vehicles", vehicles);
        out.put("search_rows", searchRows);
        return out;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 내부 유틸
    // ──────────────────────────────────────────────────────────────────────────
    private String str(Object o) {
        return o == null ? "" : o.toString().strip();
    }

    /** null 또는 공백 문자열 여부 */
    private boolean isBlank(String s) {
        return s == null || s.strip().isEmpty();
    }

    /** 앞에서부터 처음으로 non-blank 인 값을 반환(모두 blank 면 null) */
    private String firstNonBlank(String... vals) {
        if (vals == null) return null;
        for (String v : vals) {
            if (!isBlank(v)) return v.strip();
        }
        return null;
    }

    /**
     * Oracle VARCHAR2(BYTE) 컬럼 한도 초과 방지용 — 문자열을 최대 maxBytes(UTF-8 기준)로 안전하게 자른다.
     *  · 한글은 UTF-8 에서 글자당 3바이트이므로 단순 글자수 자르기로는 ORA-12899 를 막지 못한다.
     *  · 멀티바이트 문자가 중간에서 잘려 깨지지 않도록 '글자 경계'를 지키며 바이트 누적으로 자른다.
     *  (예: TMS_PS_DISPATCH_H.DPTNM / TMS_PS_DISPATCH_D.DPTNM = VARCHAR2(100 BYTE))
     */
    private String clipBytes(String s, int maxBytes) {
        if (s == null) return null;
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (b.length <= maxBytes) return s;
        int len = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int cb = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (len + cb > maxBytes) break;
            sb.append(c);
            len += cb;
        }
        return sb.toString();
    }

    /**
     * ★ 배차저장 분할 선처리 — 원본 TMS_SHPDI 행에서 splitQty 만큼 떼어낸 '신규 분할 행'을
     *   INSERT 하고, 원본 행 수량을 차감한 뒤 신규 행의 (SHPOKY, SHPOIT) 를 반환한다.
     *   (SapRfcService.shipmentSplitOffline 의 미연동 분할 로직을 tmsEm 동일 트랜잭션으로 이식)
     *
     *   [문제 배경] 자동배차에서 한 납품문서(원본 SHPOKY+SHPOIT)가 여러 차량으로 분할되면,
     *     기존에는 각 차량이 '동일 원본 행'에 STDLNR 을 UPDATE 로 덮어써(WHERE SHPOKY=? AND
     *     SHPOIT=?) 마지막 차량 것만 남고 앞 차량들의 STDLNR 이 소실됐다(104대→85건).
     *   [해결] 분할 청크마다 UPDATE 전에 신규 TMS_SHPDI 행(고유 SHPOIT)을 먼저 만들어,
     *     각 차량이 '자기 전용 행'에 STDLNR 을 기록하게 한다.
     *
     *   @return 신규 분할 행의 {SHPOKY, SHPOIT, SVBELN}. 원본 미존재/수량초과 등으로 분할 불가 시 null
     *           (호출측은 null 이면 원본 키로 fallback).
     *           ※ [버그수정] index[2]=SVBELN(원본 TMS_SHPDI 의 SAP 납품문서번호)을 함께 반환한다.
     *             SAP 납품분할(Z_TMS_DELIVERY_SPLIT)은 SVBELN(납품문서, 예 0062360825)을 받아야
     *             하는데, 저장 payload 의 it.svbeln 이 유실되면 출하문서번호로 폴백돼 SAP 오류가
     *             났다. 로컬 분할의 기준이 되는 '원본 행'의 SVBELN 을 DB 에서 직접 가져와 호출측에
     *             제공하면, payload 유실과 무관하게 정확한 납품문서번호를 SAP 로 보낼 수 있다.
     */
    /**
     * [중복/오류 정리] 배차저장 중 특정 차량(dispatchNo)의 TMS_PS_DISPATCH_D INSERT 가 실패하면
     * 이 메서드로 해당 배차에 '부분 저장된' 디테일(D) + 헤더(H) 레코드를 즉시 삭제한다.
     *  · 목적: UK_PS_DISPATCH_D(DISPATCH_NO,SHPOKY,SHPOIT) 유니크 위반(ORA-00001) 등으로
     *          일부 행만 들어간 상태의 '쓰레기/중복 레코드'가 테이블에 잔존하지 않도록 정리.
     *  · 호출 직후 호출측에서 예외를 다시 던지므로 전체 트랜잭션도 롤백되지만, 혹시 분할 선처리
     *    (TMS_SHPDI) 등이 별도 커밋되는 경계에서도 D/H 가 남지 않도록 명시적으로 지운다.
     *  · 같은 tmsTransactionManager(tmsEm) 컨텍스트에서 D → H 순으로 삭제(FK 역순).
     */
    private void cleanupDispatchRows(String dispatchNo) {
        if (isBlank(dispatchNo)) return;
        try {
            int d = tmsEm.createNativeQuery(
                    "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_D WHERE DISPATCH_NO=?")
                .setParameter(1, dispatchNo).executeUpdate();
            int h = tmsEm.createNativeQuery(
                    "DELETE FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO=?")
                .setParameter(1, dispatchNo).executeUpdate();
            log.warn("[배차저장] INSERT 오류 정리 — dispatchNo={} 삭제 (D={}건, H={}건)", dispatchNo, d, h);
        } catch (Exception cleanEx) {
            // 정리 자체가 실패해도 상위 예외/롤백이 최종 방어하므로 경고만 남긴다.
            log.warn("[배차저장] INSERT 오류 정리 실패(무시, 트랜잭션 롤백으로 방어) — dispatchNo={}: {}",
                     dispatchNo, cleanEx.getMessage());
        }
    }

    /**
     * ★[INSERT SVBELN — 비분할행 보강] 출하문서번호(SHPOKY)로 TMS_SHPDI 에서 SVBELN(SAP 납품문서번호)을 1건 조회한다.
     *  · SHPOKY당 SVBELN = 1:1(운영 확인) 이므로 SHPOKY 단독 조회로 안전.
     *  · 공백('')/미존재/조회오류 시에는 공백("")을 반환(호출측에서 기존대로 공백 저장).
     *    ※ 진단 SELECT 예외가 트랜잭션을 오염(rollback-only)시키는 전례가 있어, 조회 실패는
     *      삼켜서(catch) 공백 반환하고 저장 흐름에 영향을 주지 않도록 한다.
     */
    private String lookupSvbeln(String shpoky, String shpoit) {
        if (isBlank(shpoky) || isBlank(shpoit)) return "";
        try {
            // 납품분할 후에는 한 출하문서에 여러 납품문서번호가 있으므로 품목순번까지 맞춰 찾는다.
            List<?> rows = tmsEm.createNativeQuery(
                    "SELECT TRIM(SVBELN) FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? AND SHPOIT=?")
                .setParameter(1, shpoky.strip()).setParameter(2, shpoit.strip())
                .getResultList();
            if (!rows.isEmpty()) {
                String svb = str(rows.get(0));
                if (!isBlank(svb)) return svb.strip();
            }
        } catch (Exception e) {
            log.warn("[PsDispatch] INSERT SVBELN 보강 조회 실패(SHPOKY={}) → 공백 저장: {}", shpoky, e.getMessage());
        }
        return "";
    }

    /**
     * 한 납품문서를 여러 차량이 나눠 실으면 한 차량은 원본번호(잔량)를 유지하고 나머지만 SAP 분할한다.
     * (SAP 선적은 납품문서 단위라 번호를 공유하면 선적할 수 없다)
     *
     * <p>원본에 품목이 가장 많이 걸친 차량이 원본을 유지해야 수량이 0이 되는 품목이 가장 적다. 그 차량의
     * 수량분할 조각이 이미 대상에 있으면 뺀다. 이번 저장 밖의 차량·미배차 행이 같은 문서를 쓰면 조각은
     * 그대로 분할하고, 이전에 저장된 차량이 원본을 유지한다. 생활용품(SKUG05=20)은 제외한다.</p>
     */
    private void addSharedDocTargets(List<String> saved, List<Map<String, Object>> targets) {
        if (saved.isEmpty()) return;
        tmsEm.flush();
        Set<String> pieces = new HashSet<>();   // 수량분할로 이미 대상에 담긴 조각
        for (Map<String, Object> t : targets) pieces.add(str(t.get("NEW_SHPOKY")) + "|" + str(t.get("NEW_SHPOIT")));

        Set<String> seen = new HashSet<>();
        Map<String, Map<String, List<Object[]>>> byDoc = new LinkedHashMap<>();   // SVBELN → 가선적(미배차는 "") → 행
        for (int from = 0; from < saved.size(); from += 900) {
            List<String> part = saved.subList(from, Math.min(from + 900, saved.size()));
            var q = tmsEm.createNativeQuery(
                "SELECT i.SVBELN, i.STDLNR, i.SHPOKY, i.SHPOIT, TRIM(i.SPOSNR), i.SKUKEY, i.QTSHPO " +
                "  FROM KNRAWMS.TMS_SHPDI i " +
                " WHERE i.STATIT NOT IN ('FCO','FCN') AND TRIM(i.SVBELN) IS NOT NULL " +
                "   AND COALESCE(TRIM(i.SKUG05),' ') <> '20' " +
                "   AND i.SVBELN IN (SELECT s.SVBELN FROM KNRAWMS.TMS_SHPDI s WHERE s.STDLNR IN (" +
                part.stream().map(x -> "?").collect(Collectors.joining(",")) + ")) " +
                " ORDER BY i.SVBELN, i.STDLNR, i.SHPOIT");
            for (int i = 0; i < part.size(); i++) q.setParameter(i + 1, part.get(i));
            @SuppressWarnings("unchecked")
            List<Object[]> rows = q.getResultList();
            for (Object[] r : rows) {
                if (!seen.add(rowKey(r))) continue;
                byDoc.computeIfAbsent(str(r[0]).strip(), k -> new LinkedHashMap<>())
                     .computeIfAbsent(str(r[1]).strip(), k -> new ArrayList<>()).add(r);
            }
        }
        Set<String> keptPieces = new HashSet<>();
        byDoc.forEach((svbeln, byVeh) -> {
            boolean outside = !saved.containsAll(byVeh.keySet());
            byVeh.remove("");
            if (outside) {   // 원본이 이번 저장 밖에도 남으므로 조각은 원본을 유지할 수 없다
                byVeh.values().forEach(rs -> rs.removeIf(r -> pieces.contains(rowKey(r))));
                byVeh.values().removeIf(List::isEmpty);
            }
            if (byVeh.size() < 2) return;
            String keeper = byVeh.keySet().stream().filter(no -> !saved.contains(no)).findFirst().orElse(null);
            if (keeper == null) {
                long best = -1;
                for (Map.Entry<String, List<Object[]>> e : byVeh.entrySet()) {
                    long items = e.getValue().stream().map(this::sapPosnr).distinct().count();
                    long whole = e.getValue().stream().filter(r -> !pieces.contains(rowKey(r))).count();
                    long score = items * 100_000 + whole;   // 품목 수가 같으면 잔량을 가진 차량
                    if (score > best) { best = score; keeper = e.getKey(); }
                }
            }
            int added = 0;
            for (Map.Entry<String, List<Object[]>> e : byVeh.entrySet()) {
                if (e.getKey().equals(keeper)) {
                    e.getValue().forEach(r -> keptPieces.add(rowKey(r)));
                    continue;
                }
                if (!saved.contains(e.getKey())) continue;
                for (Object[] r : e.getValue()) {
                    if (pieces.contains(rowKey(r))) continue;
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("SVBELN",      svbeln);
                    t.put("SPOSNR",      sapPosnr(r));
                    t.put("SKUKEY",      str(r[5]));
                    t.put("split_qty",   toQty(r[6]));
                    t.put("dispatch_no", e.getKey());
                    t.put("NEW_SHPOKY",  str(r[2]).strip());
                    t.put("NEW_SHPOIT",  str(r[3]).strip());
                    targets.add(t);
                    added++;
                }
            }
            if (added > 0) log.info("[PsDispatch] 공유 납품문서 {} — 원본유지={}, 차량={}, 추가분할={}건",
                                    svbeln, keeper, byVeh.keySet(), added);
        });
        targets.removeIf(t -> keptPieces.contains(str(t.get("NEW_SHPOKY")) + "|" + str(t.get("NEW_SHPOIT"))));
    }

    /** addSharedDocTargets 조회행의 고유키(SHPOKY|SHPOIT) */
    private String rowKey(Object[] r) { return str(r[2]).strip() + "|" + str(r[3]).strip(); }

    /** addSharedDocTargets 조회행의 SAP 품목번호 */
    private String sapPosnr(Object[] r) { return firstNonBlank(str(r[4]), str(r[3])).strip(); }

    /** 수량 최소단위 — SAP 납품수량(LFIMG)과 같은 소수 3자리. */
    private static final BigDecimal QTY_UNIT = new BigDecimal("0.001");

    private static BigDecimal toQty(Object v) {
        if (v == null) return BigDecimal.ZERO;
        BigDecimal q = new BigDecimal(v.toString().trim()).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros();
        return q.scale() < 0 ? q.setScale(0) : q;   // 1E+1 표기 방지
    }

    private String[] splitTmsShpdiRow(String orgShpoky, String orgShpoit, double splitQty, String linkMark) {
        if (isBlank(orgShpoky) || isBlank(orgShpoit) || splitQty <= 0) return null;
        String shpokyT = orgShpoky.strip();
        String shpoitT = orgShpoit.strip();

        // 1) 원본 행 조회 (정확 매칭 → 실패 시 SHPOIT 숫자 매칭)
        //    ※ SVBELN(SAP 납품문서번호)도 함께 조회 → 호출측 SAP 분할대상 SVBELN 보강용.
        //    ※ QTYORG(주문수량)도 조회 → 신규 분할행/원본 차감에 QTSHPO 와 동일하게 분할 반영.
        List<?> orgRows = tmsEm.createNativeQuery(
                "SELECT SHPOKY, SHPOIT, QTSHPO, TRIM(COALESCE(SVBELN,'')), COALESCE(QTYORG,0), TRIM(SPOSNR) FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? AND SHPOIT=?")
            .setParameter(1, shpokyT).setParameter(2, shpoitT)
            .getResultList();
        if (orgRows.isEmpty()) {
            orgRows = tmsEm.createNativeQuery(
                    "SELECT SHPOKY, SHPOIT, QTSHPO, TRIM(COALESCE(SVBELN,'')), COALESCE(QTYORG,0), TRIM(SPOSNR) FROM KNRAWMS.TMS_SHPDI " +
                    " WHERE SHPOKY=? AND REGEXP_LIKE(SHPOIT,'^[0-9]+$') AND REGEXP_LIKE(?,'^[0-9]+$') " +
                    "   AND TO_NUMBER(SHPOIT)=TO_NUMBER(?)")
                .setParameter(1, shpokyT).setParameter(2, shpoitT).setParameter(3, shpoitT)
                .getResultList();
        }
        if (orgRows.isEmpty()) {
            log.warn("[PsDispatch] 분할 선처리 — 원본 TMS_SHPDI 없음(SHPOKY={}, SHPOIT={}) → 원본키 fallback",
                     orgShpoky, orgShpoit);
            return null;
        }
        Object[] row = (Object[]) orgRows.get(0);
        String realShpoky = str(row[0]);
        String realShpoit = str(row[1]);
        String realSvbeln = row.length > 3 ? str(row[3]) : "";   // 원본 SVBELN(DB 직조회)
        String sapPosnr   = isBlank(str(row[5])) ? realShpoit : str(row[5]);   // SAP 품목번호(SHPOIT 와 다를 수 있음)
        // 소수 수량(예: 13.2R)을 버리지 않는다. 버리면 그만큼 원본행에 미배차 잔량으로 남는다.
        BigDecimal orgQty    = toQty(row[2]);
        BigDecimal splitQtyD = toQty(splitQty);
        if (splitQtyD.signum() <= 0) return null;
        // ★★[근본수정 v2] 원본 전량을 이 차량이 가져가는 경우(splitQty>=원본잔량)
        //   과거엔 null 을 반환해 '원본행(원본 SHPOIT)을 그대로' STDLNR 대상으로 썼다.
        //   그러나 같은 원본 SHPOKY 를 여러 차량이 나눠 실으면, 각 차량의 '마지막(전량) 조각'이
        //   모두 같은 물리 원본행을 가리켜 STDLNR 을 서로 덮어써 소실된다(로그 검증: 7건 소실).
        //   ⇒ 전량 조각도 '원본행을 새 고유 SHPOIT 로 이관(rename)'하여 차량별 고유행으로 만든다.
        //     원본 SHPOIT 자체가 사라지므로 '미배차 원본잔량행' 문제도 동시에 해소된다.
        //     (수량 차감/신규 INSERT 가 아니라 '기존 원본행의 SHPOIT 만 신규번호로 UPDATE'.)
        //   잔량이 최소단위(0.001) 이하면 반올림 오차이므로 전량으로 본다.
        boolean takeWholeRow = orgQty.subtract(splitQtyD).compareTo(QTY_UNIT) <= 0;

        // 2) 신규 SHPOIT 채번: ★항상 같은 SHPOKY 내 MAX(SHPOIT) + 10 으로 채번한다.
        //   [버그수정] 과거엔 MAX 조회가 예외로 실패하면 maxItem=원본 SHPOIT(realShpoit)로
        //     fallback 했다. 예) 원본 000010 → maxItem=10 → 000020 채번 → 이미 존재하는
        //     000020 과 충돌 → ORA-00001(UK_PS_DISPATCH_D). (SHPOKY=2004711815 는 000010/
        //     000020/000030 이 이미 존재했음) 또한 같은 트랜잭션에서 직전에 INSERT 한 분할행이
        //     MAX 에 잡히도록 flush 후 조회하고, 혹시 모를 충돌에 대비해 이미 존재하면 +10 씩
        //     올려 비어있는 번호를 찾는다(원본 SHPOIT fallback 금지).
        //   · 반드시 'MAX(SHPOIT)+10' 기준 → 원본 품목순번과 무관하게 항상 최대값 뒤에 채번.
        tmsEm.flush();   // 같은 트랜잭션의 직전 분할행 INSERT 가 MAX 집계에 반영되도록
        long maxItem = 0L;
        try {
            Object mx = tmsEm.createNativeQuery(
                    "SELECT NVL(MAX(TO_NUMBER(SHPOIT)),0) FROM KNRAWMS.TMS_SHPDI " +
                    " WHERE SHPOKY=? AND REGEXP_LIKE(SHPOIT,'^[0-9]+$')")
                .setParameter(1, realShpoky.strip())
                .getSingleResult();
            maxItem = mx == null ? 0L : (long) Math.floor(Double.parseDouble(mx.toString()));
        } catch (Exception e) {
            // ★ MAX 조회 실패 시에도 원본 SHPOIT 로 fallback 하지 않는다(중복 유발 원인이었음).
            //   재조회 불가면 아래 존재여부 루프가 비어있는 번호를 안전하게 찾는다.
            log.warn("[PsDispatch] 분할 SHPOIT MAX 조회 실패(SHPOKY={}) → 0 기준 + 존재여부 탐색으로 채번: {}",
                     realShpoky, e.getMessage());
            maxItem = 0L;
        }
        int  width     = realShpoit.trim().length() > 0 ? realShpoit.trim().length() : 6;
        // MAX+10 부터 시작하되, 만일 이미 존재하는 번호면 비어있을 때까지 +10 씩 증가(최대 1000회 방어).
        long newItemNo = maxItem + 10;
        String newShpoit = String.format("%0" + width + "d", newItemNo);
        for (int guard = 0; guard < 1000; guard++) {
            Object cnt = tmsEm.createNativeQuery(
                    "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI " +
                    " WHERE SHPOKY=? AND REGEXP_LIKE(SHPOIT,'^[0-9]+$') AND TO_NUMBER(SHPOIT)=?")
                .setParameter(1, realShpoky.strip())
                .setParameter(2, newItemNo)
                .getSingleResult();
            long exists = cnt == null ? 0L : (long) Math.floor(Double.parseDouble(cnt.toString()));
            if (exists == 0L) break;    // 비어있는 번호 확보
            newItemNo += 10;            // 이미 존재 → 다음 후보
            newShpoit = String.format("%0" + width + "d", newItemNo);
        }

        // ★★[근본수정 v2] 전량 조각(takeWholeRow): 신규 INSERT/차감 대신 '원본행의 SHPOIT 를
        //   방금 채번한 신규 고유번호로 UPDATE(이관)'한다. 수량은 그대로(원본 전량) 유지.
        //   → 이 차량만의 고유 행이 되어 다른 차량과 STDLNR 을 공유/덮어쓰지 않고, 원본 SHPOIT
        //     자체가 사라져 '미배차 원본잔량행'도 남지 않는다. SPOSNR(원본 품목순번)은 SAP 분할
        //     기준이므로, 비어 있으면 원본 SHPOIT 로 보존해 둔다(신규 INSERT 경로와 동일 규칙).
        if (takeWholeRow) {
            int renamed = tmsEm.createNativeQuery(
                    "UPDATE KNRAWMS.TMS_SHPDI " +
                    " SET SHPOIT = ?, " +
                    "     SPOSNR = COALESCE(NULLIF(TRIM(SPOSNR),''), ?), " +
                    "     DESC02 = ?, " +
                    "     LMODAT = TO_CHAR(SYSDATE,'YYYYMMDD'), LMOTIM = TO_CHAR(SYSDATE,'HH24MISS'), " +
                    "     LMOUSR = 'WEB' " +
                    " WHERE SHPOKY = ? AND SHPOIT = ?")
                .setParameter(1, newShpoit)
                .setParameter(2, realShpoit)   // SPOSNR 폴백값: 원본 품목순번
                .setParameter(3, linkMark)     // DESC02: OFFLINE/ONLINE
                .setParameter(4, realShpoky)
                .setParameter(5, realShpoit)
                .executeUpdate();
            tmsEm.flush();   // 이후 같은 트랜잭션의 MAX(SHPOIT)/조회에 이관 결과가 반영되도록
            log.info("[PsDispatch] 분할 선처리(전량이관) — 원본({}/{}, {}) → 신규SHPOIT({}/{}) UPDATE={}건, SVBELN={}",
                     realShpoky, realShpoit, orgQty, realShpoky, newShpoit, renamed, realSvbeln);
            // ───────────────────────────────────────────────────────────────────
            // [진단-전량이관생존] 전량이관으로 만든 신규행(realShpoky/newShpoit)이 방금 DB에
            //   실제로 존재하는지(이관 성공 직후) + 같은 SHPOKY 의 전체 SHPOIT 분포를 즉시 확인.
            //   목적: 'WMS 수신 RFC 이전, TMS 분할 처리 단계'에서 전량이관행이 소멸/덮어쓰기
            //   되는지(= 59→58 근원) 를 각 전량이관 시점에 포착. SELECT 전용(데이터 불변).
            //   원인 확정 후 제거 예정(진단 전용).
            // ───────────────────────────────────────────────────────────────────
            try {
                Object survCnt = tmsEm.createNativeQuery(
                        "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? AND SHPOIT=?")
                    .setParameter(1, realShpoky.strip())
                    .setParameter(2, newShpoit)
                    .getSingleResult();
                @SuppressWarnings("unchecked")
                java.util.List<Object[]> dist = tmsEm.createNativeQuery(
                        "SELECT SHPOIT, TO_CHAR(STDLNR), SVBELN, SPOSNR, STATIT, QTSHPO " +
                        "  FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? ORDER BY SHPOIT")
                    .setParameter(1, realShpoky.strip())
                    .getResultList();
                StringBuilder sb = new StringBuilder();
                for (Object[] r : dist) {
                    sb.append("\n    SHPOIT=").append(str(r[0]))
                      .append(" STDLNR=").append(str(r[1]))
                      .append(" SVBELN=").append(str(r[2]))
                      .append(" SPOSNR=").append(str(r[3]))
                      .append(" STATIT=").append(str(r[4]))
                      .append(" QTSHPO=").append(str(r[5]));
                }
                log.info("[진단-전량이관생존] 전량이관 직후 신규행({}/{}) 존재={}건. "
                        + "같은 SHPOKY({}) 전체 SHPOIT 분포({}행):{}",
                        realShpoky, newShpoit, str(survCnt), realShpoky, dist.size(), sb.toString());
            } catch (Exception diagEx) {
                log.warn("[진단-전량이관생존] 생존검증 SELECT 실패(무해): {}", diagEx.getMessage());
            }
            if (renamed == 0) return null;   // 이관 실패 시 원본키 fallback(기존 동작)
            // ★[SAP 분할 제외 마커] 4번째 요소 "WHOLE" = '전량이관 조각(=원본 문서 자체)'.
            //   SAP 납품분할(Z_TMS_DELIVERY_SPLIT)은 'N조각이면 N-1개만 분할, 마지막 1개(원본
            //   잔량)는 원본 문서에 남겨야' 성공한다. 전량이관 조각은 원본을 '떼어내는' 것이 아니라
            //   '원본행을 그대로 가져가는(이름만 바꾼)' 것이므로 SAP 분할 대상에서 반드시 제외해야
            //   한다. 포함하면 원본을 0으로 만드는 분할이 되어 마지막 건이 SAP 'E: 수량변경 실패'.
            //   (로그 검증: SVBELN 0824050682(27) 에 9+9+9 전량 분할 요청 → 3번째 E 실패.)
            //   호출측(saveDispatch)은 newKey[3]=="WHOLE" 이면 sapSplitTargetsOut 에 담지 않는다.
            return new String[]{realShpoky, newShpoit, realSvbeln, "WHOLE", sapPosnr};
        }

        // 3) 신규 분할 행 INSERT (원본 행 복제 + SHPOIT 신규 / 분할수량 / STDLNR 공백 / 마커)
        //  ★[방안 A] SPOSNR(원본 품목순번) 보존 — SAP 납품분할(Z_TMS_DELIVERY_SPLIT)은
        //    '원본 납품문서의 원본 품목순번(SPOSNR)' 기준으로만 분할 가능하다. 그런데 신규
        //    분할행의 SHPOIT 은 MAX(SHPOIT)+10 으로 새로 채번되므로(예:000110), 이를 SAP 에
        //    SPOSNR 로 보내면 'E: 대상 품목을 찾을 수 없습니다'/'분할수량 초과' 오류가 난다.
        //    → 신규 분할행의 SPOSNR 컬럼에 '원본 SHPOIT(realShpoit)' 를 저장해 둔다.
        //      (원본행의 SPOSNR 이 이미 채워져 있으면 그 값을, 비어있으면 원본 SHPOIT 를 승계)
        //    이후 선적생성 사전분할(splitSharedSvbelnForStdlnr)이 이 SPOSNR 을 SAP 입력
        //    품목순번으로 사용하여 올바르게 분할한다. (SHPOIT 은 TMS 내부 고유키로 유지)
        // ★[원본 데이터 유지] 신규 분할행이 원본의 쪼개기 데이터를 유지하도록 원본 컬럼을
        //   그대로 복제한다. 과거엔 일부 컬럼만 복제(나머지는 NOT NULL DEFAULT 0/공백으로 유입)
        //   하여 QTYORG(주문수량)/단위·중량·SAP참조 컬럼이 유실됐다.
        //   · 수량 컬럼 QTSHPO, QTYORG : 분할수량(splitQtyD)으로 신규행 등록(원본은 아래서 차감)
        //     — HL(SKUG05='20') 품목은 납품수량 원천이 QTYORG 이므로 QTSHPO 와 동일하게 분할.
        //   · 나머지 원본 속성/단위/중량/SAP참조 컬럼(QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01,
        //     GRSWGT, NETWGT, WGTUNT, LOTA06, LOTA17, AWMSNO, SEBELN, SEBELP, SSORNU, SSORIT,
        //     SAPSTS)은 원본 행 값을 그대로 SELECT 복제.
        int ins = tmsEm.createNativeQuery(
                "INSERT INTO KNRAWMS.TMS_SHPDI " +
                " (SHPOKY, SHPOIT, SPOSNR, SKUKEY, DESC01, DESC02, SKUG05, MEASKY, UOMKEY, " +
                "  QTSHPO, QTYORG, QTALOC, QTJCMP, QTSHPD, STATIT, STDLNR, SVBELN, " +
                "  QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01, GRSWGT, NETWGT, WGTUNT, " +
                "  LOTA01, LOTA02, LOTA03, LOTA06, LOTA17, TLOTA01, TLOTA02, ALSTKY, " +
                "  AWMSNO, SEBELN, SEBELP, SSORNU, SSORIT, SAPSTS, " +
                "  CREDAT, CRETIM, CREUSR, LMODAT, LMOTIM, LMOUSR) " +
                "SELECT SHPOKY, ?, COALESCE(NULLIF(TRIM(SPOSNR),''), ?), SKUKEY, DESC01, ?, SKUG05, MEASKY, UOMKEY, " +
                "       ?, ?, 0, 0, 0, STATIT, ' ', SVBELN, " +
                "       QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01, GRSWGT, NETWGT, WGTUNT, " +
                "       LOTA01, LOTA02, LOTA03, LOTA06, LOTA17, TLOTA01, TLOTA02, ALSTKY, " +
                "       AWMSNO, SEBELN, SEBELP, SSORNU, SSORIT, SAPSTS, " +
                "       TO_CHAR(SYSDATE,'YYYYMMDD'), TO_CHAR(SYSDATE,'HH24MISS'), 'WEB', " +
                "       TO_CHAR(SYSDATE,'YYYYMMDD'), TO_CHAR(SYSDATE,'HH24MISS'), 'WEB' " +
                "  FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? AND SHPOIT=?")
            .setParameter(1, newShpoit)
            .setParameter(2, realShpoit)            // SPOSNR 폴백값: 원본 품목순번
            .setParameter(3, linkMark)              // DESC02: OFFLINE/ONLINE
            .setParameter(4, splitQtyD)             // QTSHPO = 분할수량
            .setParameter(5, splitQtyD)             // QTYORG = 분할수량(원본 주문수량에서 분할 반영)
            .setParameter(6, realShpoky)
            .setParameter(7, realShpoit)
            .executeUpdate();

        // 4) 원본 행 수량 차감 (QTSHPO, QTYORG 동시 차감 — 분할 전·후 수량 합 보존)
        //   QTYORG 는 음수 방지를 위해 GREATEST(QTYORG - split, 0) 로 하한 0 처리.
        tmsEm.createNativeQuery(
                "UPDATE KNRAWMS.TMS_SHPDI SET QTSHPO = QTSHPO - ?, " +
                " QTYORG = GREATEST(COALESCE(QTYORG,0) - ?, 0), " +
                " LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR='WEB' WHERE SHPOKY=? AND SHPOIT=?")
            .setParameter(1, splitQtyD)
            .setParameter(2, splitQtyD)
            .setParameter(3, realShpoky)
            .setParameter(4, realShpoit)
            .executeUpdate();

        log.info("[PsDispatch] 분할 선처리 — 원본({}/{}, {}) → 신규({}/{}, {}) INSERT={}건, 원본잔량={}, SVBELN={}",
                 realShpoky, realShpoit, orgQty, realShpoky, newShpoit, splitQtyD, ins, orgQty.subtract(splitQtyD), realSvbeln);
        // [진단 로그 - Task5] (제거됨) 신규 분할행 저장확인 진단 SELECT. 식별 마커
        //   (CREUSR='WEB', STATIT='NEW', SPOSNR=원본순번 보존)는 이미 운영 로그로 확정됐고,
        //   진단 로그 전반이 반복적으로 트랜잭션을 오염시킨 전례가 있어 일관되게 제거한다.
        //   (실제 분할 INSERT/차감 로직은 위에서 그대로 수행 → 기능 무영향)
        if (ins == 0) return null;
        // index[2]=SVBELN(원본 TMS_SHPDI 의 SAP 납품문서번호) — 호출측 SAP 분할대상 SVBELN 보강용.
        // index[4]=SAP 품목번호 — 이미 분할된 문서를 다시 나눌 때 SHPOIT 는 SAP 품목번호가 아니다.
        return new String[]{realShpoky, newShpoit, realSvbeln, "", sapPosnr};
    }

    private double toDouble(Object o) {
        if (o == null) return 0.0;
        try { return Double.parseDouble(o.toString()); }
        catch (Exception e) { return 0.0; }
    }

    private int toInt(Object o) {
        if (o == null) return 0;
        try { return (int) Math.round(toDouble(o)); }
        catch (Exception e) { return 0; }
    }

    private Long toLong(Object o) {
        if (o == null) return null;
        try { return Long.parseLong(o.toString()); }
        catch (Exception e) { return null; }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // [대시보드 지표] 배차 저장 시 LOAD_KG / MATERIAL_TYPE 산출 헬퍼
    // ──────────────────────────────────────────────────────────────────────────

    /** 차종(CARTYPE)별 적재가능중량(KG) 조회.
     *  차량유형관리(TMS_DS_VEHICLE)의 실제 적재가능중량(LOAD_TON, ton)을 CARTYPE 로
     *  조회해 ×1000 → KG 반환. 미조회/0 이면 null(= 적재율 계산 제외, '데이터없음').
     *  ※ 적재율 지표(TOTAL_KG/LOAD_KG)의 분모. (사용자 확인: B안 = 차량유형관리 실제값) */
    private Double resolveLoadKgByCartype(String cartype) {
        String ct = (cartype == null) ? "" : cartype.strip();
        if (ct.isEmpty()) return null;
        try {
            // TMS_DS_VEHICLE.CARTYPE = 차종명(예: '11톤'). LOAD_TON(ton) → ×1000(KG).
            @SuppressWarnings("unchecked")
            List<Object> rs = tmsEm.createNativeQuery(
                    "SELECT LOAD_TON FROM KNRAWMS.TMS_DS_VEHICLE WHERE CARTYPE = ?")
                .setParameter(1, ct)
                .setMaxResults(1)
                .getResultList();
            if (rs == null || rs.isEmpty() || rs.get(0) == null) return null;
            double loadTon = toDouble(rs.get(0));
            if (loadTon <= 0) return null;
            return Math.round(loadTon * 1000.0 * 10.0) / 10.0;   // KG (소수 1자리)
        } catch (Exception e) {
            log.warn("[대시보드] LOAD_KG 조회 실패 cartype={}: {}", ct, e.getMessage());
            return null;
        }
    }

    /** 배차 품목(SKUKEY)으로 출하유형(MATERIAL_TYPE) 판정.
     *  - 롤(원지): SKUKEY 17자 이상 & [8]='-' & slice(13,17)='0000' → ROLL
     *  - 판지    : SKUKEY 17자 이상 & [8]='-' & slice(13,17) 숫자4자리(≠0000) → BOARD
     *  - 혼재/미상: OTHER
     *  (대시보드 '출하유형별 총물량' 은 CARTYPE 기준으로 집계하므로 적재율엔 무영향,
     *   출하유형 분류/확장용으로 저장) */
    private String resolveMaterialType(List<PsDispatchSaveRequest.ItemBlock> items) {
        if (items == null || items.isEmpty()) return "OTHER";
        boolean hasRoll = false, hasBoard = false;
        for (PsDispatchSaveRequest.ItemBlock it : items) {
            String sk = it.getSkukey() == null ? "" : it.getSkukey().strip();
            if (sk.length() < 17 || sk.charAt(8) != '-') continue;
            String lp = sk.substring(13, 17);
            if ("0000".equals(lp)) hasRoll = true;
            else if (lp.matches("\\d{4}")) hasBoard = true;
        }
        if (hasRoll && !hasBoard) return "ROLL";
        if (hasBoard && !hasRoll) return "BOARD";
        return "OTHER";   // 혼재 또는 미상
    }

    // ────────────────────────────────────────────────────────────────────────
    // [A안] SAP 납품분할 '반영 중' 건수 조회 (조회 흐름/데이터 불변 — SELECT 전용)
    //   [목적] 배차저장 후 SAP 납품분할(Z_TMS_DELIVERY_SPLIT)은 성공했으나, 신규 분할문서를
    //     WMS 가 TMS_SHPDI 에 '비동기'로 반영(신규행 INSERT + 원본행 정리)하는 동안에는
    //     좌측 납품문서목록/우측 선적목록의 '문서수·차량대수'가 조회 시점마다 달라 보인다
    //     (진단 확정: SAP 2중분할 + WMS 비동기 반영의 과도기 중간상태. 데이터 손상 아님).
    //   [판정] TMS_PS_DISPATCH_SPLIT 의 STATUS='PENDING' 매핑 중, 아직 '원본행(ORG_SVBELN)과
    //     신규행(NEW_SVBELN)이 TMS_SHPDI 에 동시 생존'하는 분할 건수 = '반영 중' 건수로 본다.
    //     (동시생존이 없으면 WMS 반영이 끝난 것이므로 0 → 배지 미표시)
    //   [안전] SELECT 만 수행하고 try/catch 로 격리 — 실패해도 0 을 반환해 조회 화면에 영향 없음.
    //   [반환] 반영 중(과도기) 분할 쌍 건수. 0 이면 좌/우 수치가 확정된 상태.
    public int countSplitPending(String dateFromRaw, String dateToRaw) {
        try {
            // 날짜는 참고용(현재 TMS_PS_DISPATCH_SPLIT 에 RQSHPD 가 없어 전역 PENDING 기준).
            //   과대표시 방지: 원본·신규가 '둘 다 TMS_SHPDI 에 생존'하는 PENDING 쌍만 집계.
            // ★[전량이관 영구공존 제외 — 8건에서 안 줄어듦 수정] 전량이관(takeWholeRow) 조각은
            //   원본행의 SHPOIT 만 rename 하고 '원본 SVBELN 을 그대로 유지'하므로, 원본 SVBELN 이
            //   TMS_SHPDI 에 '영구 생존'한다. 같은 날 생성된 SAP 신규 분할문서와 영원히 '동시 생존'
            //   하게 되어, 과거 쿼리는 이 정상(반영 완료) 상태를 '반영 중'으로 계속 세어
            //   배지가 8건 등에서 더 줄지 않고 영구 노출됐다(로그 실증: 전량이관 원본 066346/484 등).
            //   [판정 교정] '반영 중'의 본질은 '신규행(ni)이 아직 가선적(STDLNR)을 승계받지 못한
            //     상태'다. 전량이관으로 공존하는 신규행은 이미 STDLNR 을 부여받았으므로, 신규행의
            //     STDLNR 이 '아직 비어 있는'(미승계) 쌍만 '반영 중'으로 집계한다.
            //     → 전량이관 영구공존은 ni.STDLNR 이 채워져 있어 자동 제외 → 반영 완료 시 0 수렴.
            Object cnt = tmsEm.createNativeQuery(
                "SELECT COUNT(*) FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT s " +
                "  JOIN KNRAWMS.TMS_SHPDI oi " +
                "    ON TRIM(oi.SVBELN)=TRIM(s.ORG_SVBELN) AND TRIM(oi.SPOSNR)=TRIM(s.ORG_SPOSNR) " +
                "   AND oi.STATIT NOT IN ('FCO','FCN') " +
                "  JOIN KNRAWMS.TMS_SHPDI ni " +
                "    ON TRIM(ni.SVBELN)=TRIM(s.NEW_SVBELN) AND TRIM(ni.SPOSNR)=TRIM(s.NEW_SPOSNR) " +
                "   AND ni.STATIT NOT IN ('FCO','FCN') " +
                " WHERE TRIM(COALESCE(s.STATUS,''))='PENDING' " +
                "   AND TRIM(COALESCE(s.ORG_SVBELN,'')) <> TRIM(COALESCE(s.NEW_SVBELN,'')) " +
                // ★신규행이 아직 가선적(STDLNR) 미승계인 '진짜 반영 중' 쌍만 집계
                //   (전량이관 영구공존은 ni.STDLNR 이 이미 채워져 있어 제외됨)
                "   AND (ni.STDLNR IS NULL OR LENGTH(TRIM(ni.STDLNR))=0)")
                .getSingleResult();
            int n = (cnt == null) ? 0 : ((Number) cnt).intValue();
            log.info("[A안-반영중건수] countSplitPending(dateFrom={}, dateTo={}) = {}건 "
                    + "(원본↔신규 동시생존 PENDING 쌍; 0이면 좌/우 수치 확정 상태)",
                    dateFromRaw, dateToRaw, n);
            return n;
        } catch (Exception e) {
            log.warn("[A안-반영중건수] 조회 실패(무시, 0 반환 — 화면 영향 없음): {}", e.getMessage());
            return 0;
        }
    }
}
