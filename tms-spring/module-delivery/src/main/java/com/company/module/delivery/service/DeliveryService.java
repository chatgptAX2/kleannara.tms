package com.company.module.delivery.service;

import com.company.module.delivery.dto.*;
import com.company.module.delivery.entity.tms.RouteCost;
import com.company.module.delivery.repository.tms.RouteCostRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import lombok.extern.slf4j.Slf4j;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 납품처 관리 서비스
 * Flask: api_delivery_list / api_delivery_detail / api_delivery_save / api_delivery_delete
 *        api_route_cost_search / api_route_cost_pivot 대응
 *
 * ─ DB 라우팅 ───────────────────────────────────────────────────
 *   TMS/WMS DataSource 는 동일 Oracle DB (KNMESWMS) / 동일 계정 (KNRATMS).
 *   tmsEm (tmsPU) 단독으로 BZPTN JOIN BZPTN_DETAIL 직접 수행 가능.
 *   getList() 는 wmsJdbc/tmsJdbc 미사용 — tmsEm NativeQuery 로 통일
 * ───────────────────────────────────────────────────────────────
 */
@Slf4j
@Service
@Transactional(readOnly = true, transactionManager = "tmsTransactionManager")
public class DeliveryService {

    private final RouteCostRepository   routeCostRepo;
    /** WMS Oracle — CMCDV(공통코드) 조회 전용 */
    private final JdbcTemplate          wmsJdbc;

    /** TMS DB (Oracle KNRATMS) — BZPTN / BZPTN_DETAIL 읽기·쓰기용 */
    @PersistenceContext(unitName = "tmsPU")
    private EntityManager tmsEm;

    public DeliveryService(
            RouteCostRepository   routeCostRepo,
            @Qualifier("wmsJdbcTemplate") JdbcTemplate wmsJdbc) {
        this.routeCostRepo   = routeCostRepo;
        this.wmsJdbc         = wmsJdbc;
    }

    /* ── 런타임 컬럼 존재 감지 (ORA-00904 방지) ───────────────────────────────
       운영 DB에 아직 선택적 컬럼 추가 SQL(FIX_BZPTN_DETAIL_ADD_*.sql)이
       적용되지 않았을 수 있어, 런타임에 KNRAWMS.BZPTN_DETAIL 컬럼 존재를
       감지하여 SELECT/정렬/저장 SQL 을 자동 적응시킨다(ORA-00904 방지).
       DocumentService.hasOpDateColumn() 패턴을 범용화. */
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> colExistsCache
        = new java.util.concurrent.ConcurrentHashMap<>();

    /** KNRAWMS.BZPTN_DETAIL 에 해당 컬럼이 존재하는지 감지(캐싱). 실패 시 미존재로 간주. */
    private boolean hasCol(String colName) { return hasCol("BZPTN_DETAIL", colName); }

    private boolean hasCol(String table, String colName) {
        String key = table + "." + colName;
        Boolean cached = colExistsCache.get(key);
        if (cached != null) return cached;
        boolean exists = false;
        try {
            Object cnt = tmsEm.createNativeQuery(
                "SELECT COUNT(*) FROM ALL_TAB_COLUMNS " +
                "WHERE OWNER='KNRAWMS' AND TABLE_NAME=:tbl AND COLUMN_NAME=:col")
                .setParameter("tbl", table)
                .setParameter("col", colName)
                .getSingleResult();
            long n = cnt == null ? 0L
                : cnt instanceof BigDecimal ? ((BigDecimal) cnt).longValue()
                : ((Number) cnt).longValue();
            exists = n > 0;
        } catch (Exception e) {
            /* ALL_TAB_COLUMNS 조회 실패(권한/비Oracle 등) 시 안전하게 미존재로 간주 */
            log.warn("hasCol({}) detect failed, assume absent: {}", key, e.getMessage());
            exists = false;
        }
        colExistsCache.put(key, exists);
        return exists;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 납품처 목록 (Flask api_delivery_list)
    // tmsEm NativeQuery 사용 — JdbcTemplate DataSource 의존성 없애고 tmsEm 단일화
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getList(DeliverySearchRequest req) {
        int page   = req.getPage() == null ? 1 : req.getPage();
        int size   = req.getSize() == null ? 50 : req.getSize();
        int offset = (page - 1) * size;

        String wareky    = nullIfBlank(req.getVstel());
        String itemGroup = nullIfBlank(req.getSkug05());
        String ptnrky    = nullIfBlank(req.getPtnrky());
        String q         = nullIfBlank(req.getQ());

        // ── 납품처 다중입력 검색 ────────────────────────────────────────
        // ptnrky 값이 콤마/공백/줄바꿈/세미콜론 등 구분자를 포함하면 여러 토큰으로 분해하여
        // 각 토큰을 (PTNRKY LIKE ? OR NAME01 LIKE ?) OR 조건으로 연결한다.
        // 예) "1000000 1000001 대한제지" → 세 값 중 하나라도 매칭되는 납품처 조회.
        List<String> ptnrkyTokens = splitMultiKeywords(ptnrky);   // 비어있으면 empty list

        boolean hasMaxTon      = hasCol("MAX_TON");
        boolean hasDeadline    = hasCol("DEADLINE_TIME");
        boolean hasDynamicDist = hasCol("DYNAMIC_DIST_M");

        // ── 동적 WHERE 절 ──────────────────────────────────────────────
        StringBuilder where = new StringBuilder(" WHERE b.PTNRTY = 'CT'");

        if (wareky    != null) where.append(" AND d.WAREKY = :wareky");
        // 제품군: BZPTN.PTNL01(SAP 제품군 코드) 우선, BZPTN_DETAIL.ITEM_GROUP 병행 조건
        if (itemGroup != null) where.append(" AND (b.PTNL01 = :itemGroup OR d.ITEM_GROUP = :itemGroup)");
        // 납품처: 다중 토큰이면 각 토큰을 OR 로 묶어 그룹 조건 생성
        if (!ptnrkyTokens.isEmpty()) {
            where.append(" AND (");
            for (int t = 0; t < ptnrkyTokens.size(); t++) {
                if (t > 0) where.append(" OR ");
                where.append("b.PTNRKY LIKE :ptnrky").append(t)
                     .append(" OR b.NAME01 LIKE :ptnrky").append(t);
            }
            where.append(")");
        }
        if (q         != null) where.append(" AND (b.PTNRKY LIKE :q OR b.NAME01 LIKE :q OR b.ADDR01 LIKE :q OR b.REGN01 LIKE :q)");

        // ── 정렬 화이트리스트 (선택적 컬럼은 존재 시에만 허용) ────────
        Set<String> allowed = new HashSet<>(Arrays.asList(
            "PTNRKY","NAME01","WAREKY","ITEM_GROUP","ADDR01","AREA_CD","FORKLIFT_YN"));
        if (hasDeadline)    allowed.add("DEADLINE_TIME");
        if (hasMaxTon)      allowed.add("MAX_TON");
        if (hasDynamicDist) allowed.add("DYNAMIC_DIST_M");
        String sc = req.getSortCol() == null ? "PTNRKY" : req.getSortCol();
        if (!allowed.contains(sc)) sc = "PTNRKY";
        String sd = "DESC".equalsIgnoreCase(req.getSortDir()) ? "DESC" : "ASC";

        // ── COUNT ──────────────────────────────────────────────────────
        String countSql =
            "SELECT COUNT(*) FROM KNRAWMS.BZPTN b" +
            " LEFT JOIN KNRAWMS.BZPTN_DETAIL d" +
            "   ON b.PTNRKY=d.PTNRKY AND b.PTNRTY=d.PTNRTY AND b.OWNRKY=d.OWNRKY" +
            where;

        Query countQ = tmsEm.createNativeQuery(countSql);
        if (wareky    != null) countQ.setParameter("wareky",    wareky);
        if (itemGroup != null) countQ.setParameter("itemGroup", itemGroup);
        for (int t = 0; t < ptnrkyTokens.size(); t++)
            countQ.setParameter("ptnrky" + t, "%" + ptnrkyTokens.get(t) + "%");
        if (q         != null) countQ.setParameter("q",         "%" + q + "%");

        Object countResult = countQ.getSingleResult();
        long total = countResult == null ? 0L
            : countResult instanceof BigDecimal ? ((BigDecimal) countResult).longValue()
            : ((Number) countResult).longValue();

        // ── 데이터 (Oracle OFFSET/FETCH) ──────────────────────────────
        // 선택적 컬럼은 운영 DB에 존재할 때만 SELECT (미존재 시 NULL 상수로 대체 → ORA-00904 방지)
        String deadlineSelect = hasDeadline    ? "d.DEADLINE_TIME"  : "NULL AS DEADLINE_TIME";
        String maxTonSelect   = hasMaxTon      ? "d.MAX_TON"        : "NULL AS MAX_TON";
        String dynDistSelect  = hasDynamicDist ? "d.DYNAMIC_DIST_M" : "NULL AS DYNAMIC_DIST_M";
        String dataSql =
            "SELECT b.PTNRKY, b.NAME01, b.PTNRTY, b.OWNRKY," +
            "       b.ADDR01, b.ADDR02, b.REGN01, b.TELN01," +
            "       d.WAREKY, d.ROUTE_CD, d.ITEM_GROUP, d.AREA_CD," +
            "       d.UNLOAD_TIME, d.MAX_HEIGHT, d.AUTO_ALLOC_YN, d.FORKLIFT_YN," +
            "       d.INB_TIME_FROM1, d.INB_TIME_TO1, d.MAX_BOX_QTY, " + deadlineSelect + ", " + maxTonSelect + ", " + dynDistSelect + "," +
            "       CASE WHEN d.PTNRKY IS NOT NULL THEN 'Y' ELSE 'N' END AS HAS_DETAIL, d.DEL_YN" +
            " FROM KNRAWMS.BZPTN b" +
            " LEFT JOIN KNRAWMS.BZPTN_DETAIL d" +
            "   ON b.PTNRKY=d.PTNRKY AND b.PTNRTY=d.PTNRTY AND b.OWNRKY=d.OWNRKY" +
            where +
            " ORDER BY " + sc + " " + sd +
            " OFFSET :offset ROWS FETCH NEXT :size ROWS ONLY";

        Query dataQ = tmsEm.createNativeQuery(dataSql);
        if (wareky    != null) dataQ.setParameter("wareky",    wareky);
        if (itemGroup != null) dataQ.setParameter("itemGroup", itemGroup);
        for (int t = 0; t < ptnrkyTokens.size(); t++)
            dataQ.setParameter("ptnrky" + t, "%" + ptnrkyTokens.get(t) + "%");
        if (q         != null) dataQ.setParameter("q",         "%" + q + "%");
        dataQ.setParameter("offset", offset);
        dataQ.setParameter("size",   size);

        @SuppressWarnings("unchecked")
        List<Object[]> rawRows = dataQ.getResultList();

        // ── Object[] → Map (컬럼명 SELECT 순서에 맞게 매핑) ──────────
        String[] cols = {
            "PTNRKY","NAME01","PTNRTY","OWNRKY",
            "ADDR01","ADDR02","REGN01","TELN01",
            "WAREKY","ROUTE_CD","ITEM_GROUP","AREA_CD",
            "UNLOAD_TIME","MAX_HEIGHT","AUTO_ALLOC_YN","FORKLIFT_YN",
            "INB_TIME_FROM1","INB_TIME_TO1","MAX_BOX_QTY","DEADLINE_TIME","MAX_TON","DYNAMIC_DIST_M",
            "HAS_DETAIL","DEL_YN"
        };
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object raw : rawRows) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (raw instanceof Object[]) {
                Object[] arr = (Object[]) raw;
                for (int i = 0; i < cols.length && i < arr.length; i++) {
                    m.put(cols[i], arr[i] == null ? "" : arr[i].toString().strip());
                }
            } else {
                // 단일 컬럼인 경우(cols 1개) — 방어
                m.put(cols[0], raw == null ? "" : raw.toString().strip());
            }
            result.add(m);
        }

        log.debug("[DeliveryService.getList] total={} page={} size={} rows={}", total, page, size, result.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("page",  page);
        out.put("size",  size);
        out.put("pages", total > 0 ? (int) Math.ceil((double) total / size) : 1);
        out.put("rows",  result);
        return out;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 납품처 상세 (Flask api_delivery_detail)
    // KNRAWMS.BZPTN + KNRAWMS.BZPTN_DETAIL → tmsEm 단독 (동일 DB)
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getDetail(String ptnrky, String ptnrty, String ownrky, String wareky) {
        String[] bCols = { "PTNRKY","NAME01","PTNRTY","OWNRKY","ADDR01","ADDR02","REGN01","TELN01","NAME02","FAXTL1","EMAIL1" };
        Map<String, Object> bzptn = selectRow("BZPTN", bCols, Set.of("NAME02","FAXTL1","EMAIL1"), ptnrky, ptnrty, ownrky, null);
        if (bzptn == null) throw new com.company.core.common.exception.EntityNotFoundException(
            com.company.core.common.exception.ErrorCode.DELIVERY_NOT_FOUND);

        // 저장(saveDetail)이 덮어쓰는 컬럼은 빠짐없이 돌려준다. 하나라도 빠지면 화면이 빈칸으로 보이고,
        // 그 상태로 저장할 때 기존 값이 지워진다.
        String[] dCols = {
            "PTNRKY","PTNRTY","OWNRKY","WAREKY","ROUTE_CD","ITEM_GROUP","AREA_CD","UNLOAD_TIME","MAX_HEIGHT",
            "AUTO_ALLOC_YN","FORKLIFT_YN","INB_TIME_FROM1","INB_TIME_TO1","MAX_BOX_QTY",
            "HANDWORK_YN","AUTO_PLT","SINGLE_ITEM_YN","NY_TYPE","SINGLE_HEIGHT","DYNAMIC_YN","LTL_YN","PRIORITY_YN",
            "MIN_QTSIWH","LATITUDE","LONGITUDE","DEL_YN","DEADLINE_TIME","MAX_TON","DYNAMIC_DIST_M"
        };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bzptn",  bzptn);
        out.put("detail", selectRow("BZPTN_DETAIL", dCols, Set.of("DEADLINE_TIME","MAX_TON","DYNAMIC_DIST_M"),
                                    ptnrky, ptnrty, ownrky, wareky));
        return out;
    }

    /** 출하지점 조건. BZPTN_DETAIL 의 키에 WAREKY 가 들어 있어 한 납품처가 여러 행일 수 있다. null 이면 조건을 걸지 않는다. */
    private static String warekyCond(String wareky) {
        return wareky == null ? "" : wareky.isBlank() ? " AND TRIM(WAREKY) IS NULL" : " AND TRIM(WAREKY)=?";
    }

    /** 납품처 키로 한 행을 읽는다(없으면 null). optional 컬럼은 운영 DB 에 있을 때만 읽는다. */
    private Map<String, Object> selectRow(String table, String[] cols, Set<String> optional,
                                          String ptnrky, String ptnrty, String ownrky, String wareky) {
        StringJoiner sel = new StringJoiner(",");
        for (String c : cols) sel.add(optional.contains(c) && !hasCol(table, c) ? "NULL AS " + c : c);
        Query q = tmsEm.createNativeQuery("SELECT " + sel + " FROM KNRAWMS." + table +
                " WHERE PTNRKY=? AND PTNRTY=? AND OWNRKY=?" + warekyCond(wareky))
            .setParameter(1, ptnrky).setParameter(2, ptnrty).setParameter(3, ownrky);
        if (wareky != null && !wareky.isBlank()) q.setParameter(4, wareky.strip());
        List<?> rows = q.getResultList();
        if (rows.isEmpty()) return null;
        Object[] arr = (Object[]) rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < cols.length; i++)
            m.put(cols[i], arr[i] instanceof Number ? arr[i] : arr[i] == null ? null : arr[i].toString().strip());
        return m;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 납품처 저장 (Flask api_delivery_save)
    // KNRAWMS.BZPTN_DETAIL 쓰기 → tmsEm (TMS Oracle)
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public String saveDetail(DeliverySaveRequest req) {
        String ptnrky = req.getPtnrky() == null ? "" : req.getPtnrky().strip();
        String ptnrty = req.getPtnrty() == null ? "CT" : req.getPtnrty().strip();
        String ownrky = req.getOwnrky() == null ? "KN" : req.getOwnrky().strip();
        if (ptnrky.isEmpty()) throw new IllegalArgumentException("납품처코드(PTNRKY)는 필수입니다");

        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));

        boolean hasMaxTon      = hasCol("MAX_TON");
        boolean hasDeadline    = hasCol("DEADLINE_TIME");
        boolean hasDynamicDist = hasCol("DYNAMIC_DIST_M");

        // origWareky: 화면이 불러온 행의 출하지점. 출하지점을 바꿔 저장해도 그 행만 수정한다.
        String orig = req.getOrigWareky();
        Query cntQ = tmsEm.createNativeQuery("SELECT COUNT(*) FROM KNRAWMS.BZPTN_DETAIL" +
                " WHERE PTNRKY=? AND PTNRTY=? AND OWNRKY=?" + warekyCond(orig))
            .setParameter(1, ptnrky).setParameter(2, ptnrty).setParameter(3, ownrky);
        if (orig != null && !orig.isBlank()) cntQ.setParameter(4, orig.strip());
        boolean exists = ((Number) cntQ.getSingleResult()).longValue() > 0;
        if (!exists && orig != null) throw new com.company.core.common.exception.EntityNotFoundException(
            com.company.core.common.exception.ErrorCode.DELIVERY_NOT_FOUND);

        if (exists) {
            // 선택적 컬럼은 존재 시에만 SET 절 포함 (미존재 시 제외 → ORA-00904 방지)
            // ★ DEADLINE_TIME 은 운영 DB에서 NOT NULL 컬럼 → 값이 없을 때 SET 에 포함하면
            //   NULL 업데이트로 ORA-01407 발생(동적거리만 수정·마감시간 미입력 저장 시).
            //   따라서 '컬럼 존재 && 값이 비어있지 않을 때'만 SET 에 포함(미입력 시 기존값 유지).
            boolean setDeadline = hasDeadline
                    && req.getDeadlineTime() != null
                    && !req.getDeadlineTime().isBlank();
            // 화면에 입력칸이 없는 항목은 값이 올 때만 바꾼다(기존 값 유지).
            boolean setUnload   = req.getUnloadTime() != null;
            boolean setBoxQty   = req.getMaxBoxQty()  != null;
            String deadlineSet = setDeadline    ? "DEADLINE_TIME=?,"  : "";
            String maxTonSet   = hasMaxTon      ? "MAX_TON=?,"        : "";
            String dynDistSet  = hasDynamicDist ? "DYNAMIC_DIST_M=?," : "";
            Query q = tmsEm.createNativeQuery(
                "UPDATE KNRAWMS.BZPTN_DETAIL SET " +
                "  WAREKY=?,ROUTE_CD=?,ITEM_GROUP=?," + (setUnload ? "UNLOAD_TIME=?," : "") +
                "  INB_TIME_FROM1=?,INB_TIME_TO1=?,AREA_CD=?,MAX_HEIGHT=?," +
                "  FORKLIFT_YN=?,HANDWORK_YN=?,AUTO_PLT=?," + (setBoxQty ? "MAX_BOX_QTY=?," : "") +
                "  AUTO_ALLOC_YN=?,SINGLE_ITEM_YN=?,NY_TYPE=?,SINGLE_HEIGHT=?," +
                "  DYNAMIC_YN=?,LTL_YN=?,PRIORITY_YN=?,MIN_QTSIWH=?," +
                "  LATITUDE=?,LONGITUDE=?,DEL_YN=?," + deadlineSet + maxTonSet + dynDistSet +
                "  LMODAT=?,LMOTIM=?,LMOUSR=? " +
                "WHERE PTNRKY=? AND PTNRTY=? AND OWNRKY=?" + warekyCond(orig));
            int p = 1;
            q.setParameter(p++, req.getWareky())
             .setParameter(p++, req.getRouteCd())
             .setParameter(p++, req.getItemGroup());
            if (setUnload) q.setParameter(p++, req.getUnloadTime());
            q.setParameter(p++, req.getInbTimeFrom1())
             .setParameter(p++, req.getInbTimeTo1())
             .setParameter(p++, req.getAreaCd())
             .setParameter(p++, req.getMaxHeight())
             .setParameter(p++, req.getForkliftYn())
             .setParameter(p++, req.getHandworkYn())
             .setParameter(p++, req.getAutoPlt());
            if (setBoxQty) q.setParameter(p++, req.getMaxBoxQty());
            q.setParameter(p++, req.getAutoAllocYn())
             .setParameter(p++, req.getSingleItemYn())
             .setParameter(p++, req.getNyType())
             .setParameter(p++, req.getSingleHeight())
             .setParameter(p++, req.getDynamicYn())
             .setParameter(p++, req.getLtlYn())
             .setParameter(p++, req.getPriorityYn())
             .setParameter(p++, req.getMinQtsiwh())
             .setParameter(p++, req.getLatitude())
             .setParameter(p++, req.getLongitude())
             .setParameter(p++, (req.getDelYn() == null || req.getDelYn().isBlank()) ? "N" : req.getDelYn());
            if (setDeadline)    q.setParameter(p++, req.getDeadlineTime());
            if (hasMaxTon)      q.setParameter(p++, req.getMaxTon());
            if (hasDynamicDist) q.setParameter(p++, req.getDynamicDistM());
            q.setParameter(p++, nowdt).setParameter(p++, nowtm).setParameter(p++, "WEB")
             .setParameter(p++, ptnrky).setParameter(p++, ptnrty).setParameter(p++, ownrky);
            if (orig != null && !orig.isBlank()) q.setParameter(p++, orig.strip());
            q.executeUpdate();
            return "updated";
        } else {
            // 선택적 컬럼은 존재 시에만 INSERT 컬럼/값 포함
            // ★ DEADLINE_TIME(NOT NULL) 은 값이 없으면 INSERT 에서 아예 제외하여
            //   DB 기본값/제약에 맡긴다(NULL 명시 삽입 시 ORA-01407 방지).
            boolean setDeadline = hasDeadline
                    && req.getDeadlineTime() != null
                    && !req.getDeadlineTime().isBlank();
            String deadlineCol = setDeadline    ? "DEADLINE_TIME," : "";
            String maxTonCol   = hasMaxTon      ? "MAX_TON,"       : "";
            String dynDistCol  = hasDynamicDist ? "DYNAMIC_DIST_M,": "";
            String deadlineVal = setDeadline    ? "?," : "";
            String maxTonVal   = hasMaxTon      ? "?," : "";
            String dynDistVal  = hasDynamicDist ? "?," : "";
            Query q = tmsEm.createNativeQuery(
                "INSERT INTO KNRAWMS.BZPTN_DETAIL " +
                "(PTNRKY,PTNRTY,OWNRKY,WAREKY,ROUTE_CD,ITEM_GROUP,UNLOAD_TIME," +
                " INB_TIME_FROM1,INB_TIME_TO1,AREA_CD,MAX_HEIGHT,FORKLIFT_YN,HANDWORK_YN," +
                " AUTO_PLT,MAX_BOX_QTY,AUTO_ALLOC_YN,SINGLE_ITEM_YN,NY_TYPE,SINGLE_HEIGHT," +
                " DYNAMIC_YN,LTL_YN,PRIORITY_YN,MIN_QTSIWH,LATITUDE,LONGITUDE,DEL_YN," +
                deadlineCol + maxTonCol + dynDistCol + "CREDAT,CRETIM,CREUSR,LMODAT,LMOTIM,LMOUSR) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?," +
                deadlineVal + maxTonVal + dynDistVal + "?,?,?,?,?,?)");
            int p = 1;
            q.setParameter(p++, ptnrky).setParameter(p++, ptnrty).setParameter(p++, ownrky)
             .setParameter(p++, req.getWareky())
             .setParameter(p++, req.getRouteCd())
             .setParameter(p++, req.getItemGroup())
             .setParameter(p++, req.getUnloadTime())
             .setParameter(p++, req.getInbTimeFrom1())
             .setParameter(p++, req.getInbTimeTo1())
             .setParameter(p++, req.getAreaCd())
             .setParameter(p++, req.getMaxHeight())
             .setParameter(p++, req.getForkliftYn())
             .setParameter(p++, req.getHandworkYn())
             .setParameter(p++, req.getAutoPlt())
             .setParameter(p++, req.getMaxBoxQty())
             .setParameter(p++, req.getAutoAllocYn())
             .setParameter(p++, req.getSingleItemYn())
             .setParameter(p++, req.getNyType())
             .setParameter(p++, req.getSingleHeight())
             .setParameter(p++, req.getDynamicYn())
             .setParameter(p++, req.getLtlYn())
             .setParameter(p++, req.getPriorityYn())
             .setParameter(p++, req.getMinQtsiwh())
             .setParameter(p++, req.getLatitude())
             .setParameter(p++, req.getLongitude())
             .setParameter(p++, (req.getDelYn() == null || req.getDelYn().isBlank()) ? "N" : req.getDelYn());
            if (setDeadline)    q.setParameter(p++, req.getDeadlineTime());
            if (hasMaxTon)      q.setParameter(p++, req.getMaxTon());
            if (hasDynamicDist) q.setParameter(p++, req.getDynamicDistM());
            q.setParameter(p++, nowdt).setParameter(p++, nowtm).setParameter(p++, "WEB")
             .setParameter(p++, nowdt).setParameter(p++, nowtm).setParameter(p++, "WEB")
             .executeUpdate();
            return "created";
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 납품처 삭제 (Flask api_delivery_delete) — TMS Oracle DB
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "tmsTransactionManager")
    public void deleteDetail(String ptnrky, String ptnrty, String ownrky, String wareky) {
        Query q = tmsEm.createNativeQuery(
                "UPDATE KNRAWMS.BZPTN_DETAIL SET DEL_YN='Y',LMODAT=?,LMOTIM=?,LMOUSR=?" +
                " WHERE PTNRKY=? AND PTNRTY=? AND OWNRKY=?" + warekyCond(wareky))
            .setParameter(1, LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE))
            .setParameter(2, LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss")))
            .setParameter(3, "WEB")
            .setParameter(4, ptnrky).setParameter(5, ptnrty).setParameter(6, ownrky);
        if (wareky != null && !wareky.isBlank()) q.setParameter(7, wareky.strip());
        if (q.executeUpdate() == 0) throw new com.company.core.common.exception.EntityNotFoundException(
            com.company.core.common.exception.ErrorCode.DELIVERY_NOT_FOUND);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 운송비 검색 (Flask api_route_cost_search)
    // 반환: { rows, total, carclasses }
    //   carclasses: KNRAWMS.CMCDV WHERE CMCDKY='TMS_CARCLASS10'
    //               → [{value:CMCDVL, label:CDESC1}, ...]
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> searchRouteCost(String wareky, String ptnrky, String carclass) {
        // 1. TMS_ROUTE_COST 행 조회
        List<Object[]> rawRows = routeCostRepo.searchList(
            nullIfBlank(wareky), nullIfBlank(ptnrky), nullIfBlank(carclass)
        );

        // 2. Object[] → Map (alias 컬럼명: SHPPT,PTNRKY,CARCLASS,COST,DIST_KM,DATE_START,DATE_END,UNIT)
        //    nativeQuery Object[] 인덱스 순서: COST_ID(0),SHPPT(1),PTNRKY(2),CARCLASS(3),COST(4),DIST_KM(5),DATE_START(6),DATE_END(7),UNIT(8)
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object[] r : rawRows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("COST_ID",    r[0]);
            m.put("SHPPT",      str(r[1]));
            m.put("PTNRKY",     str(r[2]));
            m.put("CARCLASS",   str(r[3]));
            m.put("COST",       r[4]);
            m.put("DIST_KM",    r[5]);
            m.put("DATE_START", str(r[6]));
            m.put("DATE_END",   str(r[7]));
            m.put("UNIT",       str(r[8]));
            rows.add(m);
        }

        // 3. CMCDV TMS_CARCLASS10 → 차량톤수 select 옵션
        List<Map<String, Object>> carclasses = loadCarclasses();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows",       rows);
        result.put("total",      (long) rows.size());
        result.put("carclasses", carclasses);
        return result;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 운송비 피벗 (Flask api_route_cost_pivot)
    // 반환: { carclasses, rows, total }
    //   carclasses: TMS_ROUTE_COST의 실제 CARTYPE 목록 (CMCDV 기준)
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> pivotRouteCost(String wareky, String ptnrky, String carclass) {
        List<Object[]> rawRows = routeCostRepo.searchList(nullIfBlank(wareky), nullIfBlank(ptnrky), nullIfBlank(carclass));

        // Object[] 인덱스: COST_ID(0),SHPPT(1),PTNRKY(2),CARCLASS(3),COST(4),DIST_KM(5),DATE_START(6),DATE_END(7),UNIT(8)
        List<String> carclassesList = new ArrayList<>();
        // pivotMap 키: PTNRKY → (CARCLASS → COST)
        Map<String, Map<String, Object>> pivotMap = new LinkedHashMap<>();
        // 행별 메타정보 보관 (SHPPT, DATE_START, DATE_END, UNIT)
        Map<String, Map<String, String>> metaMap = new LinkedHashMap<>();

        for (Object[] r : rawRows) {
            String shppt     = str(r[1]);
            String ptnrkyVal = str(r[2]);
            String cc        = str(r[3]);   // CARCLASS (= CARTYPE)
            Object cost      = r[4];        // COST_AMT
            String dateStart = str(r[6]);
            String dateEnd   = str(r[7]);
            String unit      = str(r[8]);

            if (!carclassesList.contains(cc)) carclassesList.add(cc);

            // 피벗 행 생성 (PTNRKY 기준)
            pivotMap.computeIfAbsent(ptnrkyVal, k -> new LinkedHashMap<>()).put(cc, cost);
            metaMap.computeIfAbsent(ptnrkyVal, k -> {
                Map<String,String> m = new LinkedHashMap<>();
                m.put("SHPPT", shppt); m.put("DATE_START", dateStart);
                m.put("DATE_END", dateEnd); m.put("UNIT", unit);
                return m;
            });
        }

        List<Map<String, Object>> pivotRows = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : pivotMap.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            Map<String, String> meta = metaMap.getOrDefault(e.getKey(), Map.of());
            row.put("SHPPT",      meta.getOrDefault("SHPPT",      ""));
            row.put("PTNRKY",     e.getKey());
            row.put("DATE_START", meta.getOrDefault("DATE_START", ""));
            row.put("DATE_END",   meta.getOrDefault("DATE_END",   ""));
            row.put("UNIT",       meta.getOrDefault("UNIT",       "KRW"));
            row.putAll(e.getValue()); // CARCLASS → COST 피벗 컬럼
            pivotRows.add(row);
        }

        // CMCDV carclasses (select 옵션용)
        List<Map<String, Object>> carclassesOpts = loadCarclasses();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("carclasses", carclassesList);   // 프론트 피벗 헤더용 (CARTYPE 값 목록)
        result.put("carclassOpts", carclassesOpts); // 프론트 select 옵션용
        result.put("rows",       pivotRows);
        result.put("total",      (long) pivotRows.size());
        return result;
    }

    // ── CMCDV TMS_CARCLASS10 → [{value, label}] ────────────────────────────
    //   ※ CMCDVL LIKE 'Z%' : 차량유형(톤수) 코드만 조회(운송비 화면 차량톤수 select 옵션).
    //     고정차량 사양(CMCDVL=차량번호, Z로 시작 안 함)은 옵션에서 제외 → 현재기능 유지.
    private List<Map<String, Object>> loadCarclasses() {
        try {
            List<Map<String, Object>> rows = wmsJdbc.queryForList(
                "SELECT CMCDVL AS value, CDESC1 AS label " +
                "FROM KNRAWMS.CMCDV WHERE CMCDKY = 'TMS_CARCLASS10' AND CMCDVL LIKE 'Z%' ORDER BY CMCDVL"
            );
            return rows;
        } catch (Exception e) {
            return List.of();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 동적 대상 (BZPTN_DISTANCE) — 납품처 상세 '동적 대상' 팝업
    //   조건: (PTNRKY_FROM=:ptnrky OR PTNRKY_TO=:ptnrky)
    //         AND DISTANCE <= BZPTN_DETAIL.DYNAMIC_DIST_M
    //   ※ USE_YN 무관 전체 조회(사용/미사용 목록에서 함께 확인)
    //   ※ DURATION = 이동거리(분). (TIME_MIN 아님)
    //   반환: { rows, total, dynamicDistM }
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getDynamicTargets(String ptnrky) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();

        // 1) 납품처의 동적 허용 거리(M) 조회 — 없으면 대상 없음
        Double dynDist = null;
        try {
            Object v = tmsEm.createNativeQuery(
                "SELECT DYNAMIC_DIST_M FROM KNRAWMS.BZPTN_DETAIL " +
                "WHERE PTNRKY=? AND ROWNUM=1")
                .setParameter(1, ptnrky).getSingleResult();
            if (v != null) dynDist = (v instanceof BigDecimal) ? ((BigDecimal) v).doubleValue() : ((Number) v).doubleValue();
        } catch (Exception e) {
            log.warn("getDynamicTargets: DYNAMIC_DIST_M 조회 실패(ptnrky={}): {}", ptnrky, e.getMessage());
        }

        result.put("dynamicDistM", dynDist);

        if (dynDist == null || dynDist <= 0) {
            // 동적 허용 거리 미설정 → 대상 없음
            result.put("rows", rows);
            result.put("total", 0L);
            return result;
        }

        // 2) BZPTN_DISTANCE + BZPTN(출발/도착 명칭·주소·우편번호) 조인 조회
        //    거래처명/주소는 KNRAWMS.BZPTN 에서 LEFT JOIN (PTNRTY='CT')
        String sql =
            "SELECT d.PTNRKY_FROM, bf.NAME01 AS FROM_NAME, bf.ADDR01 AS FROM_ADDR1, bf.ADDR02 AS FROM_ADDR2, bf.POSTCD AS FROM_ZIP, " +
            "       d.PTNRKY_TO,   bt.NAME01 AS TO_NAME,   bt.ADDR01 AS TO_ADDR1,   bt.ADDR02 AS TO_ADDR2,   bt.POSTCD AS TO_ZIP, " +
            "       d.DISTANCE, d.DURATION, d.USE_YN, d.CREDAT, d.CRETIM, d.CREUSR " +
            "  FROM KNRAWMS.BZPTN_DISTANCE d " +
            "  LEFT JOIN KNRAWMS.BZPTN bf ON bf.PTNRKY=d.PTNRKY_FROM AND bf.PTNRTY='CT' " +
            "  LEFT JOIN KNRAWMS.BZPTN bt ON bt.PTNRKY=d.PTNRKY_TO   AND bt.PTNRTY='CT' " +
            " WHERE (d.PTNRKY_FROM=? OR d.PTNRKY_TO=?) " +
            "   AND d.DISTANCE <= ? " +
            " ORDER BY d.DISTANCE ASC";

        try {
            @SuppressWarnings("unchecked")
            List<Object[]> raw = tmsEm.createNativeQuery(sql)
                .setParameter(1, ptnrky).setParameter(2, ptnrky).setParameter(3, dynDist)
                .getResultList();

            int idx = 1;
            for (Object[] r : raw) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("NO",            idx++);
                // ── 원본 키(PTNRKY_FROM/TO)는 그대로 보존 — 토글/삭제가 이 값으로 DB 조작 ──
                String fromKy = str(r[0]);
                m.put("PTNRKY_FROM",   fromKy);
                m.put("FROM_NAME",     str(r[1]));
                m.put("FROM_ADDR1",    str(r[2]));
                m.put("FROM_ADDR2",    str(r[3]));
                m.put("FROM_ZIP",      str(r[4]));
                m.put("PTNRKY_TO",     str(r[5]));
                m.put("TO_NAME",       str(r[6]));
                m.put("TO_ADDR1",      str(r[7]));
                m.put("TO_ADDR2",      str(r[8]));
                m.put("TO_ZIP",        str(r[9]));
                m.put("DISTANCE",      r[10]);
                m.put("DURATION",      r[11]);
                m.put("USE_YN",        str(r[12]).isBlank() ? "Y" : str(r[12]));
                m.put("CREDAT",        str(r[13]));
                m.put("CRETIM",        str(r[14]));
                m.put("CREUSR",        str(r[15]));
                // ── [표시 정규화] 조회 기준 납품처(ptnrky)를 항상 '출발(FROM)'에 고정 ──
                //  이동거리는 양방향 동일하므로, 기준 납품처가 도착(TO)인 쌍은 표시용으로
                //  FROM↔TO 를 뒤집어 보여준다. (원본 PTNRKY_FROM/TO 는 위에서 보존했으므로
                //  토글/삭제 로직에는 영향 없음) → '다른 납품처가 출발에 섞여 보이는' 혼란 제거.
                boolean baseIsTo = ptnrky.equals(str(r[5])) && !ptnrky.equals(fromKy);
                if (baseIsTo) {
                    m.put("DISP_FROM_KY",   str(r[5]));  m.put("DISP_FROM_NAME", str(r[6]));
                    m.put("DISP_FROM_ADDR1",str(r[7]));  m.put("DISP_FROM_ADDR2",str(r[8]));
                    m.put("DISP_FROM_ZIP",  str(r[9]));
                    m.put("DISP_TO_KY",     fromKy);      m.put("DISP_TO_NAME",   str(r[1]));
                    m.put("DISP_TO_ADDR1",  str(r[2]));   m.put("DISP_TO_ADDR2",  str(r[3]));
                    m.put("DISP_TO_ZIP",    str(r[4]));
                } else {
                    m.put("DISP_FROM_KY",   fromKy);      m.put("DISP_FROM_NAME", str(r[1]));
                    m.put("DISP_FROM_ADDR1",str(r[2]));   m.put("DISP_FROM_ADDR2",str(r[3]));
                    m.put("DISP_FROM_ZIP",  str(r[4]));
                    m.put("DISP_TO_KY",     str(r[5]));   m.put("DISP_TO_NAME",   str(r[6]));
                    m.put("DISP_TO_ADDR1",  str(r[7]));   m.put("DISP_TO_ADDR2",  str(r[8]));
                    m.put("DISP_TO_ZIP",    str(r[9]));
                }
                rows.add(m);
            }
        } catch (Exception e) {
            log.error("getDynamicTargets 조회 실패(ptnrky={}): {}", ptnrky, e.getMessage(), e);
            throw e;
        }

        result.put("rows", rows);
        result.put("total", (long) rows.size());
        return result;
    }

    // ── 동적 대상 사용유무 토글 — USE_YN Y↔N 반전 ───────────────────────────────
    //   targets: [{PTNRKY_FROM, PTNRKY_TO}, ...]
    //   현재값 기준: 사용중('Y') → 미사용('N'), 미사용('N') → 사용('Y')
    //   반환: 업데이트 건수
    @Transactional(transactionManager = "tmsTransactionManager")
    public int toggleDynamicTargets(List<Map<String, String>> targets) {
        if (targets == null || targets.isEmpty()) return 0;
        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));
        int cnt = 0;
        for (Map<String, String> t : targets) {
            String from = nullIfBlank(t.get("PTNRKY_FROM"));
            String to   = nullIfBlank(t.get("PTNRKY_TO"));
            if (from == null || to == null) continue;
            // USE_YN 현재값을 반전(Y→N, 그 외→Y). NULL/공백은 사용중('Y')으로 간주 → 'N'
            cnt += tmsEm.createNativeQuery(
                "UPDATE KNRAWMS.BZPTN_DISTANCE " +
                "   SET USE_YN = CASE WHEN NVL(USE_YN,'Y')='Y' THEN 'N' ELSE 'Y' END " +
                " WHERE PTNRKY_FROM=? AND PTNRKY_TO=?")
                .setParameter(1, from).setParameter(2, to)
                .executeUpdate();
        }
        log.info("toggleDynamicTargets: {} rows USE_YN toggled ({} {})", cnt, nowdt, nowtm);
        return cnt;
    }

    // ── 동적 대상 삭제(실제 DELETE) — BZPTN_DISTANCE 행 물리 삭제 ─────────────────
    //   targets: [{PTNRKY_FROM, PTNRKY_TO}, ...]
    //   DELETE FROM KNRAWMS.BZPTN_DISTANCE WHERE PTNRKY_FROM=? AND PTNRKY_TO=?
    //   반환: 삭제 건수
    @Transactional(transactionManager = "tmsTransactionManager")
    public int deleteDynamicTargets(List<Map<String, String>> targets) {
        if (targets == null || targets.isEmpty()) return 0;
        int cnt = 0;
        for (Map<String, String> t : targets) {
            String from = nullIfBlank(t.get("PTNRKY_FROM"));
            String to   = nullIfBlank(t.get("PTNRKY_TO"));
            if (from == null || to == null) continue;
            cnt += tmsEm.createNativeQuery(
                "DELETE FROM KNRAWMS.BZPTN_DISTANCE " +
                " WHERE PTNRKY_FROM=? AND PTNRKY_TO=?")
                .setParameter(1, from).setParameter(2, to)
                .executeUpdate();
        }
        log.info("deleteDynamicTargets: {} rows deleted", cnt);
        return cnt;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // util
    // ──────────────────────────────────────────────────────────────────────────
    private String str(Object o)         { return o == null ? "" : o.toString().strip(); }
    private double toDouble(Object o)    { try { return Double.parseDouble(o.toString()); } catch (Exception e) { return 0.0; } }
    private String nullIfBlank(String s) { return (s == null || s.isBlank()) ? null : s.strip(); }

    /**
     * 납품처 다중입력 검색용 키워드 분해.
     * 콤마/세미콜론/공백/줄바꿈/탭 등 구분자로 나눠 중복·공백 제거한 토큰 목록 반환.
     * 입력이 null/blank 이면 빈 목록.
     * 예) "1000000, 1000001  대한제지" → ["1000000", "1000001", "대한제지"]
     */
    private List<String> splitMultiKeywords(String raw) {
        if (raw == null || raw.isBlank()) return java.util.Collections.emptyList();
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (String tok : raw.split("[,;\\s]+")) {
            String t = tok.strip();
            if (!t.isEmpty()) set.add(t);
        }
        return new ArrayList<>(set);
    }
}
