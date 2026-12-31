package com.company.module.wms.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 자동배차 알고리즘 Service
 *
 * ■ DataSource 라우팅
 *   - wmsJdbc (Oracle KNRAWMS): SKUMA, TMS_SHPDH, TMS_SHPDI, BZPTN, BZPTN_DETAIL, CMCDV
 *   - tmsJdbc (Oracle KNRAWMS): TMS_DS_VEHICLE, TMS_DS_INCH12, TMS_DS_INCH3,
 *                                    TMS_DS_DISPATCH_PROFILE, TMS_DS_DISPATCH_CONST, TMS_ROUTE_COST
 *
 *   ※ Cross-DB 조인(KNRAWMS.CMCDV ↔ TMS_DS_VEHICLE 등) 불가 → 2-step 분리
 */
@Slf4j
@Service
public class AutoDispatchService {

    /** Oracle KNRAWMS 전용 JdbcTemplate */
    private final JdbcTemplate wmsJdbc;
    /** Oracle KNRAWMS tmsJdbc — TMS 테이블 전용 JdbcTemplate */
    private final JdbcTemplate tmsJdbc;

    public AutoDispatchService(
            @Qualifier("wmsJdbcTemplate") JdbcTemplate wmsJdbc,
            @Qualifier("tmsJdbcTemplate") JdbcTemplate tmsJdbc) {
        this.wmsJdbc = wmsJdbc;
        this.tmsJdbc = tmsJdbc;
    }

    /**
     * 납품처 최대톤수(MAX_TON) 미설정 시 자동배차에 적용할 기본 진입톤수 라벨.
     * PS제약조건관리 및 PS배차(최적화) 자동배차 공통 적용 (요구사항: 미설정=18톤).
     * ※ CMCDV.CDESC1(=TMS_DS_VEHICLE.CARTYPE) 라벨과 일치해야 loadKg 매칭됨.
     */
    private static final String DEFAULT_MAX_TON_LABEL = "18톤";

    // ── 인치 코드 상수 (Flask PS_INCH12_CODES / PS_INCH3_CODES) ──────
    private static final Set<String> INCH12 = new HashSet<>(Arrays.asList(
        "a11","ab1","ag1","am1","111","s11","i11","k11","sm1",
        "s12","i12","k12","a12",
        "st1","su1","sh1","ks1","kc1"
    ));
    private static final Set<String> INCH3 = new HashSet<>(Arrays.asList(
        "ar1","ae1","aj1","al1","sr1","ir1","rw1",
        "s72","i72","s32","s31","sp2","sz2","sc2",
        "sn1","sy2","b42","b41","s51","l41",
        "ra1","rp1","rs1","rg1"
    ));

    private static final double PAPER_DENSITY = 1200.0;   // kg/m³ (코팅지)
    private static final double PAPER_DENSITY_G_PER_MM3 = 0.0012;

    // 통합배차(tryUnifiedMixedDispatch) 폴백 사유 — 그룹 루프 내에서 즉시 소비(원지 차량 노트 부착).
    //  runAuto는 요청당 순차 처리라 그룹 루프 바로 다음 단계에서만 읽고 바로 초기화되므로 안전.
    private String _lastUnifiedFallbackReason = null;

    // ════════════════════════════════════════════════════════════════
    //  진입점: /api/dispatch-constraint/auto
    // ════════════════════════════════════════════════════════════════

    @SuppressWarnings("unchecked")
    public Map<String, Object> runAuto(Map<String, Object> body) {
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        Integer profileId = toInt(body.get("profile_id"));
        String dateStr    = str(body.get("date"));
        String ptnrkyFilter = str(body.get("ptnrky"));
        // ── [PS/HL 스코프] 'HL' 이면 차량 제품군 TMS_CARCLASS20 사용, 그 외 PS(TMS_CARCLASS10) ──
        //   scope 미전달 시 'PS'(기본) → 기존 PS 배차 동작과 완전히 동일(무영향).
        final String scope = "HL".equalsIgnoreCase(str(body.get("scope"))) ? "HL" : "PS";

        // 날짜/납품처 기반 자동 아이템 조회
        if ((items == null || items.isEmpty()) && !dateStr.isEmpty()) {
            items = fetchItemsByDate(dateStr.replace("-",""), ptnrkyFilter);
        }
        if (items == null || items.isEmpty()) {
            return Map.of("ok", false, "error", "items 없음 — 해당 날짜의 출고 데이터가 없습니다");
        }

        // 프로파일 로드(스코프별)
        Map<String, Object> prof = loadProfile(profileId, scope);
        if (prof == null) return Map.of("ok", false, "error", "활성 프로파일 없음");

        String objective = str(prof.getOrDefault("OBJECTIVE", "MIN_VEHICLES"));
        long pid         = toLong(prof.get("PROFILE_ID"), 0L);

        // ── 제약조건 세트(TMS_DS_DISPATCH_CONST_SET_ITEM) 로드 ─────────────
        // 프로파일에 SET_ID가 연결되어 있으면 세트 아이템을 로드하여 제약조건 값 오버라이드/비활성 필터링에 사용
        Integer setId = toInt(prof.get("SET_ID"));
        String appliedSetNm = "";
        // CONST_ID → {ACTIVE_YN, PARAM_VALUE} 맵
        Map<Long, Map<String, Object>> setItemMap = new LinkedHashMap<>();
        if (setId != null) {
            try {
                List<Map<String, Object>> setItems = tmsJdbc.queryForList(
                    "SELECT i.ITEM_ID, i.CONST_ID, i.ACTIVE_YN, i.PARAM_VALUE, s.SET_NM" +
                    " FROM KNRAWMS.TMS_DS_DISPATCH_CONST_SET_ITEM i" +
                    " JOIN KNRAWMS.TMS_DS_DISPATCH_CONST_SET s ON s.SET_ID = i.SET_ID" +
                    " WHERE i.SET_ID = ?",
                    setId
                );
                for (Map<String, Object> si : setItems) {
                    long constId = toLong(si.get("CONST_ID"), -1L);
                    if (constId >= 0) setItemMap.put(constId, si);
                    if (appliedSetNm.isEmpty()) appliedSetNm = str(si.get("SET_NM"));
                }
                log.info("[AutoDispatch] 적용 세트: SET_ID={}, SET_NM={}, 아이템 수={}",
                         setId, appliedSetNm, setItemMap.size());
            } catch (Exception ex) {
                log.warn("[AutoDispatch] 세트 아이템 로드 실패 (SET_ID={}) — 마스터 기준으로 진행: {}", setId, ex.getMessage());
            }
        }

        // 제약 조건 로드 (TMS_DS_DISPATCH_CONST)
        List<Map<String, Object>> constRows = tmsJdbc.queryForList(
            "SELECT * FROM KNRAWMS.TMS_DS_DISPATCH_CONST WHERE PROFILE_ID=? AND ACTIVE_YN='Y' ORDER BY SORT_SEQ",
            pid
        );
        // 전역 제약 맵
        Map<String, Map<String, Object>> C = new LinkedHashMap<>();
        Map<String, Map<String, Map<String, Object>>> Cbt = new HashMap<>();  // TARGET_ID별
        Set<String> allowedCartypes = new HashSet<>();

        for (Map<String, Object> r : constRows) {
            long constId = toLong(r.get("CONST_ID"), -1L);

            // ── 세트 오버라이드 적용 ──────────────────────────────────
            if (!setItemMap.isEmpty() && setItemMap.containsKey(constId)) {
                Map<String, Object> si = setItemMap.get(constId);
                // 세트에서 비활성(N) 처리된 항목 → skip
                if ("N".equalsIgnoreCase(str(si.get("ACTIVE_YN")))) continue;
                // 세트의 PARAM_VALUE가 존재하면 CONST_VALUE를 오버라이드
                String paramVal = str(si.get("PARAM_VALUE"));
                if (!paramVal.isEmpty()) {
                    r = new HashMap<>(r);
                    r.put("CONST_VALUE", paramVal);
                }
            }
            // ─────────────────────────────────────────────────────────

            String key = str(r.get("CONST_KEY"));
            String tid = str(r.get("TARGET_ID"));
            if (!tid.isEmpty()) {
                Cbt.computeIfAbsent(tid, k -> new HashMap<>()).put(key, r);
                if ("VEHICLE".equals(str(r.get("CONST_TYPE")))
                    && "ALLOW_CARTYPE".equals(key)
                    && "Y".equals(str(r.getOrDefault("CONST_VALUE","Y")))) {
                    allowedCartypes.add(tid);
                }
            } else {
                C.put(key, r);
            }
        }

        ConstraintParams cp = buildConstraintParams(C);
        log.info("[AutoDispatch] 적용 제약 요약 — objective={}, entryTonLimit={}t, fixedVehPriority={}, " +
                 "maxVehPerGroup={}, roll3dCheck={}, board3dCheck={}, boardCbmCheck={}, " +
                 "boardMaxTonRatio={}, boardMaxCbmRatio={}, rollHeightMarginM={}, rollPalletApply={}({}m), " +
                 "materialMix={}, mixUnifiedVehicle={}, mixBoardBottomForce={}, mixBoardSingleTier={}",
                 objective, cp.entryTonLimit, cp.fixedVehPriority, cp.maxVehPerGroup,
                 cp.roll3dCheck, cp.board3dCheck, cp.boardCbmCheck,
                 cp.boardMaxTonRatio, cp.boardMaxCbmRatio, cp.rollHeightMarginM,
                 cp.rollPalletApply, cp.rollPalletDeductM,
                 cp.materialMix, cp.mixUnifiedVehicle, cp.mixBoardBottomForce, cp.mixBoardSingleTier);

        // 차량 마스터 로드
        List<Map<String, Object>> carOrder = loadCarOrder(scope);
        Map<String, VehInfo>       vehInfo  = loadVehInfo(scope);
        InchMaps                   inchMaps = loadInchMaps();
        fillFloorCaps(inchMaps, vehInfo, cp);

        // SKUMA 로드
        Map<String, SkuInfo> skumaMap = loadSkumaMap();

        // TMS_ROUTE_COST 로드 (MIN_COST)
        String todayStr = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        String costDate = "TODAY".equals(cval(C,"COST_REF_DATE","TODAY")) ? todayStr
                           : cval(C,"COST_REF_DATE","TODAY");
        Map<String, Map<String, Double>> routeCostMap = loadRouteCostMap(costDate);

        // 납품처별 TMS 정보 (BZPTN_DETAIL)
        List<String> allDptnky = items.stream()
            .map(it -> str(it.get("DPTNKY"))).filter(s -> !s.isEmpty())
            .distinct().collect(Collectors.toList());
        Map<String, PtnrInfo> ptnrInfoMap = loadPtnrInfo(allDptnky, vehInfo);

        // ── 그룹핑 ──────────────────────────────────────────────────
        //  PS 스코프: '동적배차'(동적거리·동적대상 기반) 그룹핑 우선 적용.
        //    · DYNAMIC_YN='Y'(미설정=Y 간주) 납품처끼리
        //    · BZPTN_DISTANCE(USE_YN='Y') 상 출발지 DYNAMIC_DIST_M 이내로 연결된
        //      납품처들을 하나의 동적 그룹으로 묶어 혼적 배차(Union-Find).
        //    · DYNAMIC_YN='N' 또는 동적대상 미연결 납품처는 단독 그룹(동적 제외).
        //  HL 스코프: 동적배차 미적용(별도 설정 예정) → 기존 buildGroups 사용.
        Map<String, List<Map<String, Object>>> groups =
            "PS".equals(scope)
                ? buildDynamicGroups(items, cp.allowMixedLoad, ptnrInfoMap, cp.dynamicMaxGroupSize)
                : buildGroups(items, cp.allowMixedLoad);

        // ══ [동적배차 진단 로그 ①] 그룹 형성 결과 — 동적 그룹별 납품처 구성/물량 ══
        //  "1대로 될 물량이 불필요하게 여러 차로 동적되는지" 진단용.
        //  각 동적 그룹(_DYN_)이 몇 개 납품처로 묶였고, 납품처별 원지/판지 중량이
        //  얼마인지(합산 톤수가 한 차량에 실릴 만한지)를 출력한다.
        try {
            int dynGrpCnt = 0;
            for (Map.Entry<String, List<Map<String, Object>>> ge : groups.entrySet()) {
                if (!ge.getKey().startsWith("_DYN_")) continue;
                dynGrpCnt++;
                List<Map<String, Object>> gi = ge.getValue();
                // 납품처별 중량 집계(원지+판지+기타 합산, kg)
                Map<String, Double> dkKg = new LinkedHashMap<>();
                double grpTotKg = 0;
                for (Map<String, Object> it : gi) {
                    String dk = str(it.get("DPTNKY"));
                    double kg = isRollItem(it) ? itemRollKg(it, skumaMap, cp.rollSingleKg)
                                               : dbl(it.get("KG_WEIGHT")) > 0 ? dbl(it.get("KG_WEIGHT")) : dbl(it.get("GRSWGT"));
                    dkKg.merge(dk, kg, Double::sum);
                    grpTotKg += kg;
                }
                StringBuilder sb = new StringBuilder();
                dkKg.forEach((dk, kg) -> sb.append(String.format("%s=%.0fkg ", dk, kg)));
                log.info("[동적진단①] 동적그룹 {} — 납품처 {}곳 [{}] / 그룹합계 {}kg({}t)",
                         ge.getKey(), dkKg.size(), sb.toString().trim(),
                         String.format("%.0f", grpTotKg), String.format("%.2f", grpTotKg / 1000.0));
            }
            log.info("[동적진단①] PS 동적그룹 총 {}개 (전체 그룹 {}개), DYNAMIC_MAX_GROUP_SIZE={}",
                     dynGrpCnt, groups.size(), cp.dynamicMaxGroupSize);
        } catch (Exception e) {
            log.warn("[동적진단①] 로그 생성 중 예외(무시): {}", e.getMessage());
        }

        List<Map<String, Object>> allVehicles = new ArrayList<>();

        // 차량 변경 후보도 전역 차종 제약(ALLOW_CARTYPE·ENTRY_TON_LIMIT)을 지키도록 미리 거른 차량 순서
        List<Map<String, Object>> dispCars = getValidCars("", carOrder, vehInfo, allowedCartypes, ptnrInfoMap, Cbt, cp);
        if (dispCars.isEmpty()) dispCars = carOrder;

        // 차량 최소화 탐색에 쓰는 시간 상한(요청 전체). 넘으면 그때까지 찾은 가장 나은 결과를 쓴다.
        final long minimizeDeadline = System.nanoTime() + 30_000_000_000L;

        // ── 납품처 제약(자동배차여부=N / 수작업=Y)으로 자동배차에서 제외된 그룹 ──
        List<Map<String, Object>> excludedGroups = new ArrayList<>();
        // ── MAX_WEIGHT_KG(개별 SKU 최대중량) 초과 경고 수집 ──
        List<String> weightWarnings = new ArrayList<>();

        // ── 각 납품처 그룹 처리 ────────────────────────────────────────
        for (Map.Entry<String, List<Map<String, Object>>> entry : groups.entrySet()) {
            String groupKey = entry.getKey();
            List<Map<String, Object>> grpItems = entry.getValue();

            // 그룹 처리 전 차량 수 기록 (MAX_VEHICLES_PER_GROUP 검증용)
            int vehCountBefore = allVehicles.size();

            // 혼적 그룹 판정:
            //  · _ZIP_  : 우편번호 3자리 혼적(ALLOW_MIXED_LOAD=Y 일 때만)
            //  · _DYN_  : PS 동적배차 그룹(동적거리·동적대상 기반) — 여러 납품처를 한 차에
            //             싣는 것이 목적이므로 ALLOW_MIXED_LOAD 와 무관하게 항상 혼적 처리.
            boolean isDynGroup   = groupKey.startsWith("_DYN_");
            boolean isMixedGroup = isDynGroup || (cp.allowMixedLoad && groupKey.startsWith("_ZIP_"));
            String dptnky, dptnm;
            List<Map<String, Object>> validCars;

            if (isMixedGroup) {
                // 혼적 그룹: 납품처 목록 추출 → 유효차 교집합
                List<String> mixedDks = grpItems.stream()
                    .map(it -> str(it.get("DPTNKY"))).distinct().collect(Collectors.toList());
                List<String> mixedDms = mixedDks.stream()
                    .map(dk -> grpItems.stream()
                        .filter(it -> dk.equals(str(it.get("DPTNKY"))))
                        .map(it -> str(it.get("DPTNM"))).findFirst().orElse(dk))
                    .collect(Collectors.toList());
                dptnky = mixedDks.isEmpty() ? "" : mixedDks.get(0);
                dptnm  = (isDynGroup ? "동적(" : "혼적(") + String.join("/", mixedDms) + ")";

                // 교집합 유효 차량
                Set<String> commonTypes = null;
                List<Map<String, Object>> firstValidCars = null;
                for (String dk : mixedDks) {
                    List<Map<String, Object>> vc = getValidCars(dk, carOrder, vehInfo,
                        allowedCartypes, ptnrInfoMap, Cbt, cp);
                    Set<String> cts = vc.stream()
                        .map(c -> str(c.get("CARTYPE"))).collect(Collectors.toSet());
                    if (commonTypes == null) { commonTypes = cts; firstValidCars = vc; }
                    else commonTypes.retainAll(cts);
                }
                Set<String> finalCommon = commonTypes == null ? new HashSet<>() : commonTypes;
                validCars = firstValidCars == null ? new ArrayList<>()
                    : firstValidCars.stream()
                        .filter(c -> finalCommon.contains(str(c.get("CARTYPE"))))
                        .collect(Collectors.toList());
            } else {
                String[] parts = groupKey.split("\\|", -1);
                dptnky = parts.length > 0 ? parts[0] : "";
                dptnm  = parts.length > 1 ? parts[1] : "";
                validCars = getValidCars(dptnky, carOrder, vehInfo, allowedCartypes, ptnrInfoMap, Cbt, cp);
            }

            if (validCars.isEmpty()) {
                validCars = carOrder.stream()
                    .filter(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg > 0)
                    .collect(Collectors.toList());
            }

            String rqshpd = grpItems.isEmpty() ? "" : str(grpItems.get(0).get("RQSHPD"));
            PtnrInfo pi   = ptnrInfoMap.getOrDefault(dptnky, PtnrInfo.EMPTY);
            boolean isDynBlocked = "N".equals(pi.dynamicYn);

            // ── [HL 전용] 자동설정PLT 배차 ─────────────────────────────────
            //  조건: HL 스코프 + '자동설정PLT 배차 사용' 제약(HL_AUTOPLT_YN=Y) ON.
            //  적용 PLT 개수: 출고예정정보 '납품수량(PLT)'(ORD_PLTQTY = SZF_GET_CONVERT_QTY PAL 환산,
            //    QTYORG 기준)을 품목 단위로 산출 → 차량별 적재 품목 합계를 vrow.hl_autoplt_qty 에 반영.
            //  PS 스코프는 HL_AUTOPLT_YN 이 항상 false + 쿼리 ORD_PLTQTY=0 이므로 항상 미적용(무영향).
            //  ※ 실제 적용(배차노트·vrow.hl_autoplt_qty)은 각 품목 처리 메서드
            //    (processRollItems/processBoardItems/processOtherItems/tryUnifiedMixedDispatch)
            //    내부에서 hlAutoPltQtyOf(cp, items) 로 산출한다(scope 미전달 메서드 대응).

            // ── 납품처 제약조건 기반 자동배차 제외 처리 ─────────────────
            //   ① 자동배차여부(AUTO_ALLOC_YN)=N → 자동배차 대상 아님
            //   ② 수작업(HANDWORK_YN)=Y         → 수작업 대상 → 자동배차 제외
            //   혼적 그룹은 포함된 납품처 중 하나라도 제외 대상이면 그룹 전체 제외.
            {
                List<String> chkDks;
                if (isMixedGroup) {
                    chkDks = grpItems.stream()
                        .map(it -> str(it.get("DPTNKY"))).distinct().collect(Collectors.toList());
                } else {
                    chkDks = new ArrayList<>();
                    chkDks.add(dptnky);
                }
                List<String> excReasons = new ArrayList<>();
                for (String dk : chkDks) {
                    PtnrInfo cpi = ptnrInfoMap.getOrDefault(dk, PtnrInfo.EMPTY);
                    if ("N".equals(cpi.autoAllocYn)) {
                        excReasons.add(dk + ": 자동배차여부=N");
                    }
                    if ("Y".equals(cpi.handworkYn)) {
                        excReasons.add(dk + ": 수작업=Y");
                    }
                }
                if (!excReasons.isEmpty()) {
                    String reason = String.join(" / ", excReasons);
                    log.warn("[AutoDispatch] 그룹 자동배차 제외 (납품처={}, 사유={})", dptnky, reason);
                    Map<String, Object> ex = new LinkedHashMap<>();
                    ex.put("dptnky", dptnky);
                    ex.put("dptnm",  dptnm);
                    ex.put("rqshpd", rqshpd);
                    ex.put("item_cnt", grpItems.size());
                    ex.put("reason", reason);
                    excludedGroups.add(ex);
                    continue; // 이 그룹은 자동배차에서 완전히 제외
                }
            }

            // ── [MAX_WEIGHT_KG] 개별 SKU 최대중량 초과 검증 (0=제한없음) ──
            //  개별 아이템 1건(또는 롤이면 1롤)의 중량이 상한을 넘으면 경고 수집.
            if (cp.maxWeightKg > 0) {
                for (Map<String, Object> it : grpItems) {
                    String sk = str(it.get("SKUKEY"));
                    double itemKg;
                    if (isRollItem(it)) {
                        int rolls = Math.max(1, (int) dbl(it.get("QTSHPO")));
                        double totKg = itemRollKg(it, skumaMap, cp.rollSingleKg);
                        itemKg = rolls > 0 ? totKg / rolls : totKg;   // 1롤당 중량
                    } else {
                        itemKg = dbl(it.get("KG_WEIGHT"));
                        if (itemKg <= 0) itemKg = dbl(it.get("GRSWGT"));
                    }
                    if (itemKg > cp.maxWeightKg) {
                        weightWarnings.add(String.format(
                            "[MAX_WEIGHT_KG] %s/%s SKU=%s 중량%.0fkg > 상한%.0fkg (개별중량 초과)",
                            dptnky, dptnm, sk, itemKg, cp.maxWeightKg));
                    }
                }
            }

            // ── 배차: 기본 방식으로 1회 → PS '차량 최소화'이면 대수를 더 줄이는 방법을 찾는다 ──
            DispatchCtx dx = new DispatchCtx();
            dx.vehInfo = vehInfo;       dx.carOrder = dispCars;         dx.inchMaps = inchMaps;
            dx.skumaMap = skumaMap;     dx.routeCostMap = routeCostMap; dx.ptnrInfoMap = ptnrInfoMap;
            dx.allowedCartypes = allowedCartypes; dx.cbt = Cbt;         dx.objective = objective;
            dx.cp = cp;                 dx.pid = pid;                   dx.prof = prof;
            dx.dptnm = dptnm;           dx.rqshpd = rqshpd;             dx.isMixedGroup = isMixedGroup;
            cp.quiet = false;
            List<Map<String, Object>> grpVehicles = dispatchOnce(dx, grpItems, 0, 0);
            if ("PS".equals(scope) && "MIN_VEHICLES".equals(objective)) {
                dx.deadline = minimizeDeadline;
                try {
                    grpVehicles = minimizeVehicles(dx, grpItems, grpVehicles);
                } catch (Exception mvEx) {
                    log.warn("[차량최소화] 탐색 중 예외(기본 배차 결과 사용): {}", mvEx.getMessage());
                }
            } else if ("PS".equals(scope)) {
                // 다른 목적식도 부피 때문에 못 싣는 차가 있으면, 3D 를 확인하며 나눈 결과로 바꾼다.
                double[] b0 = planScore(dx, grpVehicles);
                if (b0[1] > 0) {
                    List<Map<String, Object>> alt = dispatchOnce(dx, grpItems, 1, 0);
                    if (planScore(dx, alt)[1] < b0[1]) grpVehicles = alt;
                }
            }
            allVehicles.addAll(grpVehicles);

            // ── 그룹당 최대 배차 차량 수(MAX_VEHICLES_PER_GROUP) 검증 ──
            int vehCountThisGroup = allVehicles.size() - vehCountBefore;
            if (cp.maxVehPerGroup > 0 && vehCountThisGroup > cp.maxVehPerGroup) {
                String warn = String.format(
                    "[그룹차량수초과] %s: 배차 차량 %d대 > 제한 %d대(MAX_VEHICLES_PER_GROUP) — 수동 검토 필요",
                    dptnm.isEmpty() ? dptnky : dptnm, vehCountThisGroup, cp.maxVehPerGroup);
                log.warn("[AutoDispatch] {}", warn);
                // 이 그룹에 속한 차량들에 경고 노트 부착
                for (int vi = vehCountBefore; vi < allVehicles.size(); vi++) {
                    Object notesObj = allVehicles.get(vi).get("notes");
                    if (notesObj instanceof List) {
                        @SuppressWarnings("unchecked")
                        List<String> nlist = (List<String>) notesObj;
                        nlist.add(warn);
                    }
                }
            }

            // ══ [동적배차 진단 로그 ②] 그룹 배차 결과 — 차량별 차종/적재율/적재 납품처 ══
            //  동적 그룹에서 생성된 각 차량의 적재율을 출력한다.
            //   · 적재율 낮은 차가 여러 대 → '1대로 합칠 수 있는데 불필요하게 쪼개짐' 의심
            //   · 적재율 높음 → 물량상 불가피한 분할
            //  (동적 그룹만 상세 출력. 단독 그룹은 간략.)
            try {
                if (isDynGroup && vehCountThisGroup > 0) {
                    double capSumKg = 0, usedSumKg = 0;
                    StringBuilder vsb = new StringBuilder();
                    for (int vi = vehCountBefore; vi < allVehicles.size(); vi++) {
                        Map<String, Object> v = allVehicles.get(vi);
                        String ct   = str(v.get("cartype"));
                        double used = dbl(v.get("total_kg"));
                        double cap  = dbl(v.get("load_cap"));
                        double fill = dbl(v.get("fill_ratio"));
                        // 이 차량에 실제 적재된 납품처
                        Set<String> vdks = new LinkedHashSet<>();
                        Object io = v.get("items");
                        if (io instanceof List) for (Object o : (List<?>) io)
                            if (o instanceof Map) { String d = str(((Map<?,?>) o).get("DPTNKY")); if (!d.isEmpty()) vdks.add(d); }
                        capSumKg += cap; usedSumKg += used;
                        vsb.append(String.format("\n    차량#%d: %s 적재%.0fkg/%.0fkg(적재율%.1f%%) 납품처%s",
                                   vi - vehCountBefore + 1, ct, used, cap, fill, vdks.toString()));
                    }
                    double avgFillG = capSumKg > 0 ? usedSumKg / capSumKg * 100.0 : 0;
                    // 핵심 진단: 그룹 전체 물량이 '가장 큰 단일 차량 1대'에 실릴 수 있었는지
                    String bigCt = validCars.isEmpty() ? "?" : str(validCars.get(0).get("CARTYPE"));
                    double bigCap = vehInfo.getOrDefault(bigCt, VehInfo.EMPTY).loadKg;
                    String hint = (vehCountThisGroup >= 2 && bigCap > 0 && usedSumKg <= bigCap)
                        ? String.format(" ⚠️의심: 그룹총물량 %.0fkg ≤ 최대차(%s) %.0fkg → 1대로 가능했을 수 있음(불필요 동적분할 의심)", usedSumKg, bigCt, bigCap)
                        : String.format(" (그룹총물량 %.0fkg > 최대차 %.0fkg 또는 1대 → 분할 불가피)", usedSumKg, bigCap);
                    log.info("[동적진단②] 동적그룹 {} 배차 {}대 / 그룹평균적재율 {}%{}{}",
                             groupKey, vehCountThisGroup, String.format("%.1f", avgFillG), hint, vsb.toString());
                }
            } catch (Exception ex) {
                log.warn("[동적진단②] 로그 생성 중 예외(무시): {}", ex.getMessage());
            }
        }

        // 응답 필드 정규화
        for (Map<String, Object> v : allVehicles) {
            v.put("used_kg",   v.getOrDefault("total_kg", 0));
            v.put("load_ton",  round2(toLong(v.get("load_cap"), 0L) / 1000.0));
            v.put("cartype_nm", v.getOrDefault("cartype", ""));
            v.put("cost",      v.getOrDefault("route_cost", 0));
            v.computeIfAbsent("dynamic_yn",  k -> "");
            v.computeIfAbsent("mixed_dptnm", k -> "");
            v.computeIfAbsent("total_cbm",   k -> 0.0);
            v.computeIfAbsent("cbm_cap",     k -> 0.0);
            v.computeIfAbsent("cbm_fill",    k -> 0.0);
        }

        // ══════════════════════════════════════════════════════════════
        //  [고정차량 매칭] 자동배차 "결과"에 고정차량(VHCMA.FIX_YN='Y')을 후처리로 배정.
        //  ──────────────────────────────────────────────────────────────
        //  ★ 자동배차 엔진/제약조건은 전혀 수정하지 않는다(배차 대수·톤수·적재율 불변).
        //    결과로 선정된 각 차량의 톤수(cartype)에 맞는 고정차량 차량번호를 '라벨링'만 한다.
        //  · 대상: VHCMA FIX_YN='Y' AND USE_YN='Y' AND DEL_YN<>'Y' AND 제품군(scope) 일치
        //  · 매칭 기준: 차종(CARTYPE=톤수) 동일.
        //  · 우선순위: (같은 톤수 후보가 여러 대면) 제품군 일치 → 출하지점 일치 → 등록순.
        //  · 1:1 소진(한 차량번호는 한 결과차량에만) → 중복 배정 방지.
        //  · 매칭 실패 시 vehicle_no 공란(기존과 동일, 무영향).
        // ══════════════════════════════════════════════════════════════
        try {
            applyFixedVehicles(allVehicles, scope, vehInfo);
        } catch (Exception fvEx) {
            log.warn("[고정차량매칭] 후처리 중 예외(무시, 배차결과 영향 없음): {}", fvEx.getMessage());
        }

        // 적재뷰 좌표: 배차 판정과 같은 배치 함수로 만든다(실패해도 배차 결과에는 영향 없음)
        for (Map<String, Object> v : allVehicles) {
            try {
                Map<String, Object> plan = loadPlan(itemsOf(v), str(v.get("cartype")), str(v.get("forklift_yn")),
                                                    vehInfo, skumaMap, cp, inchMaps);
                if (plan != null) v.put("load_plan", plan);
            } catch (Exception e) {
                log.warn("[적재뷰] 배치 좌표 생성 실패(기존 방식으로 표시): {}", e.getMessage());
            }
        }

        // 요약 통계
        double totalCost = allVehicles.stream()
            .mapToDouble(v -> dbl(v.get("route_cost"))).sum();
        double avgFill = allVehicles.isEmpty() ? 0.0
            : allVehicles.stream().mapToDouble(v -> dbl(v.get("fill_ratio"))).average().orElse(0.0);
        long dynBlockedCnt = allVehicles.stream()
            .filter(v -> "N".equals(str(v.get("dynamic_yn")))).count();
        double totalCbm = allVehicles.stream()
            .mapToDouble(v -> dbl(v.get("total_cbm"))).sum();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok",                  true);
        result.put("objective",           objective);
        result.put("profile_id",          pid);
        result.put("profile_nm",          str(prof.get("PROFILE_NM")));
        result.put("applied_set_id",      setId);
        result.put("applied_set_nm",      appliedSetNm.isEmpty() ? null : appliedSetNm);

        // 실제 적용된 제약조건 요약 (프론트/사용자 확인용)
        Map<String, Object> appliedConstraints = new LinkedHashMap<>();
        appliedConstraints.put("ENTRY_TON_LIMIT",       cp.entryTonLimit);
        appliedConstraints.put("FIXED_VEH_PRIORITY",    cp.fixedVehPriority);
        appliedConstraints.put("MAX_VEHICLES_PER_GROUP", cp.maxVehPerGroup);
        appliedConstraints.put("DYNAMIC_MAX_GROUP_SIZE", cp.dynamicMaxGroupSize);
        appliedConstraints.put("MIN_FILL_RATIO",        round2(cp.minFill * 100));
        appliedConstraints.put("MAX_FILL_RATIO",        round2(cp.maxFill * 100));
        appliedConstraints.put("MAX_ROLL_STACK_TIER",   cp.maxStack);
        appliedConstraints.put("ROLL_STACK_MINIMIZE_YN", cp.rollStackMinimize);
        appliedConstraints.put("ROLL_MAX_HEIGHT_M",     cp.rollMaxHeightM);
        appliedConstraints.put("MAX_BOARD_HEIGHT_M",    cp.maxBoardHeightM);
        appliedConstraints.put("BOARD_HEIGHT_VEH_LINK_YN", cp.boardHeightVehLink);
        appliedConstraints.put("BOARD_MAX_STACK_TIER",  cp.boardMaxStack);
        appliedConstraints.put("ROLL_3D_CHECK_YN",      cp.roll3dCheck);
        appliedConstraints.put("BOARD_3D_CHECK_YN",     cp.board3dCheck);
        appliedConstraints.put("BOARD_CBM_CHECK_YN",    cp.boardCbmCheck);
        appliedConstraints.put("BOARD_MAX_TON_RATIO",   round2(cp.boardMaxTonRatio * 100));
        appliedConstraints.put("BOARD_MAX_CBM_RATIO",   round2(cp.boardMaxCbmRatio * 100));
        appliedConstraints.put("ROLL_3D_DEAD_SPACE_PCT",  cp.rollDeadSpacePct);
        appliedConstraints.put("BOARD_3D_DEAD_SPACE_PCT", cp.boardDeadSpacePct);
        appliedConstraints.put("ROLL_HEIGHT_MARGIN_M",  cp.rollHeightMarginM);
        appliedConstraints.put("ROLL_PALLET_APPLY_YN",  cp.rollPalletApply);
        appliedConstraints.put("ROLL_PALLET_DEDUCT_M",  cp.rollPalletDeductM);
        appliedConstraints.put("ROLL_TIER_PALLET_YN",   cp.rollTierPallet);   // 원지 다단 적재 시 단 사이 파렛트
        // 판지 파레트 차감 + 합짐 제약 (3D뷰/미리보기 전달용)
        appliedConstraints.put("BOARD_PALLET_APPLY_YN",  cp.boardPalletApply);
        appliedConstraints.put("BOARD_PALLET_DEDUCT_M",  cp.boardPalletDeductM);
        appliedConstraints.put("BOARD_INNER_STACK_YN",   cp.boardInnerStack);
        appliedConstraints.put("BOARD_INNER_MAX_ITEMS",  cp.boardInnerMaxItems);
        appliedConstraints.put("BOARD_INNER_SIZE_RATIO", cp.boardInnerSizeRatio);
        appliedConstraints.put("BOARD_BULK_PLT_ONLY",    cp.boardBulkPltOnly);  // 벌크 PLT 단위 전용(속분할 금지+1단)
        appliedConstraints.put("BOARD_SOK_STACK_YN",     cp.boardSokStack);     // 속단위끼리 합짐(다단적재)
        appliedConstraints.put("BOARD_SOK_MAX_ITEMS",    cp.boardSokMaxItems);
        appliedConstraints.put("BOARD_SOK_SIZE_RATIO",   cp.boardSokSizeRatio);
        appliedConstraints.put("GROUP_BY_PTNR_YN",       cp.groupByPtnr);       // [전역] 납품처 별 적재(동적차량 납품처별 앞→뒤 적재)
        appliedConstraints.put("LOAD_HEAVY_FRONT_YN",    cp.loadHeavyFront);    // [전역] 중량 우선 앞쪽 적재(납품처 블록 내 중량 내림차순)
        appliedConstraints.put("ALLOW_SPLIT_ITEM",      cp.allowSplit);  // SPLIT_ALLOWED 별칭 포함
        appliedConstraints.put("ROLL_SPLIT_ALLOWED",    cp.rollSplitAllowed);
        appliedConstraints.put("ROLL_INTEGER_ONLY",     cp.rollIntegerOnly);
        appliedConstraints.put("ROLL_MIN_QTY",          cp.rollMinQty);
        appliedConstraints.put("MAX_WEIGHT_KG",         cp.maxWeightKg);
        appliedConstraints.put("ALLOW_MIXED_LOAD",      cp.allowMixedLoad);
        appliedConstraints.put("ALLOW_MATERIAL_MIX",    cp.materialMix);
        appliedConstraints.put("MIX_UNIFIED_VEHICLE_YN", cp.mixUnifiedVehicle);
        appliedConstraints.put("MIX_BOARD_BOTTOM_FORCE", cp.mixBoardBottomForce);
        appliedConstraints.put("MIX_BOARD_SINGLE_TIER_YN", cp.mixBoardSingleTier);
        appliedConstraints.put("MIX_CONTIGUOUS_FRONT_YN", cp.mixContiguousFront);
        // HL 전용: 자동설정PLT 배차 사용유무 (HL 스코프에서만 의미, PS는 항상 false 표기)
        appliedConstraints.put("HL_AUTOPLT_YN",         "HL".equals(scope) && cp.hlAutoPltYn);
        result.put("applied_constraints", appliedConstraints);

        // ── [진단] 통합배차 적용 가능 여부 진단 정보 (UI 배너 표시용) ──────────
        //  "제약을 Y로 저장했는데 왜 2대로 나뉘는가?"를 사용자가 결과에서 바로 확인.
        Map<String, Object> diag = new LinkedHashMap<>();
        diag.put("profile_id",       pid);
        diag.put("applied_set_id",   setId);
        diag.put("set_item_count",   setItemMap.size());
        diag.put("const_row_count",  constRows.size());     // 활성 프로파일의 제약 행 수
        diag.put("ALLOW_MATERIAL_MIX",     cp.materialMix);
        diag.put("MIX_UNIFIED_VEHICLE_YN", cp.mixUnifiedVehicle);
        // ── [진단 보강] 마스터 원본값 vs 세트 오버라이드값 분리 ──────────────
        //  "마스터가 N인가(저장 안됨)" vs "세트 오버라이드가 안 먹는가"를 구분.
        //  constRows(마스터 원본, 오버라이드 미적용) 에서 직접 CONST_VALUE 를 찾는다.
        for (String dk : new String[]{"ALLOW_MATERIAL_MIX", "MIX_UNIFIED_VEHICLE_YN"}) {
            String masterRaw = "(행없음)";   // 마스터에 해당 키 자체가 없음
            String setRaw    = "(오버라이드없음)";
            for (Map<String, Object> r : constRows) {
                if (dk.equals(str(r.get("CONST_KEY"))) && str(r.get("TARGET_ID")).isEmpty()) {
                    masterRaw = str(r.get("CONST_VALUE"));
                    long cid = toLong(r.get("CONST_ID"), -1L);
                    if (cid >= 0 && setItemMap.containsKey(cid)) {
                        Map<String, Object> si = setItemMap.get(cid);
                        String pv = str(si.get("PARAM_VALUE"));
                        String ay = str(si.get("ACTIVE_YN"));
                        setRaw = "N".equalsIgnoreCase(ay) ? "(세트에서 비활성)"
                               : (pv.isEmpty() ? "(오버라이드없음)" : pv);
                    }
                    break;
                }
            }
            diag.put(dk + "_master", masterRaw);   // 마스터 TMS_DS_DISPATCH_CONST.CONST_VALUE
            diag.put(dk + "_set",    setRaw);       // 세트 PARAM_VALUE/ACTIVE_YN 오버라이드
        }
        // 통합배차 전제조건 요약
        boolean unifiedPrereq = cp.materialMix && cp.mixUnifiedVehicle;
        diag.put("unified_prereq_ok", unifiedPrereq);
        String unifiedHint;
        if (!cp.materialMix && !cp.mixUnifiedVehicle) {
            unifiedHint = "ALLOW_MATERIAL_MIX=N, MIX_UNIFIED_VEHICLE_YN=N — 두 제약이 활성 프로파일(" + pid
                + ")에 로드되지 않음. 제약조건관리에서 두 제약을 Y로 저장했는지, 그리고 그 세트가 '현재 활성 프로파일'에 연결됐는지 확인 필요.";
        } else if (!cp.materialMix) {
            unifiedHint = "ALLOW_MATERIAL_MIX=N — 재질혼적 허용이 꺼져 통합배차 전제 불충족. ALLOW_MATERIAL_MIX=Y 필요.";
        } else if (!cp.mixUnifiedVehicle) {
            unifiedHint = "MIX_UNIFIED_VEHICLE_YN=N — 통합 단일차량 배차가 꺼짐. MIX_UNIFIED_VEHICLE_YN=Y 필요.";
        } else {
            unifiedHint = "통합배차 전제 충족(ALLOW_MATERIAL_MIX=Y, MIX_UNIFIED_VEHICLE_YN=Y). "
                + "그래도 2대라면 각 그룹 원지 차량 노트의 [통합배차-불가] 사유(중량/높이 초과)를 확인.";
        }
        diag.put("unified_hint", unifiedHint);
        result.put("dispatch_diag", diag);
        log.info("[AutoDispatch][진단] profile_id={}, set_id={}, set_items={}, const_rows={}, "
                 + "ALLOW_MATERIAL_MIX={}, MIX_UNIFIED_VEHICLE_YN={} → {}",
                 pid, setId, setItemMap.size(), constRows.size(),
                 cp.materialMix, cp.mixUnifiedVehicle, unifiedHint);

        result.put("total_vehicles",      allVehicles.size());
        result.put("total_cost",          Math.round(totalCost));
        result.put("avg_fill_ratio",      round2(avgFill));
        result.put("total_cbm",           round4(totalCbm));
        result.put("dynamic_blocked_cnt", dynBlockedCnt);
        result.put("dynamic_ok_cnt",      (long) allVehicles.size() - dynBlockedCnt);
        result.put("vehicles",            allVehicles);

        // ── 자동배차 납품분할 대상 요약 (SAP RFC Z_TMS_DELIVERY_SPLIT 적용용) ──
        //   배차 결과 아이템 중 IS_SPLIT=1 인 청크를 원본 납품문서(SVBELN)+품목(SPOSNR) 단위로
        //   집계하여, 배차 확정 시 /api/ps-dispatch/split 과 동일한 RFC 호출에 사용한다.
        //   ※ runAuto() 는 시뮬레이션 단계 → 여기서 SAP 를 직접 호출하지 않고
        //     프론트가 배차 확정 시점에 RFC 를 호출하도록 대상만 전달한다.
        List<Map<String, Object>> splitTargets = new ArrayList<>();
        for (Map<String, Object> v : allVehicles) {
            Object itemsObj = v.get("items");
            if (!(itemsObj instanceof List)) continue;
            for (Object io : (List<?>) itemsObj) {
                if (!(io instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> it = (Map<String, Object>) io;
                if (toInt(it.get("IS_SPLIT")) == null || toInt(it.get("IS_SPLIT")) != 1) continue;
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("SVBELN",    str(it.get("SVBELN")));
                t.put("SPOSNR",    str(it.get("SPOSNR")));
                t.put("SKUKEY",    str(it.get("SKUKEY")));
                t.put("split_qty", it.get("SPLIT_QTY"));
                t.put("_SPLIT_IDX", it.get("_SPLIT_IDX"));
                splitTargets.add(t);
            }
        }
        result.put("split_targets",       splitTargets);
        result.put("has_split",           !splitTargets.isEmpty());

        // ── MAX_WEIGHT_KG 개별중량 초과 경고 ──
        result.put("weight_warnings",     weightWarnings);
        result.put("weight_warning_cnt",  weightWarnings.size());

        // ── 자동배차 제외 그룹 (자동배차여부=N / 수작업=Y) ──────────────
        result.put("excluded_groups",     excludedGroups);
        result.put("excluded_group_cnt",  excludedGroups.size());
        return result;
    }

    // ════════════════════════════════════════════════════════════════
    //  적재뷰(3D) 레이아웃 산출 — SAP선적탭/배차탭 3D보기 공용
    //  요청: 3D보기는 PS제약조건관리의 판지/원지 3D 물리검증 제약조건이 반영된
    //        배치(roll_layout)를 사용해야 한다. sapItems 가 TMS_SHPDI 아이템을 읽은 뒤
    //        이 메서드로 '자동배차와 동일한' 제약조건 기반 roll_layout 을 산출하여
    //        응답에 실어주면, 프론트 _lvComputePlacement 가 그 배치대로 3D를 그린다.
    //  입력 : items(대문자 SKU 아이템), cartype(차량유형명), profileId(옵션·미지정 시 활성)
    //  반환 : { ok, roll_layout:[...], roll3d_fits, board_max_height_m }
    // ════════════════════════════════════════════════════════════════
    @SuppressWarnings("unchecked")
    public Map<String, Object> computeLoadLayout(List<Map<String, Object>> items,
                                                 String cartype, Integer profileId) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            if (items == null || items.isEmpty()) {
                out.put("ok", true); out.put("roll_layout", new ArrayList<>()); return out;
            }
            // 활성 제약조건 로드 (runAuto 와 동일 소스: profile→set→const→ConstraintParams)
            ConstraintParams cp = loadConstraintParamsForLayout(profileId);
            Map<String, VehInfo> vehInfo = loadVehInfo();
            InchMaps inchMaps            = loadInchMaps();

            // 차량 제원(VehInfo) — cartype(명칭) 우선, 없으면 첫 유효차량
            VehInfo vi = (cartype != null && vehInfo.containsKey(cartype))
                       ? vehInfo.get(cartype) : null;
            if (vi == null) {
                for (VehInfo cand : vehInfo.values()) { if (cand != null && cand.loadKg > 0) { vi = cand; break; } }
            }
            if (vi == null) { out.put("ok", true); out.put("roll_layout", new ArrayList<>()); return out; }

            // SKU 마스터 로드(직경/치수 계산용) — 원지 배차와 동일 소스
            Map<String, SkuInfo> skumaMap = loadSkumaMap();

            // 원지 아이템만 3D 물리검증 → roll_layout 산출
            List<Map<String, Object>> rollItems = items.stream()
                .filter(it -> isRoll(str(it.get("SKUKEY")))).collect(Collectors.toList());

            List<Map<String, Object>> rollLayout = new ArrayList<>();
            boolean fits = true;
            if (!rollItems.isEmpty() && cp.roll3dCheck) {
                RollPhysics3D rp3d = verifyRolls3D(rollItems, skumaMap, vi, cp, inchMaps, cartype);
                if (rp3d != null && rp3d.rollLayout != null) rollLayout = rp3d.rollLayout;
                if (rp3d != null) fits = rp3d.fits;
            }

            out.put("ok", true);
            out.put("roll_layout", rollLayout);
            out.put("roll3d_fits", fits);
            if (vi == vehInfo.get(cartype)) {
                String dptnky = str(items.get(0).get("DPTNKY"));
                String fork = dptnky.isEmpty() ? "" : loadPtnrInfo(List.of(dptnky), vehInfo)
                    .getOrDefault(dptnky, PtnrInfo.EMPTY).forkliftYn;
                Map<String, Object> plan = loadPlan(items, cartype, fork, vehInfo, skumaMap, cp, inchMaps);
                if (plan != null) out.put("load_plan", plan);
            }
            out.put("board_max_height_m", cp.maxBoardHeightM);
            // ★[속합짐] sap/배차확정탭 3D·2D 가 '새 세션(자동배차 미실행)'에서도 판지 속합짐을
            //   그릴 수 있도록, 적용 제약을 응답에 함께 실어준다. 프런트 _lvExtractLoadConstraints
            //   가 읽는 키명과 동일하게 구성(runAuto 의 appliedConstraints 와 동일 키).
            //   판지 배치/합짐은 프런트 _lvComputePlacement 가 이 제약으로 산출한다.
            Map<String, Object> appliedConstraints = new LinkedHashMap<>();
            appliedConstraints.put("MAX_BOARD_HEIGHT_M",   cp.maxBoardHeightM);
            appliedConstraints.put("ROLL_TIER_PALLET_YN",  cp.rollTierPallet);    // 원지 다단 적재 시 단 사이 파렛트
            appliedConstraints.put("ROLL_PALLET_DEDUCT_M", cp.rollPalletDeductM);
            appliedConstraints.put("BOARD_MAX_STACK_TIER", cp.boardMaxStack);
            appliedConstraints.put("BOARD_SOK_STACK_YN",   cp.boardSokStack);     // 속단위끼리 합짐(다단적재)
            appliedConstraints.put("BOARD_SOK_MAX_ITEMS",  cp.boardSokMaxItems);
            appliedConstraints.put("BOARD_SOK_SIZE_RATIO", cp.boardSokSizeRatio);
            appliedConstraints.put("GROUP_BY_PTNR_YN",     cp.groupByPtnr);       // [전역] 납품처 별 적재(동적차량 납품처별 앞→뒤 적재)
            appliedConstraints.put("LOAD_HEAVY_FRONT_YN",  cp.loadHeavyFront);    // [전역] 중량 우선 앞쪽 적재(납품처 블록 내 중량 내림차순)
            out.put("applied_constraints", appliedConstraints);
            return out;
        } catch (Exception e) {
            // 레이아웃 산출 실패는 3D 표시의 '정확도' 문제일 뿐 치명적이지 않으므로
            // 조용히 빈 레이아웃 반환(프론트는 기하 추정으로 fallback).
            out.put("ok", false); out.put("error", e.getMessage());
            out.put("roll_layout", new ArrayList<>());
            return out;
        }
    }

    /** 자동배차가 쓰는 PS 프로파일(활성 목적식에 연결된 것). 적재뷰가 다른 프로파일의 제약을 읽지 않게 한다.
     *  선택 규칙은 DispatchConfigApiService.objActive 와 같다. 못 찾으면 null(첫 활성 프로파일). */
    private Integer activeObjectiveProfileId() {
        try {
            List<Map<String, Object>> rows = tmsJdbc.queryForList(
                "SELECT p.PROFILE_ID FROM KNRAWMS.TMS_DS_DISPATCH_OBJECTIVE o " +
                "JOIN KNRAWMS.TMS_DS_DISPATCH_PROFILE p ON p.OBJECTIVE = o.OBJ_CODE AND COALESCE(p.SCOPE,'PS')='PS' " +
                "WHERE o.ACTIVE_YN='Y' AND COALESCE(o.SCOPE,'PS')='PS' " +
                "ORDER BY o.OBJ_ID, CASE WHEN p.ACTIVE_YN='Y' THEN 0 ELSE 1 END, p.PROFILE_ID");
            return rows.isEmpty() ? null : toInt(rows.get(0).get("PROFILE_ID"));
        } catch (Exception e) {
            log.warn("[적재뷰] 활성 목적식 프로파일 조회 실패(첫 활성 프로파일 사용): {}", e.getMessage());
            return null;
        }
    }

    /** computeLoadLayout 전용 — 활성/지정 프로파일의 제약조건을 ConstraintParams 로 구성.
     *  (runAuto 의 profile→set→const 로드 로직과 동일 규칙, 배차 실행 없이 파라미터만 산출) */
    private ConstraintParams loadConstraintParamsForLayout(Integer profileId) {
        Map<String, Object> prof = loadProfile(profileId != null ? profileId : activeObjectiveProfileId());
        if (prof == null) return buildConstraintParams(new LinkedHashMap<>());  // 기본값
        long pid = toLong(prof.get("PROFILE_ID"), 0L);

        // 세트 오버라이드 맵
        Integer setId = toInt(prof.get("SET_ID"));
        Map<Long, Map<String, Object>> setItemMap = new LinkedHashMap<>();
        if (setId != null) {
            try {
                for (Map<String, Object> si : tmsJdbc.queryForList(
                        "SELECT i.CONST_ID, i.ACTIVE_YN, i.PARAM_VALUE" +
                        " FROM KNRAWMS.TMS_DS_DISPATCH_CONST_SET_ITEM i WHERE i.SET_ID = ?", setId)) {
                    long cid = toLong(si.get("CONST_ID"), -1L);
                    if (cid >= 0) setItemMap.put(cid, si);
                }
            } catch (Exception ignore) { /* 세트 없으면 마스터 기준 */ }
        }

        List<Map<String, Object>> constRows = tmsJdbc.queryForList(
            "SELECT * FROM KNRAWMS.TMS_DS_DISPATCH_CONST WHERE PROFILE_ID=? AND ACTIVE_YN='Y' ORDER BY SORT_SEQ", pid);
        Map<String, Map<String, Object>> C = new LinkedHashMap<>();
        for (Map<String, Object> r : constRows) {
            long constId = toLong(r.get("CONST_ID"), -1L);
            if (!setItemMap.isEmpty() && setItemMap.containsKey(constId)) {
                Map<String, Object> si = setItemMap.get(constId);
                if ("N".equalsIgnoreCase(str(si.get("ACTIVE_YN")))) continue;   // 세트 비활성
                String paramVal = str(si.get("PARAM_VALUE"));
                if (!paramVal.isEmpty()) { r = new HashMap<>(r); r.put("CONST_VALUE", paramVal); }
            }
            String tid = str(r.get("TARGET_ID"));
            if (tid.isEmpty()) C.put(str(r.get("CONST_KEY")), r);   // 전역 제약만(레이아웃 산출용)
        }
        return buildConstraintParams(C);
    }

    // ════════════════════════════════════════════════════════════════
    //  [옵션 B-1] 혼적 그룹 — 차량(빈)별 진입톤수 제약 분리 적용 헬퍼
    //    문제: 동적 혼적 그룹(_DYN_)에서 validCars 는 그룹 내 모든 납품처의 '교집합'
    //         이라, 진입톤수가 작은 납품처(예:101027=1.4톤)와 묶이면 큰 납품처
    //         (예:470185=18톤)의 단독 물량 차량까지 1.4톤으로 끌려 내려가 과분할됨.
    //    해결: '실제로 한 차에 함께 싣는 차량(여러 납품처 혼합 빈)'에만 교집합(공통)
    //         제약을 적용하고, '단일 납품처 물량만 실린 차량'은 그 납품처의 단독
    //         진입톤수(MAX_TON)를 적용한다.
    //    적용 범위: 혼적 그룹(isMixedGroup=true)에서, 빈의 고유 DPTNKY 가 정확히 1개일 때만.
    //              그 외(단독 그룹 / 혼합 빈)는 null 반환 → 기존 동작 100% 유지(무영향).
    // ════════════════════════════════════════════════════════════════
    /** 빈(차량)에 적재된 품목들의 고유 DPTNKY 가 1개면 그 납품처키, 아니면 null. */
    private String singleDptnkyOfItems(List<Map<String, Object>> items) {
        if (items == null || items.isEmpty()) return null;
        String only = null;
        for (Map<String, Object> it : items) {
            String dk = str(it.get("DPTNKY"));
            if (dk.isEmpty()) return null;            // DPTNKY 미상 → 판정 불가(혼합 취급)
            if (only == null) only = dk;
            else if (!only.equals(dk)) return null;   // 2개 이상 → 혼합
        }
        return only;
    }

    /** [B-1] 혼적 그룹의 '단일 납품처 빈'에 적용할 납품처별 단독 validCars 를 반환.
     *  적용 조건을 모두 만족할 때만 그 납품처 기준 validCars 를, 아니면 기존 groupValidCars 를 그대로 반환.
     *   · isMixedGroup=true (혼적/동적 그룹)
     *   · 빈이 단일 납품처(singleDptnky != null)
     *   · 그 납품처 MAX_TON(maxLoadKg)이 설정돼 있고, 그룹 교집합 최대차보다 커서 '확장 여지'가 있음
     *  단독 validCars = carOrder 중 적재가능 + (MAX_TON 이내) 차량. (getValidCars 의 톤수 필터와 동일 취지,
     *  단 FORCE_CARTYPE/ENTRY_TON_LIMIT 등 그룹에 이미 반영된 전역 제약은 groupValidCars 교집합을 상한으로 유지) */
    private List<Map<String, Object>> binValidCars(
            boolean isMixedGroup,
            List<Map<String, Object>> binItems,
            List<Map<String, Object>> groupValidCars,
            List<Map<String, Object>> carOrder,
            Map<String, VehInfo> vehInfo,
            Map<String, PtnrInfo> ptnrInfoMap) {
        if (!isMixedGroup) return groupValidCars;              // 단독 그룹 → 기존 그대로
        String dk = singleDptnkyOfItems(binItems);
        if (dk == null) return groupValidCars;                 // 혼합 빈 → 교집합(공통) 유지
        PtnrInfo bpi = ptnrInfoMap.getOrDefault(dk, PtnrInfo.EMPTY);
        if (bpi.maxLoadKg <= 0) return groupValidCars;         // 납품처 MAX_TON 미설정 → 기존 유지

        // 그룹 교집합 최대차 한도
        double groupMaxCap = groupValidCars.stream()
                .mapToDouble(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg)
                .max().orElse(0);
        // 납품처 단독 한도가 그룹 교집합보다 크지 않으면 확장 여지 없음 → 기존 유지(무변화)
        if (bpi.maxLoadKg <= groupMaxCap) return groupValidCars;

        // 납품처 단독 validCars = carOrder 중 적재가능 + MAX_TON 이내 (carOrder 순서=sortKey 유지)
        List<Map<String, Object>> cars = carOrder.stream()
            .filter(c -> {
                double cap = vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg;
                return cap > 0 && cap <= bpi.maxLoadKg;
            })
            .collect(Collectors.toList());
        return cars.isEmpty() ? groupValidCars : cars;
    }

    // ════════════════════════════════════════════════════════════════
    //  차량 최소화 — 같은 그룹을 여러 방식으로 배차해 보고 가장 나은 결과를 쓴다
    //    비교 순서: ① 실을 수 없는 차(3D·중량) 수 ② 차량 수 ③ 톤수 합 ④ 납품문서가 나뉜 수
    //    부피(3D) 때문에 못 싣는 차가 있으면 대수를 늘려서라도 모두 싣는다.
    // ════════════════════════════════════════════════════════════════

    /** 한 그룹을 배차할 때 공통으로 쓰는 값 */
    private static class DispatchCtx {
        Map<String, VehInfo> vehInfo;
        List<Map<String, Object>> carOrder;
        InchMaps inchMaps;
        Map<String, SkuInfo> skumaMap;
        Map<String, Map<String, Double>> routeCostMap;
        Map<String, PtnrInfo> ptnrInfoMap;
        Set<String> allowedCartypes;
        Map<String, Map<String, Map<String, Object>>> cbt;
        String objective, dptnm, rqshpd;
        ConstraintParams cp;
        long pid;
        Map<String, Object> prof;
        boolean isMixedGroup;
        long deadline;            // 탐색 종료 시각(nanoTime)
        boolean timeUp() { return System.nanoTime() - deadline > 0; }
    }

    private List<String> partnersOf(List<Map<String, Object>> items) {
        return items.stream().map(it -> str(it.get("DPTNKY"))).distinct().collect(Collectors.toList());
    }

    /** 품목들의 납품처가 모두 허용하는 차량(큰 차부터). 없으면 빈 목록. */
    private List<Map<String, Object>> commonCars(DispatchCtx x, List<Map<String, Object>> items) {
        List<Map<String, Object>> cars = null;
        for (String dk : partnersOf(items)) {
            List<Map<String, Object>> vc = getValidCars(dk, x.carOrder, x.vehInfo, x.allowedCartypes, x.ptnrInfoMap, x.cbt, x.cp);
            if (cars == null) { cars = new ArrayList<>(vc); continue; }
            Set<String> cts = vc.stream().map(c -> str(c.get("CARTYPE"))).collect(Collectors.toSet());
            cars.removeIf(c -> !cts.contains(str(c.get("CARTYPE"))));
        }
        return cars == null ? new ArrayList<>() : cars;
    }

    private double maxCapOf(DispatchCtx x, List<Map<String, Object>> cars) {
        return cars.stream().mapToDouble(c -> x.vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg).max().orElse(0);
    }

    private double itemsKg(DispatchCtx x, List<Map<String, Object>> items) {
        double kg = 0;
        for (Map<String, Object> it : items) {
            if (isRollItem(it)) kg += itemRollKg(it, x.skumaMap, x.cp.rollSingleKg);
            else if (isBoardItem(it)) kg += boardKg(it, x.skumaMap);
            else kg += dbl(it.get("KG_WEIGHT")) > 0 ? dbl(it.get("KG_WEIGHT"))
                     : dbl(it.get("GRSWGT")) > 0 ? dbl(it.get("GRSWGT")) : dbl(it.get("QTSHPO"));
        }
        return kg;
    }

    /**
     * 품목 묶음을 한 번 배차한다.
     * @param packMode     0=기본 빈패킹, 1=3D까지 확인하며 무거운 것부터, 2=3D까지 확인하며 바닥을 많이 쓰는 것부터
     * @param rollCarMinKg 원지 차량이 1대일 때 최소한 이 중량을 싣는 차로 고른다(판지를 함께 싣기 위함, 0=미사용)
     */
    private List<Map<String, Object>> dispatchOnce(DispatchCtx x, List<Map<String, Object>> srcItems,
                                                   int packMode, double rollCarMinKg) {
        List<Map<String, Object>> out = new ArrayList<>();
        ConstraintParams cp = x.cp;
        // 배차 과정에서 분할조각 수량이 합산되므로 시도마다 사본을 쓴다.
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> it : srcItems) items.add(new HashMap<>(it));

        List<Map<String, Object>> validCars = commonCars(x, items);
        if (validCars.isEmpty()) {
            validCars = x.carOrder.stream()
                .filter(c -> x.vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg > 0)
                .collect(Collectors.toList());
        }
        String dptnky = items.isEmpty() ? "" : str(items.get(0).get("DPTNKY"));
        PtnrInfo pi = x.ptnrInfoMap.getOrDefault(dptnky, PtnrInfo.EMPTY);
        boolean isDynBlocked = "N".equals(pi.dynamicYn);

        List<Map<String, Object>> rollItems  = items.stream().filter(this::isRollItem).collect(Collectors.toList());
        List<Map<String, Object>> boardItems = items.stream().filter(this::isBoardItem).collect(Collectors.toList());
        List<Map<String, Object>> otherItems = items.stream()
            .filter(it -> !isRollItem(it) && !isBoardItem(it)).collect(Collectors.toList());
        boolean isMixedLoad = !rollItems.isEmpty() && !boardItems.isEmpty();

        int prevMode = cp.packMode; double prevMin = cp.rollCarMinKg;
        cp.packMode = packMode; cp.rollCarMinKg = rollCarMinKg;
        try {
            // ── 원지+판지 합산중량 통합 1대 (MIX_UNIFIED_VEHICLE_YN=Y). 실패하면 아래 재질별 배차 ──
            _lastUnifiedFallbackReason = null;
            boolean unified = rollCarMinKg <= 0 && cp.materialMix && cp.mixUnifiedVehicle && isMixedLoad
                && tryUnifiedMixedDispatch(rollItems, boardItems, dptnky, x.dptnm, x.rqshpd, validCars, x.vehInfo,
                    x.carOrder, x.inchMaps, x.skumaMap, x.routeCostMap, x.ptnrInfoMap,
                    x.objective, cp, x.pid, x.prof, x.isMixedGroup, isDynBlocked, pi, out);
            if (!unified) {
                if (!rollItems.isEmpty()) {
                    processRollItems(rollItems, dptnky, x.dptnm, x.rqshpd, validCars, x.vehInfo,
                        x.carOrder, x.inchMaps, x.skumaMap, x.routeCostMap, x.ptnrInfoMap,
                        x.objective, cp, x.pid, x.prof, x.isMixedGroup, isMixedLoad, isDynBlocked, pi, out);
                }
                // 통합 1대가 안 된 사유를 원지 차량 노트에 남긴다.
                if (_lastUnifiedFallbackReason != null) {
                    for (Map<String, Object> v : out) addNote(v, _lastUnifiedFallbackReason);
                    _lastUnifiedFallbackReason = null;
                }
                // ── 원지 차량의 여유(중량 + 바닥)에 판지를 싣고, 남은 판지만 별도 배차 (ALLOW_MATERIAL_MIX=Y) ──
                if (cp.materialMix && isMixedLoad && !out.isEmpty()) {
                    boardItems = fillBoardsIntoRollVehicles(boardItems, out, 0, out.size(),
                        x.vehInfo, x.skumaMap, x.ptnrInfoMap, cp);
                }
                if (!boardItems.isEmpty()) {
                    processBoardItems(boardItems, dptnky, x.dptnm, x.rqshpd, validCars, x.vehInfo,
                        x.carOrder, x.skumaMap, x.routeCostMap, x.ptnrInfoMap,
                        x.objective, cp, x.pid, x.prof, x.isMixedGroup, isMixedLoad, isDynBlocked, pi, out);
                }
            }
            // 기타 품목은 통합 여부와 관계없이 별도 배차한다.
            if (!otherItems.isEmpty()) {
                processOtherItems(otherItems, dptnky, x.dptnm, x.rqshpd, validCars, x.vehInfo,
                    x.routeCostMap, x.objective, cp, x.pid, x.prof, isDynBlocked, pi, out);
            }
        } finally {
            cp.packMode = prevMode; cp.rollCarMinKg = prevMin;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void addNote(Map<String, Object> v, String note) {
        if (v.get("notes") instanceof List) ((List<String>) v.get("notes")).add(note);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> itemsOf(Map<String, Object> v) {
        return v.get("items") instanceof List ? (List<Map<String, Object>>) v.get("items") : Collections.emptyList();
    }

    /** 배차된 차량에 실제로 실을 수 있는가(중량 + 3D). 꺼진 검증은 통과로 본다. */
    private boolean isLoadable(DispatchCtx x, Map<String, Object> v) {
        if (Boolean.TRUE.equals(v.get("dispatch_blocked"))) return false;
        String ct = str(v.get("cartype"));
        VehInfo vi = x.vehInfo.getOrDefault(ct, VehInfo.EMPTY);
        List<Map<String, Object>> items = itemsOf(v);
        if (vi.loadKg > 0 && itemsKg(x, items) > vi.loadKg + 0.5) return false;
        List<Map<String, Object>> rolls  = items.stream().filter(this::isRollItem).collect(Collectors.toList());
        List<Map<String, Object>> boards = items.stream().filter(this::isBoardItem).collect(Collectors.toList());
        double floor = 0;
        if (!rolls.isEmpty() && x.cp.roll3dCheck) {
            RollPhysics3D r = verifyRolls3D(rolls, x.skumaMap, vi, x.cp, x.inchMaps, ct);
            if (!r.fits && !r.summary.contains("스킵")) return false;
            floor += r.usedLengthM;
        }
        if (!boards.isEmpty() && x.cp.board3dCheck) {
            BoardPhysics3D b = verifyBoards3D(boards, x.skumaMap, vi, x.cp, str(v.get("forklift_yn")));
            if (!b.fits && !b.summary.contains("스킵")) return false;
            floor += b.usedLengthM;
        }
        // 원지 옆 바닥에 판지를 나란히 싣는 차량은 두 바닥 길이의 합도 적재함 안에 들어야 한다.
        //  (원지 위에 올려 싣는 통합 차량은 배차할 때 높이까지 확인했다.)
        return "Y".equals(str(v.get("load_stacked_yn"))) || !x.cp.mix3dCheck
            || rolls.isEmpty() || boards.isEmpty() || floor <= vi.lengthM + 0.001;
    }

    /** {차량 수, 실을 수 없는 차 수, 톤수 합(kg), 차량별 납품문서 수 합} — 작을수록 좋다. */
    private double[] planScore(DispatchCtx x, List<Map<String, Object>> plan) {
        double bad = 0, cap = 0, docs = 0;
        for (Map<String, Object> v : plan) {
            if (!isLoadable(x, v)) bad++;
            cap += dbl(v.get("load_cap"));
            docs += itemsOf(v).stream().map(AutoDispatchService::docKey).distinct().count();
        }
        return new double[]{ plan.size(), bad, cap, docs };
    }

    /** loadFirst=true: 실을 수 있는지 → 대수 → 톤수 → 문서 분할, false: 대수부터 */
    private boolean better(double[] a, double[] b, boolean loadFirst) {
        for (int i : loadFirst ? new int[]{1, 0, 2, 3} : new int[]{0, 1, 2, 3}) if (Math.abs(a[i] - b[i]) > 1e-6) return a[i] < b[i];
        return false;
    }

    private double planKg(DispatchCtx x, List<Map<String, Object>> plan) {
        return plan.stream().mapToDouble(v -> itemsKg(x, itemsOf(v))).sum();
    }

    /** 품목 묶음을 여러 방식으로 배차한 결과들 */
    private List<List<Map<String, Object>>> tryDispatch(DispatchCtx x, List<Map<String, Object>> items, boolean withDefault) {
        List<List<Map<String, Object>>> plans = new ArrayList<>();
        if (withDefault) plans.add(dispatchOnce(x, items, 0, 0));
        plans.add(dispatchOnce(x, items, 1, 0));
        plans.add(dispatchOnce(x, items, 2, 0));
        // 원지+판지 총중량이 한 대에 들어가면, 원지 차량을 키워 판지를 옆 바닥에 함께 싣는 방법도 본다.
        double kg = itemsKg(x, items);
        if (x.cp.materialMix && items.stream().anyMatch(this::isRollItem) && items.stream().anyMatch(this::isBoardItem)) {
            List<Map<String, Object>> cars = commonCars(x, items);
            Collections.reverse(cars);   // 작은 차부터
            for (Map<String, Object> c : cars) {
                double cap = x.vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg;
                if (cap < kg) continue;
                List<Map<String, Object>> one = dispatchOnce(x, items, 1, cap);
                if (one.size() == 1 && isLoadable(x, one.get(0))) { plans.add(one); break; }
            }
        }
        return plans;
    }

    private List<Map<String, Object>> pickBest(DispatchCtx x, List<List<Map<String, Object>>> plans, boolean loadFirst) {
        List<Map<String, Object>> best = null; double[] bs = null;
        for (List<Map<String, Object>> p : plans) {
            double[] sc = planScore(x, p);
            if (best == null || better(sc, bs, loadFirst)) { best = p; bs = sc; }
        }
        return best;
    }

    /** 같은 품목의 조각이 섞여 있고 그중 원본 잔량 조각이 있으면 true (한 차로 합치면 불필요한 분할이 남는다). */
    private boolean hasRemainderPiece(List<Map<String, Object>> items) {
        Map<String, Integer> cnt = new HashMap<>();
        Set<String> rem = new HashSet<>();
        for (Map<String, Object> it : items) {
            String k = str(it.get("SHPOKY")) + "|" + str(it.get("SHPOIT"));
            cnt.merge(k, 1, Integer::sum);
            Integer sp = toInt(it.get("IS_SPLIT"));
            if (sp == null || sp != 1) rem.add(k);
        }
        return rem.stream().anyMatch(k -> cnt.get(k) > 1);
    }

    /** 두 차량의 짐을 한 대로 합칠 수 있으면 합친다. 더 합칠 수 없을 때까지 반복한다. */
    private List<Map<String, Object>> mergeVehicles(DispatchCtx x, List<Map<String, Object>> plan) {
        List<Map<String, Object>> vs = new ArrayList<>(plan);
        boolean merged = true;
        while (merged && vs.size() > 1 && !x.timeUp()) {
            merged = false;
            vs.sort(Comparator.comparingDouble((Map<String, Object> v) -> dbl(v.get("total_kg"))));
            search:
            for (int i = 0; i < vs.size(); i++) {
                for (int k = vs.size() - 1; k > i && !x.timeUp(); k--) {
                    List<Map<String, Object>> u = new ArrayList<>(itemsOf(vs.get(i)));
                    u.addAll(itemsOf(vs.get(k)));
                    if (itemsKg(x, u) > maxCapOf(x, commonCars(x, u)) || hasRemainderPiece(u)) continue;
                    List<Map<String, Object>> one = pickBest(x, tryDispatch(x, u, false), true);
                    if (one.size() != 1 || !isLoadable(x, one.get(0))) continue;
                    vs.remove(k); vs.remove(i); vs.addAll(one);
                    merged = true;
                    break search;
                }
            }
        }
        return vs;
    }

    private List<Map<String, Object>> minimizeVehicles(DispatchCtx x, List<Map<String, Object>> items,
                                                       List<Map<String, Object>> base) {
        double[] baseScore = planScore(x, base);
        if (base.size() <= 1 && baseScore[1] == 0) return base;      // 이미 적재 가능한 1대
        x.cp.quiet = true;   // 이하 시도는 진단 로그를 남기지 않는다(그룹 처리마다 dispatchOnce 전에 초기화)

        // ── 납품처 묶는 방법 ──
        //  동적·혼적 그룹을 통째로 처리하면 진입톤수가 가장 작은 납품처의 차량으로 전체 물량이 잘게 나뉜다.
        //  → 통째로 / 납품처별로 / 진입톤수 경계에서 나눠 각각 배차해 비교한다.
        List<String> dks = partnersOf(items);
        Map<String, Double> lim = new HashMap<>();
        for (String dk : dks) {
            lim.put(dk, maxCapOf(x, getValidCars(dk, x.carOrder, x.vehInfo, x.allowedCartypes, x.ptnrInfoMap, x.cbt, x.cp)));
        }
        List<List<Set<String>>> partitions = new ArrayList<>();
        partitions.add(List.of(new LinkedHashSet<>(dks)));
        if (dks.size() > 1) {
            List<Set<String>> each = new ArrayList<>();
            for (String dk : dks) each.add(new LinkedHashSet<>(List.of(dk)));
            partitions.add(each);
            for (double cut : new TreeSet<>(lim.values())) {
                Set<String> lo = new LinkedHashSet<>(), hi = new LinkedHashSet<>();
                for (String dk : dks) (lim.get(dk) < cut ? lo : hi).add(dk);
                if (!lo.isEmpty() && !hi.isEmpty()) partitions.add(List.of(lo, hi));
            }
        }

        double baseKg = planKg(x, base);
        List<Map<String, Object>> best = base; double[] bs = baseScore;
        if (bs[1] > 0) {   // 탐색 시간이 모자라도 못 싣는 차는 나누도록 먼저 한 번 나눠 본다
            List<Map<String, Object>> alt = dispatchOnce(x, items, 1, 0);
            double[] sc = planScore(x, alt);
            if (Math.abs(planKg(x, alt) - baseKg) <= 1.0 && better(sc, bs, true)) { best = alt; bs = sc; }
        }
        for (List<Set<String>> part : partitions) {
            if (x.timeUp()) { log.warn("[차량최소화] 탐색 시간 상한 도달 — {}", x.dptnm); break; }
            List<List<List<Map<String, Object>>>> tries = new ArrayList<>();
            for (Set<String> ks : part) {
                tries.add(tryDispatch(x, items.stream()
                    .filter(it -> ks.contains(str(it.get("DPTNKY")))).collect(Collectors.toList()), true));
            }
            for (boolean loadFirst : new boolean[]{true, false}) {
                List<Map<String, Object>> plan = new ArrayList<>();
                for (List<List<Map<String, Object>>> t : tries) plan.addAll(pickBest(x, t, loadFirst));
                for (List<Map<String, Object>> cand : List.of(plan, mergeVehicles(x, plan))) {
                    if (Math.abs(planKg(x, cand) - baseKg) > 1.0) continue;   // 물량이 달라진 결과는 쓰지 않는다
                    double[] sc = planScore(x, cand);
                    if (better(sc, bs, true)) { best = cand; bs = sc; }
                }
            }
        }
        if (bs[1] > 0) {
            for (Map<String, Object> v : best) if (!isLoadable(x, v)) {
                addNote(v, "[적재불가-확인] 더 나눠도 이 납품처에 들어갈 수 있는 차에 실을 수 없음 — 진입톤수 또는 차량을 확인");
            }
        }
        if (best != base) {
            String msg = String.format("[차량최소화] 기본 방식 %.0f대(차량한도 합 %.1f톤) → %.0f대(%.1f톤)",
                baseScore[0], baseScore[2] / 1000, bs[0], bs[2] / 1000);
            log.info("{} — {}", msg, x.dptnm);
            for (Map<String, Object> v : best) addNote(v, msg);
        }
        return best;
    }

    /**
     * 실제로 실리는지(fits) 확인하며 차량별로 담는다. 큰 것부터 기존 차량 전체에 넣어 본다.
     *  · 같은 원본 품목(srcKey)의 조각은 되도록 한 차에 둔다 → 납품문서 분할 최소화.
     *  · 마지막에 짐이 적은 차를 다른 차들의 여유에 나눠 실어 없앨 수 있으면 없앤다(이때만 조각을 나눈다).
     */
    private List<List<Map<String, Object>>> packByFit(
            List<Map<String, Object>> units,
            java.util.function.Function<Map<String, Object>, String> srcKey,
            java.util.function.ToDoubleFunction<List<Map<String, Object>>> size,
            java.util.function.Predicate<List<Map<String, Object>>> fits) {
        Map<String, List<Map<String, Object>>> bySrc = new LinkedHashMap<>();
        for (Map<String, Object> u : units) bySrc.computeIfAbsent(srcKey.apply(u), z -> new ArrayList<>()).add(u);
        List<List<Map<String, Object>>> pieces = new ArrayList<>();
        for (List<Map<String, Object>> g : bySrc.values()) {
            if (g.size() == 1 || fits.test(g)) { pieces.add(g); continue; }
            List<Map<String, Object>> cur = new ArrayList<>();   // 한 대에 다 못 싣는 품목은 가득 채운 만큼씩 끊는다
            for (Map<String, Object> u : g) {
                cur.add(u);
                if (cur.size() > 1 && !fits.test(cur)) {
                    cur.remove(cur.size() - 1); pieces.add(cur);
                    cur = new ArrayList<>(List.of(u));
                }
            }
            pieces.add(cur);
        }
        Map<List<Map<String, Object>>, Double> sz = new IdentityHashMap<>();
        for (List<Map<String, Object>> pc : pieces) sz.put(pc, size.applyAsDouble(pc));
        pieces.sort(Comparator.comparingDouble((List<Map<String, Object>> pc) -> sz.get(pc)).reversed());

        List<List<Map<String, Object>>> bins = new ArrayList<>();
        for (List<Map<String, Object>> pc : pieces) if (!placeInto(bins, pc, fits)) bins.add(new ArrayList<>(pc));

        boolean removed = true;
        while (removed && bins.size() > 1) {
            removed = false;
            bins.sort(Comparator.comparingDouble(size));
            for (int i = 0; i < bins.size() && !removed; i++) {
                List<List<Map<String, Object>>> rest = new ArrayList<>();
                for (int k = bins.size() - 1; k >= 0; k--) if (k != i) rest.add(new ArrayList<>(bins.get(k)));
                boolean all = true;
                for (Map<String, Object> u : bins.get(i)) if (!placeInto(rest, List.of(u), fits)) { all = false; break; }
                if (all) { bins = rest; removed = true; }
            }
        }
        return bins;
    }

    private static String docKey(Map<String, Object> it) {
        return str(it.get("SVBELN")) + "|" + str(it.get("SHPOKY"));
    }

    private boolean placeInto(List<List<Map<String, Object>>> bins, List<Map<String, Object>> piece,
                              java.util.function.Predicate<List<Map<String, Object>>> fits) {
        for (List<Map<String, Object>> b : bins) {
            List<Map<String, Object>> t = new ArrayList<>(b);
            t.addAll(piece);
            if (fits.test(t)) { b.addAll(piece); return true; }
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════
    //  원지 배차 (FFD/BFD BinPacking)
    // ════════════════════════════════════════════════════════════════

    private void processRollItems(
        List<Map<String, Object>> rollItems,
        String dptnky, String dptnm, String rqshpd,
        List<Map<String, Object>> validCars,
        Map<String, VehInfo> vehInfo,
        List<Map<String, Object>> carOrder,
        InchMaps inchMaps,
        Map<String, SkuInfo> skumaMap,
        Map<String, Map<String, Double>> routeCostMap,
        Map<String, PtnrInfo> ptnrInfoMap,
        String objective, ConstraintParams cp,
        long pid, Map<String, Object> prof,
        boolean isMixedGroup, boolean isMixedLoad,
        boolean isDynBlocked, PtnrInfo pi,
        List<Map<String, Object>> allVehicles
    ) {
        // [옵션 B-1 — 근본] 혼적 그룹이라도 '이 원지 물량 전체가 단일 납품처' 이면,
        //   그 납품처 단독 진입톤수(MAX_TON) 기준 validCars 로 교체한다. 이렇게 해야
        //   bigCar/bigCap/분할상한(사전분할·빈패킹)이 교집합(1.4톤)이 아니라 납품처
        //   최대차(예:18톤) 기준으로 계산되어, 큰 차 1대로 묶인다.
        //   (혼합 물량/단독 그룹/MAX_TON 미설정/확장여지 없음 → 기존 validCars 그대로 → 무영향)
        validCars = binValidCars(isMixedGroup, rollItems, validCars, carOrder, vehInfo, ptnrInfoMap);
        String bigCar = validCars.isEmpty() ? "판별불가" : str(validCars.get(0).get("CARTYPE"));
        double bigCap = vehInfo.getOrDefault(bigCar, VehInfo.EMPTY).loadKg;
        if (bigCap <= 0) bigCap = 99_999_999.0;
        Map<String, Integer> bI12 = inchMaps.cap12.getOrDefault(bigCar, Collections.emptyMap());
        Map<String, Integer> bI3  = inchMaps.cap3.getOrDefault(bigCar, Collections.emptyMap());

        // ALLOW_SPLIT 사전 분할
        List<Map<String, Object>> splitItems = new ArrayList<>();
        List<String> splitNotesPre = new ArrayList<>();

        for (Map<String, Object> it : rollItems) {
            String sk    = str(it.get("SKUKEY"));
            String uom   = str(it.get("UOMKEY"));
            String inch  = getInch(sk);
            String grm   = rollKey(sk);
            int maxRc    = (inch.equals("12인치") ? bI12 : bI3).getOrDefault(grm, 0);

            // ── 원지 사전 분할 대상 판정 ────────────────────────────────────────
            //  [분할 게이트] 원지 전용 분할 허용(ROLL_SPLIT_ALLOWED, 미설정 시 공통
            //  ALLOW_SPLIT_ITEM 상속) 이어야 분할. 그리고 롤 단위 출고(R)이거나,
            //  KG 단위라도 중량이 최대차 한도(bigCap)를 초과하면 분할 대상.
            //  ※ 원지 분할은 '중량을 쪼개는 것'이 아니라 '롤(1롤) 개수 단위 정수' 로만
            //    수행한다(rollIntegerOnly, 기본 Y). 1롤 미만 소수 분할은 하지 않는다.
            boolean splitEligible = cp.rollSplitAllowed && isRoll(sk)
                && ("R".equals(uom) || itemRollKg(it, skumaMap, cp.rollSingleKg) > bigCap
                    || (cp.packMode > 0 && cp.roll3dCheck && !verifyRolls3D(List.of(it), skumaMap,
                            vehInfo.getOrDefault(bigCar, VehInfo.EMPTY), cp, inchMaps, bigCar).fits));
            if (splitEligible) {
                int totalRolls = Math.max(1, itemRollCount(it, skumaMap, cp.rollSingleKg)); // 전체 롤 수(정수)
                double totalKgIt = itemRollKg(it, skumaMap, cp.rollSingleKg);
                double perRollKg = totalRolls > 0 ? totalKgIt / totalRolls : cp.rollSingleKg; // 1롤 중량
                // 한 차량 수용 가능 롤 수 = floor(차량한도 / 1롤중량) — 롤 '개수' 단위(정수)
                int rollsByKg    = perRollKg > 0 ? (int) Math.floor(bigCap / perRollKg) : totalRolls;

                // ── [보완된 옵션A] 분할 단위(chunkRolls) 산정 ─────────────────────────
                //  (기존) chunkRolls = min(maxRc(1단정원), rollsByKg) → 1단 정원만 상한으로
                //         써서, 다단(최대 cp.maxStack 단) 적재가 가능한데도 25롤이 1단 15롤로
                //         조기 분할되던 문제. (예: 18톤 3인치 1단 15롤 → 무조건 15+10)
                //  (개선) ① 다단 반영: maxRc × '높이 허용 단수(effStack)' 로 1차 상한 확대.
                //              effStack = min(maxStack, floor((차량유효높이+간격)/(원지폭+간격)))
                //              — 사용자 요구("단수 3단 반영, 단 물리검증 시 차량 높이 이하로만").
                //         ② 3D 실수용량 반영: 실제 검증기(verifyRolls3D)를 bigCar(최대차)에
                //              대해 이분탐색 호출하여 '중량·길이(Y축)·높이(Z축) 모두' 담기는
                //              최대 롤수(fit3d)를 측정 → 추정 괴리 없이 3D 판정과 100% 일치.
                //              (ROLL_3D_CHECK_YN=N 이면 중량 기준 상한만 사용)
                //  ※ 최종 분할단위는 위 상한들과 totalRolls 중 최솟값. 조각이 그래도 3D에
                //    안 담기면 뒤단(차량선정)에서 업그레이드/재분할로 최종 방어한다.
                double rollWmSplit = rollWidthMm(it, skumaMap, sk) / 1000.0;
                double effHSplit   = rollEffH(bigCar, pi.forkliftYn, vehInfo, cp);
                if (cp.rollMaxHeightM > 0) effHSplit = Math.min(effHSplit, cp.rollMaxHeightM);
                int effStack = cp.rollTiersWithin(effHSplit, rollWmSplit);
                // 1차 상한: 다단 1단정원(maxRc×effStack) 과 중량기준 중 작은 값
                int maxRcStacked = maxRc > 0 ? maxRc * effStack : totalRolls;
                int chunkRolls   = Math.min(Math.min(maxRcStacked, rollsByKg), totalRolls);
                // 2차 상한: bigCar 3D 실수용량(중량+길이+높이) 으로 보정 — 3D 검증 활성 시
                if (cp.roll3dCheck && chunkRolls > 1) {
                    int fit3d = maxRollsFitOnCar(it, chunkRolls, perRollKg, bigCar, vehInfo, cp, inchMaps, skumaMap);
                    if (fit3d > 0 && fit3d < chunkRolls) {
                        splitNotesPre.add(String.format(
                            "[분할-3D반영] %s#%s — 최대차 %s 3D 실수용 %d롤(≤%d단) 기준으로 분할단위 %d→%d롤 보정",
                            str(it.get("SHPOKY")), str(it.get("SHPOIT")), bigCar, fit3d, effStack, chunkRolls, fit3d));
                        chunkRolls = fit3d;
                    }
                }
                // 최소 배차 롤수(ROLL_MIN_QTY) 하한 보정 — 단, 전체 롤수를 넘지 않음
                chunkRolls = Math.min(totalRolls, Math.max(chunkRolls, cp.rollMinQty));
                // 정수 롤 단위 강제(rollIntegerOnly): chunkRolls 는 이미 정수. 최소 1롤 보장.
                if (cp.rollIntegerOnly) chunkRolls = Math.max(1, chunkRolls);

                if (chunkRolls > 0 && chunkRolls < totalRolls) {
                    int remain = totalRolls, idx = 1;
                    int guard = totalRolls + 5; // 무한루프 방지(최악 1롤씩 → totalRolls 회)
                    while (remain > 0 && guard-- > 0) {
                        int cr = Math.min(chunkRolls, remain);   // 각 차량 롤 수(정수)
                        // ── [3D 초과 시 차량 추가 분할] ────────────────────────────────
                        //  이 조각(cr롤)이 최대차(bigCar)에 3D(중량+길이+높이)로 담기지 않으면,
                        //  담기는 최대 롤수까지 cr 을 낮춰 '한 대 더'로 쪼갠다(추가 분할).
                        //  (ROLL_3D_CHECK_YN=Y 일 때만. 담을 수 있는 최대치는 이분탐색으로 측정.)
                        if (cp.roll3dCheck && cr > 1
                            && !rolls3DFitsOnCar(it, cr, perRollKg, bigCar, vehInfo, cp, inchMaps, skumaMap)) {
                            int fitNow = maxRollsFitOnCar(it, cr - 1, perRollKg, bigCar, vehInfo, cp, inchMaps, skumaMap);
                            int crAdj  = Math.max(1, fitNow); // 최소 1롤은 보장(1롤도 불가면 뒤단 차단/업그레이드가 처리)
                            if (crAdj < cr) {
                                splitNotesPre.add(String.format(
                                    "[분할-3D추가분할] %s#%s 조각#%d — 최대차 %s 3D 적재불가 → %d→%d롤로 축소(차량 추가 분할)",
                                    str(it.get("SHPOKY")), str(it.get("SHPOIT")), idx, bigCar, cr, crAdj));
                                cr = crAdj;
                            }
                        }
                        double ckKg = round4(cr * perRollKg);     // 이 청크의 KG 중량(롤수×1롤중량)
                        Map<String, Object> chunk = new HashMap<>(it);
                        // ── [버그수정] QTSHPO(납품수량) 단위 = KG (롤수 아님) ─────────────────
                        //   TMS_SHPDI.QTSHPO 는 KG 단위 컬럼이다. 과거엔 여기에 '롤 개수(cr)'를
                        //   넣어, 배차저장(splitTmsShpdiRow)에서 원본 KG 수량(예:9,280)에서
                        //   롤수(예:9)만 차감 → 원본이 9,280→9 로 '쪼개지는' 데이터 파손이
                        //   발생했다(수량/중량 불일치, 미리보기 "9 KG" 오표기). 롤의 분할수량은
                        //   KG(ckKg)로 저장하여 KG 단위 일관성을 확보한다(롤수는 KG_WEIGHT/롤수
                        //   표기용 별도 산출로 커버).
                        chunk.put("QTSHPO", ckKg);
                        chunk.put("KG_WEIGHT", ckKg);
                        chunk.put("_SPLIT_FROM", it.get("SHPOIT"));
                        chunk.put("_SPLIT_IDX",  idx);
                        chunk.put("_SPLIT_ROLLS", cr);            // 참고용 롤 개수(표기/로그용)
                        // ★★[근본수정] '마지막 조각(원본 잔량)'은 분할 chunk 가 아니라 '원본행을
                        //   그대로 쓰는 non-split 항목'으로 만든다.
                        //   [배경] N대로 나눌 때 올바른 분할은 'N-1개만 신규로 떼어내고, 마지막 1개는
                        //     원본행(원본 SHPOIT)을 그대로 사용'이다(원본 전량 = 분할합 + 잔량).
                        //   [기존 버그] 과거엔 N개 '전부'를 IS_SPLIT=1 분할 chunk 로 만들어, 배차저장
                        //     splitTmsShpdiRow 가 앞 N-1개는 신규행을 만들지만 마지막 조각은
                        //     splitQty>=원본잔량 이라 null(분할불필요) 반환 → 그 chunk 의 STDLNR 이
                        //     '원본행'에 부여되지 못하고(신규행 키로만 갱신 시도) 원본행이 미배차로
                        //     남았다. 결과: 원본행이 STDLNR 미부여 → 좌측 목록 미배차 + 그 차량 누락
                        //     (미리보기 59대 ↔ 저장 53대 불일치).
                        //   [해결] remain 이 이번 조각으로 모두 소진(remain - cr <= 0)되는 '마지막
                        //     조각'은 IS_SPLIT 를 세팅하지 않고(원본행 사용), 분할 메타도 넣지 않는다.
                        //     → 배차저장이 원본행(SHPOKY,SHPOIT) 에 직접 STDLNR 을 부여 → 미배차 해소.
                        boolean isLastChunk = (remain - cr) <= 0;
                        if (!isLastChunk) {
                            // ── SAP 납품분할 RFC 적용을 위한 표준 분할 메타(앞 N-1개 조각만) ──
                            //   자동배차 결과 확정(배차저장) 시, 이 메타로 /api/ps-dispatch/split
                            //   과 동일하게 Z_TMS_DELIVERY_SPLIT RFC 를 호출한다.
                            chunk.put("IS_SPLIT",   1);
                            // ★[버그수정] SAP 납품분할 대상은 'SAP 납품문서번호(SVBELN)'다.
                            //   SVBELN 은 반드시 it.SVBELN 사용(없으면 SHPOKY 폴백).
                            chunk.put("SVBELN",     !str(it.get("SVBELN")).isEmpty()
                                                    ? str(it.get("SVBELN")) : str(it.get("SHPOKY")));
                            chunk.put("SPOSNR",     str(it.get("SHPOIT")));   // 품목순번
                            chunk.put("SKUKEY",     str(it.get("SKUKEY")));
                            chunk.put("SPLIT_QTY",  ckKg);                     // 분할수량(KG)
                            chunk.put("ORG_SHPOKY", str(it.get("SHPOKY")));
                            chunk.put("ORG_SHPOIT", str(it.get("SHPOIT")));
                        } else {
                            // 마지막 조각 = 원본행 그대로 사용(분할 안 함). SHPOKY/SHPOIT 원본 유지,
                            //   IS_SPLIT 미세팅 → 배차저장이 원본행에 직접 STDLNR 부여.
                            chunk.put("IS_SPLIT", 0);
                            chunk.remove("SPLIT_QTY");
                            chunk.remove("ORG_SHPOKY");
                            chunk.remove("ORG_SHPOIT");
                        }
                        splitItems.add(chunk);
                        remain -= cr; idx++;
                    }
                    int chunkCount = (int) Math.ceil((double) totalRolls / chunkRolls);
                    splitNotesPre.add(String.format(
                        "[납품분할] %s#%s — 원지 총%d롤을 롤(1롤)단위로 차량당 최대%d롤씩 %d대로 분할"
                        + "(정수 롤 단위, 중량분할 아님)",
                        str(it.get("SHPOKY")), str(it.get("SHPOIT")), totalRolls, chunkRolls, chunkCount));
                    continue;
                }
            }
            // KG_WEIGHT 미설정 시 계산
            Map<String, Object> itc = new HashMap<>(it);
            if (dbl(itc.get("KG_WEIGHT")) <= 0) itc.put("KG_WEIGHT", itemRollKg(it, skumaMap, cp.rollSingleKg));
            splitItems.add(itc);
        }

        // 목적식별 정렬
        if ("MAX_FILL".equals(objective)) {
            splitItems.sort(Comparator.comparingDouble(x -> itemRollKg(x, skumaMap, cp.rollSingleKg)));
        } else {
            splitItems.sort(Comparator.comparingDouble((Map<String, Object> x) -> itemRollKg(x, skumaMap, cp.rollSingleKg)).reversed());
        }

        // FFD / BFD BinPacking
        List<RollBin> bins = new ArrayList<>();
        if (cp.packMode > 0) {
            final double capF = bigCap; final String carF = bigCar;
            final VehInfo viF = vehInfo.getOrDefault(bigCar, VehInfo.EMPTY);
            java.util.function.Predicate<List<Map<String, Object>>> fits = l -> {
                RollBin t = rollBinOf(l, skumaMap, cp);
                if (t.totalKg > capF) return false;
                int st = l.stream().mapToInt(i -> rollEffStack(carF, i, str(i.get("SKUKEY")), skumaMap, vehInfo, cp, pi.forkliftYn)).max().orElse(1);
                if (!canAbsorbRollBin(new RollBin(), t, capF, bI12, bI3, st)) return false;
                return !cp.roll3dCheck || verifyRolls3D(l, skumaMap, viF, cp, inchMaps, carF).fits;
            };
            java.util.function.ToDoubleFunction<List<Map<String, Object>>> size = l -> cp.packMode == 2
                ? verifyRolls3D(l, skumaMap, viF, cp, inchMaps, carF).usedFloorRatio
                : rollBinOf(l, skumaMap, cp).totalKg;
            int[] no = {0};   // 원지 조각은 이미 한 대분 이하이므로 각각 따로 다룬다
            for (List<Map<String, Object>> l : packByFit(splitItems, u -> "" + (no[0]++), size, fits)) {
                bins.add(rollBinOf(l, skumaMap, cp));
            }
        }
        for (Map<String, Object> it : cp.packMode > 0 ? new ArrayList<Map<String, Object>>() : splitItems) {
            double qtyKg = itemRollKg(it, skumaMap, cp.rollSingleKg);
            String inch  = getInch(str(it.get("SKUKEY")));
            String grm   = rollKey(str(it.get("SKUKEY")));
            int rc       = itemRollCount(it, skumaMap, cp.rollSingleKg);

            boolean placed = false;
            List<RollBin> searchBins = bins;
            if ("MAX_FILL".equals(objective)) {
                final double cap = bigCap;  // lambda capture용 final 복사
                searchBins = bins.stream()
                    .sorted(Comparator.comparingDouble(b -> cap - b.totalKg))
                    .collect(Collectors.toList());
            }

            // [다단 반영] 이 품목의 최대차(bigCar) 기준 적재 단수 → 빈 정원 상한을 다단으로.
            int effStackBin = rollEffStack(bigCar, it, str(it.get("SKUKEY")), skumaMap, vehInfo, cp, pi.forkliftYn);
            for (RollBin b : searchBins) {
                if (canFitRollBin(b, qtyKg, inch, grm, rc, bigCap, bI12, bI3, effStackBin)) {
                    b.items.add(it); b.totalKg += qtyKg;
                    if ("12인치".equals(inch)) b.v12.merge(grm, rc, Integer::sum);
                    else if ("3인치".equals(inch)) b.v3.merge(grm, rc, Integer::sum);
                    placed = true; break;
                }
            }
            if (!placed) {
                RollBin nb = new RollBin();
                nb.items.add(it); nb.totalKg = qtyKg;
                if ("12인치".equals(inch)) nb.v12.put(grm, rc);
                else if ("3인치".equals(inch)) nb.v3.put(grm, rc);
                bins.add(nb);
            }
        }

        // ══════════════════════════════════════════════════════════════
        //  [원지진단] 왜 N대로 쪼개졌는가? — 고정노선/단일납품처 원지 배차도
        //  진단 가능하도록 빈패킹 결과를 로그로 남긴다(동적배차 외 케이스 포함).
        //  · 소형차 다수 배차(예: 운지지류포장 1.4톤×5+3.5톤×2)의 원인이
        //    '인치×평량별 차량 정원(DS_INCH MAX_COUNT)'인지, '중량 한도'인지,
        //    '물량 자체 과다'인지를 수치로 확인할 수 있게 한다.
        //  · bins.size()>=2 (분할 발생) 일 때만 출력하여 로그 과다 방지.
        // ══════════════════════════════════════════════════════════════
        try {
            if (!cp.quiet && bins.size() >= 2 && log.isInfoEnabled()) {
                String dptForLog = splitItems.isEmpty() ? "?" :
                    (str(splitItems.get(0).get("DPTNM")).isEmpty()
                        ? str(splitItems.get(0).get("DPTNKY"))
                        : str(splitItems.get(0).get("DPTNM")));
                // 전체 롤수/중량 합계
                int    totalRollsAll = 0;
                double totalKgAll    = 0.0;
                // 인치×평량별 총 롤수 집계 (정원 대비 몇 대 필요한지 설명용)
                Map<String, Integer> rollsByInchGrm = new LinkedHashMap<>();
                for (Map<String, Object> it : splitItems) {
                    String sk  = str(it.get("SKUKEY"));
                    String ic  = getInch(sk);
                    String gr  = rollKey(sk);
                    int    rcx = itemRollCount(it, skumaMap, cp.rollSingleKg);
                    totalRollsAll += rcx;
                    totalKgAll    += itemRollKg(it, skumaMap, cp.rollSingleKg);
                    rollsByInchGrm.merge(ic + "/" + gr + "평량", rcx, Integer::sum);
                }
                log.info("[원지진단①] 납품처 '{}' — 원지 총 {}롤 / 총중량 {}kg({}t) → 빈패킹 결과 차량 {}대로 분할",
                        dptForLog, totalRollsAll, Math.round(totalKgAll),
                        String.format("%.1f", totalKgAll / 1000.0), bins.size());
                // 납품처 최대톤수(MAX_TON) 제약 적용 현황 — 한도 초과 배차 발생 여부 추적용
                log.info("[원지진단①-MAX_TON] 납품처 최대톤수 라벨='{}' 한도={}kg / 최대차(bigCar)='{}' {}kg{}",
                        pi.maxTonLabel, Math.round(pi.maxLoadKg), bigCar, Math.round(bigCap),
                        (pi.maxLoadKg > 0 && bigCap > pi.maxLoadKg)
                            ? " ⚠️ 후보필터 폴백 가능성(한도 이하 차량 미존재 시 상한 무시)"
                            : "");
                // 최대차(bigCar) 기준 인치×평량별 1대 정원(MAX_COUNT) 및 필요대수(정원기준)
                final int rollTiersDiag = Math.max(1, cp.maxStack);
                rollsByInchGrm.forEach((ig, rolls) -> {
                    String inchKey = ig.startsWith("12") ? "12인치" : (ig.startsWith("3") ? "3인치" : "");
                    String grmKey  = ig.replace("12인치/", "").replace("3인치/", "").replace("평량", "");
                    int floorCap = "12인치".equals(inchKey) ? bI12.getOrDefault(grmKey, 0)
                                 : "3인치".equals(inchKey)  ? bI3.getOrDefault(grmKey, 0) : 0;
                    int stackCap = floorCap * rollTiersDiag;   // 다단 수용량 = 1단정원×단수
                    String needTxt = stackCap > 0
                        ? String.format("최대차 1대 정원 %d롤(1단%d롤×%d단) → 이 조합만으로 최소 %d대 필요",
                                stackCap, floorCap, rollTiersDiag, (int)Math.ceil((double)rolls / stackCap))
                        : "DS_INCH 정원 미등록(인치제약 없음, 중량/3D 기준 분할)";
                    log.info("[원지진단②]   · {} : {}롤 — {}", ig, rolls, needTxt);
                });
                // 빈(차량)별 적재 현황
                for (int bi = 0; bi < bins.size(); bi++) {
                    RollBin bb = bins.get(bi);
                    int bRolls = bb.items.stream()
                        .filter(x -> isRoll(str(x.get("SKUKEY"))))
                        .mapToInt(x -> itemRollCount(x, skumaMap, cp.rollSingleKg)).sum();
                    double fillPct = bigCap > 0 ? bb.totalKg / bigCap * 100 : 0;
                    log.info("[원지진단③]   빈#{} : {}롤 / {}kg (최대차대비 {}%) — 12인치{} 3인치{}",
                            bi + 1, bRolls, Math.round(bb.totalKg),
                            String.format("%.0f", fillPct), bb.v12, bb.v3);
                }
                log.info("[원지진단④] 판정 가이드 — 위 ②에서 '정원기준 필요대수'의 합이 실제 분할대수와 같으면 "
                        + "인치×평량 정원(DS_INCH MAX_COUNT) 제약에 의한 불가피한 분할, "
                        + "정원 미등록인데 분할됐다면 중량/3D(높이·바닥) 제약이 원인");
            }
        } catch (Exception diagEx) {
            log.warn("[원지진단] 진단 로그 생성 중 예외(무시): {}", diagEx.getMessage());
        }

        // ══════════════════════════════════════════════════════════════
        //  [A안] 빈(차량) 통합 후처리 — 같은 동적그룹/납품처 내 원지끼리도 통합 시도
        //  ──────────────────────────────────────────────────────────────
        //  문제: FFD 빈패킹은 각 빈을 독립적으로 채워, 소량 원지가 별도 빈(→ 소형차)
        //    으로 남는 경우가 있다(예: 동적그룹 _DYN_470299 의 1.4톤 단독 배차).
        //  개선: 빈패킹 결과를 돌며 '작은 빈'을 '다른 빈'에 통째로 합칠 수 있으면
        //    (= 합친 뒤에도 중량 한도 bigCap + 인치×평량 정원 MAX_COUNT 를 모두 만족)
        //    병합한다. 이는 기존 canFitRollBin 과 동일한 물리 제약만 사용하므로
        //    과적/정원초과를 유발하지 않는다(3D 높이·바닥 검증은 이후 기존 차량선정
        //    루프가 빈별로 그대로 수행 → 불가 시 업그레이드/차단, 안전성 유지).
        //  ※ 기존 고정노선 단일납품처도 동일하게 '합칠 수 있으면 합치는' 방향이라
        //    적재율이 오르거나 그대로이며, 분할대수가 늘지는 않는다(PS 무영향).
        // ══════════════════════════════════════════════════════════════
        try {
            if (cp.packMode == 0 && bins.size() >= 2) {
                int mergedCount = 0;
                // 작은 빈(뒤쪽, 적재량 적음)부터 다른 빈에 흡수 시도 → 소형차 잔여빈 제거
                bins.sort(Comparator.comparingDouble((RollBin b) -> b.totalKg)); // 적은 것부터
                for (int si = 0; si < bins.size(); si++) {
                    RollBin small = bins.get(si);
                    if (small == null || small.items.isEmpty()) continue;
                    // [다단 반영] small(src) 원지 품목 기준 최대차 적재 단수 → 흡수 정원 상한을 다단으로.
                    int effStackAbsorb = 1;
                    for (Map<String, Object> si0 : small.items) {
                        String sk0 = str(si0.get("SKUKEY"));
                        if (isRoll(sk0)) {
                            effStackAbsorb = Math.max(effStackAbsorb,
                                rollEffStack(bigCar, si0, sk0, skumaMap, vehInfo, cp, pi.forkliftYn));
                        }
                    }
                    // 흡수 대상(target): 자기 자신 제외, 적재량 큰 빈부터 시도(큰 빈에 합쳐 잔여빈 소멸)
                    RollBin target = null;
                    double bestTargetKg = -1;
                    for (int ti = 0; ti < bins.size(); ti++) {
                        if (ti == si) continue;
                        RollBin cand = bins.get(ti);
                        if (cand == null || cand.items.isEmpty()) continue;
                        // small 의 '모든 롤'을 cand 에 넣을 수 있는지(중량+인치×평량 다단정원) 검사
                        if (canAbsorbRollBin(cand, small, bigCap, bI12, bI3, effStackAbsorb)) {
                            if (cand.totalKg > bestTargetKg) { bestTargetKg = cand.totalKg; target = cand; }
                        }
                    }
                    if (target != null) {
                        // 병합: small 의 롤을 target 으로 이동
                        for (Map<String, Object> it : small.items) {
                            String sk = str(it.get("SKUKEY"));
                            String inch = getInch(sk), grm = rollKey(sk);
                            int rc = itemRollCount(it, skumaMap, cp.rollSingleKg);
                            target.items.add(it);
                            target.totalKg += itemRollKg(it, skumaMap, cp.rollSingleKg);
                            if ("12인치".equals(inch)) target.v12.merge(grm, rc, Integer::sum);
                            else if ("3인치".equals(inch)) target.v3.merge(grm, rc, Integer::sum);
                        }
                        small.items.clear(); small.totalKg = 0;
                        mergedCount++;
                    }
                }
                if (mergedCount > 0) {
                    bins.removeIf(b -> b == null || b.items.isEmpty());
                    log.info("[원지통합] {}개 빈을 더 큰 차량으로 통합 → 최종 차량 {}대 (소형차 과분할 완화, 중량/인치×평량 정원 내 안전 통합)",
                             mergedCount, bins.size());
                }
            }
        } catch (Exception mgEx) {
            log.warn("[원지통합] 빈 통합 후처리 중 예외(무시, 기존 분할 유지): {}", mgEx.getMessage());
        }

        for (RollBin b : bins) {
            double vehKg = b.totalKg;

            // 인치 기준 최소 차량
            Map<String, Integer> v12r = new HashMap<>(), v3r = new HashMap<>();
            for (Map<String, Object> it : b.items) {
                String inch = getInch(str(it.get("SKUKEY")));
                String grm  = rollKey(str(it.get("SKUKEY")));
                int rc = itemRollCount(it, skumaMap, cp.rollSingleKg);
                if ("12인치".equals(inch)) v12r.merge(grm, rc, Integer::sum);
                else if ("3인치".equals(inch)) v3r.merge(grm, rc, Integer::sum);
            }
            // [개선] 차량 선정 시 다단 적재(원지 최대 적재단수 cp.maxStack)를 반영 →
            //   1단정원만으로 과대선정(예: 적재율 낮은데 18톤)되던 문제 해소.
            final int rollTiers = Math.max(1, cp.maxStack);
            // [옵션 B-1] 혼적 그룹에서 '이 빈이 단일 납품처' 이면 그 납품처 단독 validCars/MAX_TON 적용.
            //   (단독 그룹/혼합 빈/미설정은 기존 그룹 validCars·pi.maxLoadKg 그대로 → 무영향)
            List<Map<String, Object>> binCars = binValidCars(isMixedGroup, b.items, validCars, carOrder, vehInfo, ptnrInfoMap);
            //   맞는 차 중 가장 작은 차로 키운다. 단 차량최소화 탐색이 없는 목적식의 혼적은 판지 실을 자리를 남기려 큰 차부터 본다.
            List<Map<String, Object>> upCars = isMixedLoad && cp.materialMix && !"MIN_VEHICLES".equals(objective)
                ? binCars : smallFirst(binCars);
            //   인치 정원·업그레이드 후보도 binCars(이 차에 실린 납품처가 모두 허용하는 차량) 안에서만 고른다.
            List<String> cands = new ArrayList<>();
            v12r.forEach((g, rc) -> cands.add(findCar(inchMaps.cap12, g, rc, binCars, vehInfo, rollTiers)));
            v3r.forEach( (g, rc) -> cands.add(findCar(inchMaps.cap3,  g, rc, binCars, vehInfo, rollTiers)));

            String inchCar   = cands.isEmpty() ? bigCar
                : cands.stream().min(Comparator.comparingInt(ct -> sortKey(ct, carOrder))).orElse(bigCar);
            String costCar   = selectCar(bins.size() == 1 ? Math.max(vehKg, cp.rollCarMinKg) : vehKg,
                binCars, vehInfo, dptnky, objective, cp, routeCostMap);
            String vehCar    = sortKey(inchCar, carOrder) <= sortKey(costCar, carOrder) ? inchCar : costCar;

            // 높이 검사 + 차량 업그레이드 (기존 단순 높이 검사)
            List<String> notes = new ArrayList<>(splitNotesPre);
            if (isDynBlocked) notes.add("[동적배차불가] DYNAMIC_YN=N → 고정노선 전용 오더");
            else if ("Y".equals(pi.dynamicYn)) notes.add("[동적배차가능] DYNAMIC_YN=Y");
            // [HL 전용] 자동설정PLT 배차 적용 표시 — 출고예정정보 '납품수량(PLT)'(ORD_PLTQTY) 합계를 PLT 개수로 적용.
            //  (PS 스코프에서는 HL_AUTOPLT_YN 이 항상 false 이므로 미표시 → PS 무영향)
            if (cp.hlAutoPltYn)
                notes.add("[HL 자동설정PLT] 납품수량(PLT) 기준 배차 적용");

            // ── [보조] 원지 단순 높이검사 (3D 물리검증 전 1차 스크리닝) ──────────────
            //  초과 시 더 큰 차량으로 업그레이드 시도 → 실패하면 rollHeightBlocked=true 로
            //  '배차 차단' 처리(경고 노트만 남기던 기존 동작에서 차단으로 강화).
            //  [정확도 개선] 단수는 min(maxStack,3) 고정이 아니라, 차량 유효높이/ROLL_MAX_HEIGHT_M
            //  상한 안에서 실제로 쌓을 수 있는 단수(= 3D 확정 단수와 동일 공식)를 사용한다.
            boolean rollHeightBlocked = false;   // 원지 높이초과 배차 차단 플래그
            double  rollBlockedStackH = 0.0;     // 차단 사유 표시용(필요 적재높이)
            double  rollBlockedCapH   = 0.0;     // 차단 사유 표시용(가용 상한)
            final double TIER_GAP_M   = cp.rollTierGapM();   // 단 사이 간격(3D 검증과 동일)
            for (Map<String, Object> it : b.items) {
                String sk = str(it.get("SKUKEY"));
                if (!isRoll(sk)) continue;
                Double dmm = calcRollDiameter(cp.rollSingleKg, sk);
                if (dmm == null) continue;

                // ── 원지 세워 적재(수직) : 1단 높이 = 원지 폭(widthMm), 직경 아님 ──
                //  실제 상차와 동일하게 원통을 세워 적재하므로 다단 높이는 폭 기준.
                double rollWmm = rollWidthMm(it, skumaMap, sk);
                double effH        = rollEffH(vehCar, pi.forkliftYn, vehInfo, cp);
                // ── 원지 다단 적재높이 상한(ROLL_MAX_HEIGHT_M) 차량높이 연동 ──
                //  설정값이 있으면 차량 가용높이와 min() 하여 실제 적용 상한으로 사용.
                if (cp.rollMaxHeightM > 0) effH = Math.min(effH, cp.rollMaxHeightM);

                // 상한 내에서 실제로 쌓을 수 있는 단수(= 3D heightTierCap 과 동일 공식).
                //  tiers = min(maxStack, floor((상한 + 간격)/(원지폭 + 간격))), 최소 1단.
                double rollWm      = rollWmm / 1000.0;
                int    actualStack = cp.rollTiersWithin(effH, rollWm);
                // 적재 높이 = 원지폭 × 단수 + 단간격 + 안전마진(ROLL_HEIGHT_MARGIN_M)
                double stackH      = rollWm * actualStack + TIER_GAP_M * (actualStack - 1)
                                     + cp.rollHeightMarginM;

                if (stackH > effH + 1e-6) {
                    boolean upgraded = false;
                    for (Map<String, Object> c : upCars) {
                        String ct = str(c.get("CARTYPE"));
                        if (sortKey(ct, carOrder) >= sortKey(vehCar, carOrder)) continue;
                        if (vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg < vehKg) continue;   // 중량도 담아야 한다
                        if (rollEffH(ct, pi.forkliftYn, vehInfo, cp) + 1e-6 >= stackH) {
                            notes.add("[높이업그레이드] " + vehCar + "→" + ct);
                            vehCar = ct; upgraded = true; break;
                        }
                    }
                    if (!upgraded) {
                        // [강화] 업그레이드 불가 → 경고가 아니라 '배차 차단'으로 처리.
                        rollHeightBlocked = true;
                        if (stackH > rollBlockedStackH) { rollBlockedStackH = stackH; rollBlockedCapH = effH; }
                        notes.add(String.format("[높이초과-배차차단] %s 원지폭%.0fmm(세워적재)×%d단=%.2fm > 적재가능높이%.2fm",
                            sk, rollWmm, actualStack, stackH, effH));
                    }
                }
            }

            // ── 원지 3D 물리검증 (ROLL_3D_CHECK_YN=N 이면 스킵) ────────
            VehInfo vi3d  = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY);
            RollPhysics3D rp3d;
            if (cp.roll3dCheck) {
                rp3d = verifyRolls3D(b.items, skumaMap, vi3d, cp, inchMaps, vehCar);
            } else {
                rp3d = RollPhysics3D.fail("[3D-원지검증] 비활성화(ROLL_3D_CHECK_YN=N) — 스킵");
                rp3d.fits = true;  // 검증 스킵 시 업그레이드 로직 미동작하도록 통과 처리
            }
            notes.add(rp3d.summary);
            notes.addAll(rp3d.layerNotes);

            // 3D 검증 결과 적재 불가 → 더 큰 차량으로 업그레이드 시도
            if (cp.roll3dCheck && !rp3d.fits && !rp3d.summary.contains("스킵")) {
                boolean upgraded3d = false;
                for (Map<String, Object> c : upCars) {
                    String ct = str(c.get("CARTYPE"));
                    if (sortKey(ct, carOrder) >= sortKey(vehCar, carOrder)) continue;
                    if (vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg < vehKg) continue;   // 중량도 담아야 한다
                    VehInfo cvi = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
                    RollPhysics3D rp3dUp = verifyRolls3D(b.items, skumaMap, cvi, cp, inchMaps, ct);
                    if (rp3dUp.fits) {
                        notes.add(String.format("[3D-원지-업그레이드] %s→%s (3D 공간 부족 해소)", vehCar, ct));
                        vehCar = ct; upgraded3d = true; rp3d = rp3dUp;
                        notes.add(rp3dUp.summary);
                        break;
                    }
                }
                if (!upgraded3d) {
                    notes.add("[3D-원지-수동확인] 가용 차량 중 3D 배치 가능한 차량 없음 — 수동 배차 필요");
                    // [강화] 3D 검증이 '높이초과'로 적재불가이고 업그레이드도 불가하면 배차 차단.
                    if (rp3d.heightOver) {
                        rollHeightBlocked = true;
                        if (rp3d.stackHeightM > rollBlockedStackH) {
                            rollBlockedStackH = rp3d.stackHeightM;
                            rollBlockedCapH   = rp3d.heightCapM;
                        }
                        notes.add(String.format(
                            "[3D-원지-높이초과-배차차단] 원지 적재높이 %.2fm > 적재가능높이 상한 %.2fm — 배차 보류(수동 확인 필요)",
                            rp3d.stackHeightM, rp3d.heightCapM));
                    }
                }
            }
            // ── [차단 표시] 원지 높이초과 배차차단 최종 노트(결과 상단 노출용) ──────
            if (rollHeightBlocked) {
                notes.add(0, String.format(
                    "⛔ [배차차단-높이초과] 원지 적재높이 %.2fm 가 적재가능높이 상한 %.2fm 를 초과하여 "
                    + "자동배차를 차단했습니다. (제약조건 ROLL_MAX_HEIGHT_M / 차량 유효높이 확인, "
                    + "단수 하향 또는 차량 상향 후 재배차 필요)",
                    rollBlockedStackH, rollBlockedCapH));
            }
            // ─────────────────────────────────────────────────────────

            VehInfo vi    = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY);
            double cap    = vi.loadKg;
            double fill   = cap > 0 ? vehKg / cap * 100 : 0;
            double costVal = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                             .getOrDefault(vehCar, 0.0);
            int totalRc    = b.items.stream()
                .filter(it -> isRoll(str(it.get("SKUKEY"))))
                .mapToInt(it -> itemRollCount(it, skumaMap, cp.rollSingleKg)).sum();
            notes.add(String.format("[%s] %s 선정 (적재%.0fkg / 한도%.0fkg / 적재율%.1f%%%s)",
                objective, vehCar, vehKg, cap, fill,
                costVal > 0 ? String.format(" / 운송비%,.0f원", costVal) : ""));
            // [차량선정-다단반영] 인치 기준 차량선정 시 원지 최대 적재단수(MAX_ROLL_STACK_TIER)를
            //   수용량(1단정원×단수)으로 반영 → 1단정원 초과 물량도 과대차량 선정 없이 작은 차 우선.
            notes.add(String.format(
                "[차량선정-다단반영] 원지 최대 적재단수 %d단 기준 수용량으로 차량 선정 (총 %d롤)",
                Math.max(1, cp.maxStack), totalRc));
            // ── [중량초과 경고] 선정 차량 한도를 적재중량이 초과한 경우 명확히 플래그 ──
            //  selectCar 가 수용 가능한 차가 없을 때 '가장 큰 차'를 폴백 반환하므로,
            //  최대차 한도까지 초과하면 과적 상태로 배차된다(적재율 100% 초과). 이 경우
            //  분할 불가(단일 품목이 최대차 초과 등) 상황이므로 수동확인 경고를 남긴다.
            boolean rollOverload = cap > 0 && vehKg > cap;
            if (rollOverload) {
                //  원지 분할이 꺼져 있으면(ROLL_SPLIT_ALLOWED=N) 분할 미수행이 과적 원인일 수
                //  있으므로 안내를 분기한다.
                String fixHint = cp.rollSplitAllowed
                    ? "단일 롤 1개가 최대차 한도를 초과하는 등 롤 단위로도 분할 불가 → 더 큰 차량 검토 필요(수동 확인)."
                    : "원지 분할이 꺼져 있음(ROLL_SPLIT_ALLOWED=N) → 제약조건에서 원지 분할 허용(Y)으로 변경하면 롤 단위로 분할 배차됩니다.";
                notes.add(String.format(
                    "[중량초과-수동확인] 적재%.0fkg > 선정차량 최대한도%.0fkg(%s) · 적재율%.1f%% — %s",
                    vehKg, cap, vehCar, fill, fixHint));
            }
            if (isMixedLoad) {
                notes.add("[혼적-Z축] 원지 하단(바닥) / 판지 상단 배치 강제 (파손 방지)");
                notes.add("[혼적-Y축] LIFO: 나중 하차→안쪽 / 먼저 하차→문 쪽 배치");
                if (cp.mixContiguousFront) {
                    notes.add("[혼적-Y축] 전면 순차 적재(MIX_CONTIGUOUS_FRONT_YN=Y): "
                            + "적재함 앞(진행방향)부터 원지→판지를 간격 없이 연속 배치 → "
                            + "가운데 빈 공간 제거, 하중 전면 집중(안정성↑)");
                }
            }

            Map<String, Object> vrow = new LinkedHashMap<>();
            // [이슈1] 혼적/동적 그룹이면 dptnm 을 "이 차량에 실제 적재된 납품처" 기준으로 확정.
            //  (프런트 배차목록/시각화/저장이 모두 dptnm 을 쓰므로, 여기서 확정해야 모든 경로가 일치)
            String dptnmDisp = isMixedGroup ? mixedLabelOf(b.items, dptnm.startsWith("동적(")) : dptnm;
            vrow.put("dptnky",        dptnky);   vrow.put("dptnm",    dptnmDisp);
            vrow.put("rqshpd",        rqshpd);   vrow.put("cartype",  vehCar);
            vrow.put("total_kg",      round2(vehKg));
            vrow.put("load_cap",      cap);
            vrow.put("spare_kg",      round2(cap - vehKg));
            vrow.put("fill_ratio",    round2(fill));
            vrow.put("overload",      rollOverload);   // 선정차량 한도 초과(과적) 여부
            // [배차결과최소분할] 이 차량에 담긴 같은 납품문서 분할조각을 1건으로 병합(배차결과 기준).
            b.items = mergeSplitChunksPerVehicle(b.items);
            vrow.put("items",         b.items);
            vrow.put("item_cnt",      b.items.size());
            // [HL 자동설정PLT] PLT 개수 = 적재 품목들의 납품수량(PLT) 합계 (PS 스코프는 0 → 무영향)
            vrow.put("hl_autoplt_qty", hlAutoPltQtyOf(cp, b.items));
            vrow.put("material_type", "ROLL");
            vrow.put("roll_count",    totalRc);
            vrow.put("route_cost",    costVal);
            vrow.put("objective",     objective);
            vrow.put("profile_id",    pid);
            vrow.put("profile_nm",    str(prof.get("PROFILE_NM")));
            vrow.put("notes",         notes);
            vrow.put("physics3d_roll_fits",        rp3d.fits);
            vrow.put("physics3d_roll_floor_pct",   round2(rp3d.usedFloorRatio));
            vrow.put("physics3d_roll_stack_height", round2(rp3d.stackHeightM));
            // ── [높이초과 차단] 배차결과 표시용 플래그 ────────────────────────────
            //  roll_height_over    : 원지 적재높이가 적재가능높이 상한을 초과했는지(3D 검증 결과)
            //  roll_height_cap     : 적용된 적재가능높이 상한(m) = min(차량유효높이, ROLL_MAX_HEIGHT_M)
            //  dispatch_blocked    : 높이초과로 자동배차가 차단되었는지(수동 확인 필요)
            //  blocked_reason      : 차단 사유(배차결과 뱃지/안내 문구용)
            vrow.put("roll_height_over",  rp3d.heightOver || rollHeightBlocked);
            vrow.put("roll_height_cap",   round2(rp3d.heightCapM > 0 ? rp3d.heightCapM : rollBlockedCapH));
            vrow.put("dispatch_blocked",  rollHeightBlocked);
            if (rollHeightBlocked) {
                vrow.put("blocked_reason", String.format(
                    "원지 적재높이 %.2fm > 적재가능높이 상한 %.2fm (높이초과)",
                    rollBlockedStackH, rollBlockedCapH));
            }
            // 프런트 적재 시각화(_lvComputePlacement)와 동일 배치를 위한 DS_INCH 기반 레이아웃
            vrow.put("roll_layout",   rp3d.rollLayout);
            // 혼적 Y축 전면 순차(연속) 적재 플래그 — 프런트 뷰가 원지→판지를 빈틈없이 이어 배치
            vrow.put("mix_contiguous_front", cp.mixContiguousFront);
            vrow.put("is_mixed",      isMixedGroup);
            vrow.put("is_mixed_load", isMixedLoad);
            // [이슈1] 라벨을 그룹 후보 전체가 아닌 "이 차량(b.items)에 실제 적재된 납품처" 기준으로 생성
            //  (이 메서드에는 isDynGroup 파라미터가 없어, 전달받은 dptnm 접두로 동적 여부 판정)
            vrow.put("mixed_dptnm",   isMixedGroup ? mixedLabelOf(b.items, dptnm.startsWith("동적(")) : "");
            vrow.put("forklift_yn",   pi.forkliftYn);
            vrow.put("dynamic_yn",    pi.dynamicYn);
            vrow.put("deadline_time", pi.deadlineTime);
            vrow.put("max_ton_label", pi.maxTonLabel);
            allVehicles.add(vrow);
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  판지 배차 (CBM + 중량 이중 한계 검증 Double-Threshold Check)
    // ════════════════════════════════════════════════════════════════

    private void processBoardItems(
        List<Map<String, Object>> boardItems,
        String dptnky, String dptnm, String rqshpd,
        List<Map<String, Object>> validCars,
        Map<String, VehInfo> vehInfo,
        List<Map<String, Object>> carOrder,
        Map<String, SkuInfo> skumaMap,
        Map<String, Map<String, Double>> routeCostMap,
        Map<String, PtnrInfo> ptnrInfoMap,
        String objective, ConstraintParams cp,
        long pid, Map<String, Object> prof,
        boolean isMixedGroup, boolean isMixedLoad,
        boolean isDynBlocked, PtnrInfo pi,
        List<Map<String, Object>> allVehicles
    ) {
        // [옵션 B-1 — 근본] 혼적 그룹이라도 '이 판지 물량 전체가 단일 납품처' 이면,
        //   그 납품처 단독 진입톤수(MAX_TON) 기준 validCars 로 교체 → bigCar/bigCap/
        //   capKgThreshold(사전분할·빈패킹 상한)가 교집합(1.4톤)이 아니라 납품처
        //   최대차(예:18톤) 기준으로 계산되어 큰 차 1대로 묶인다.
        //   (혼합 물량/단독 그룹/MAX_TON 미설정/확장여지 없음 → 기존 validCars 그대로 → 무영향)
        {
            List<Map<String, Object>> _vcBefore = validCars;
            validCars = binValidCars(isMixedGroup, boardItems, validCars, carOrder, vehInfo, ptnrInfoMap);
            // [B-1 진단] 혼적그룹 판지 진입 시 납품처 구성/교체 여부 — 왜 교체 안 되는지 확정용.
            java.util.Set<String> _dks = boardItems.stream().map(it -> str(it.get("DPTNKY")))
                .filter(s -> !s.isEmpty()).collect(Collectors.toSet());
            if (!cp.quiet) log.info("[B1진단-판지] isMixedGroup={}, 판지품목 납품처={}, singleDk={}, validCars교체={}, bigCar후보={}",
                isMixedGroup, _dks, singleDptnkyOfItems(boardItems),
                (validCars != _vcBefore) ? "YES" : "NO",
                validCars.isEmpty() ? "?" : str(validCars.get(0).get("CARTYPE")));
        }
        String bigCar = validCars.isEmpty() ? "판별불가" : str(validCars.get(0).get("CARTYPE"));
        VehInfo bigVi = vehInfo.getOrDefault(bigCar, VehInfo.EMPTY);
        double bigCap = bigVi.loadKg > 0 ? bigVi.loadKg : 99_999_999.0;
        double bigH   = bigVi.effectiveHeightM;
        double bigCbm = bigVi.lengthM * bigVi.widthM * bigH;

        // Double-Threshold: 중량 OR CBM 초과 시 새 차량
        // 상한 비율 반영: BOARD_MAX_TON_RATIO(중량), BOARD_MAX_CBM_RATIO(CBM)
        // CBM 검증 토글: BOARD_CBM_CHECK_YN=N 이면 CBM 초과 판단 스킵(중량만 검사)
        double capKgThreshold  = bigCap * cp.boardMaxTonRatio;
        double capCbmThreshold = bigCbm * cp.boardMaxCbmRatio;

        // ── [ALLOW_SPLIT_ITEM] 판지 단일 아이템 사전 분할 ─────────────────────
        //  원인/수정: 아래 bin-packing 은 '아이템(문서) 단위'로만 차량을 나눈다
        //    (ko = !curB.isEmpty() && curKg+qtyKg > 임계치). 따라서 단일 판지 문서 1건이
        //    가장 큰 차량 용량을 초과해도(예: 270,000kg / 17,000kg = 적재율 1588%) 쪼개지
        //    못하고 한 대에 통째로 배정돼 적재율이 비현실적으로 튀었다(원지에는 사전분할이
        //    있으나 판지에는 없었음).
        //  조치: ALLOW_SPLIT_ITEM=Y 이면, 큰 차량의 중량 임계치(capKgThreshold) / CBM 임계치
        //    (capCbmThreshold) 를 넘는 판지 아이템을 QTSHPO(번들/연 수) 기준으로 여러 청크로
        //    미리 분할한다. 각 청크에 원지 분할과 동일한 SAP 납품분할 메타를 부여(IS_SPLIT 등)해
        //    배차저장 시 Z_TMS_DELIVERY_SPLIT RFC 로 실제 분할이 이어지게 한다.
        List<Map<String, Object>> boardItemsSplit = new ArrayList<>();
        List<String> boardSplitNotes = new ArrayList<>();

        // ── [벌크 PLT 단위 전용 분할] BOARD_BULK_PLT_ONLY=Y ─────────────────────────
        //  요구사항: 벌크(SKUKEY 끝자리 'B') 판지는 '속 단위 분할 불가' → PLT(단) 단위로만 배차.
        //    · 1PLT = PLT_PER_UNIT(출고예정정보 'PLT당 개수') R.
        //    · 납품연수(QTSHPO)를 PLT 경계로 쪼갠다: 온전 PLT(각 pltPerUnit R) + 자투리 PLT(나머지 R).
        //      예) 8R / PLT당 5R → [5R(온전PLT)] + [3R(자투리PLT)] = 2PLT.
        //    · 자투리(나머지 R>0, 1PLT 미만)에는 _BULK_REMNANT=1 플래그를 달아 미리보기/목록에 표시.
        //    · 각 청크를 '독립 판지 아이템'으로 bin-packing 에 넣어 차량 분배가 PLT 경계로만 일어나게 한다.
        //  (끝자리 'A' 속포장 / PLT당개수 미조회 / 제약 N 이면 기존 로직 그대로 → 무영향)
        if (cp.boardBulkPltOnly || (cp.packMode > 0 && cp.allowSplit && cp.board3dCheck)) {
            List<Map<String, Object>> bulkExpanded = new ArrayList<>();
            for (Map<String, Object> it : boardItems) {
                String bsk       = str(it.get("SKUKEY"));
                String bLast     = bsk.isEmpty() ? "" : bsk.substring(bsk.length() - 1).toUpperCase();
                boolean bIsBulk  = "B".equals(bLast);
                double  bPltPer  = dbl(it.get("PLT_PER_UNIT"));   // 1PLT당 연수(R)
                double  bQtyR    = dbl(it.get("QTSHPO"));         // 납품 연수(R)
                // 벌크 + PLT당개수 유효 + 1PLT 초과(=쪼갤 여지) 일 때만 PLT 경계 분할
                boolean canCut = bPltPer > 0 && bQtyR > bPltPer + 1e-6;
                // 벌크가 아니어도 가장 큰 차에 3D 로 다 못 실으면 PLT 단위로 나눠 여러 대에 싣는다.
                boolean over3d = canCut && !bIsBulk && cp.packMode > 0 && cp.allowSplit && cp.board3dCheck
                    && !verifyBoards3D(List.of(it), skumaMap, bigVi, cp, pi.forkliftYn).fits;
                if (canCut && ((bIsBulk && cp.boardBulkPltOnly) || over3d)) {
                    double bItKg  = boardKg(it, skumaMap);
                    double bItCbm = getItemCbm(it, skumaMap);
                    // 소수 연수(예: 13.2R = 4.4R×3)를 그대로 유지한다. 조각 합계는 항상 원본 수량과 같다.
                    List<Double> pltQtys = splitQtyByUnit(bQtyR, bPltPer);
                    int fullPlt = 0;
                    double remR = 0;
                    int seq = 1;
                    for (double q : pltQtys) {
                        boolean remnant = q < round3(bPltPer);
                        if (remnant) remR = q; else fullPlt++;
                        bulkExpanded.add(_mkBulkPltChunk(it, q, bQtyR, bItKg, bItCbm, seq++, remnant && bIsBulk));
                    }
                    if (bIsBulk) boardSplitNotes.add(String.format(
                        "[벌크PLT분할] %s %s %sR → 온전PLT %d개(각 %sR)%s (PLT당개수 %sR, 속분할 금지)",
                        str(it.get("SHPOKY")), bsk, qtyText(bQtyR), fullPlt, qtyText(bPltPer),
                        remR > 0 ? " + 자투리PLT 1개(" + qtyText(remR) + "R)" : "", qtyText(bPltPer)));
                } else {
                    bulkExpanded.add(it);
                }
            }
            boardItems = bulkExpanded;
        }
        // ────────────────────────────────────────────────────────────────────

        for (Map<String, Object> it : boardItems) {
            double itKg  = boardKg(it, skumaMap);
            double itCbm = getItemCbm(it, skumaMap);
            double itQty = round3(dbl(it.get("QTSHPO")));   // 소수 연수 유지

            // 이 아이템 1건이 단독으로 임계치를 넘는가? (중량 OR CBM, CBM 검증 토글 반영)
            boolean overKg  = capKgThreshold  > 0 && itKg  > capKgThreshold;
            boolean overCbm = cp.boardCbmCheck && capCbmThreshold > 0 && itCbm > capCbmThreshold;

            if (cp.allowSplit && itQty > 1 && (overKg || overCbm)) {
                // 임계치를 넘지 않는 최대 번들 수 산출(중량·CBM 각각의 상한 중 더 작은 쪽).
                double perQtyKg  = itQty > 0 ? itKg  / itQty : itKg;
                double perQtyCbm = itQty > 0 ? itCbm / itQty : itCbm;
                int qtyByKg  = perQtyKg  > 0 ? (int) Math.floor(capKgThreshold  / perQtyKg)  : (int) Math.ceil(itQty);
                int qtyByCbm = (cp.boardCbmCheck && perQtyCbm > 0 && capCbmThreshold > 0)
                               ? (int) Math.floor(capCbmThreshold / perQtyCbm) : (int) Math.ceil(itQty);
                int chunkQty = Math.max(1, Math.min(qtyByKg, qtyByCbm));

                if (chunkQty < itQty) {
                    List<Double> chunkQtys = splitQtyByUnit(itQty, chunkQty);
                    int idx = 1;
                    for (double cq : chunkQtys) {
                        double frac  = itQty > 0 ? cq / itQty : 1.0;
                        Map<String, Object> chunk = new HashMap<>(it);
                        chunk.put("QTSHPO",    cq);
                        chunk.put("KG_WEIGHT", round4(itKg  * frac));
                        chunk.put("BOARD_CBM", round4(itCbm * frac));
                        chunk.put("_SPLIT_FROM", it.get("SHPOIT"));
                        chunk.put("_SPLIT_IDX",  idx);
                        // ── SAP 납품분할 RFC(Z_TMS_DELIVERY_SPLIT) 적용용 표준 분할 메타 ──
                        chunk.put("IS_SPLIT",   1);
                        // ★[버그수정] SAP 납품분할 대상은 'SAP 납품문서번호(SVBELN)' — SHPOKY(출하문서) 아님.
                        //   it 에는 SVBELN/SHPOKY 가 별개로 존재 → SVBELN 사용(없으면 SHPOKY 폴백). (원지 경로와 동일)
                        chunk.put("SVBELN",     !str(it.get("SVBELN")).isEmpty()
                                                ? str(it.get("SVBELN")) : str(it.get("SHPOKY")));   // SAP 납품문서번호
                        chunk.put("SPOSNR",     str(it.get("SHPOIT")));   // 품목순번
                        chunk.put("SKUKEY",     str(it.get("SKUKEY")));
                        chunk.put("SPLIT_QTY",  cq);                       // 분할수량(번들/연)
                        chunk.put("ORG_SHPOKY", str(it.get("SHPOKY")));
                        chunk.put("ORG_SHPOIT", str(it.get("SHPOIT")));
                        boardItemsSplit.add(chunk);
                        idx++;
                    }
                    boardSplitNotes.add("[납품분할-판지] " + str(it.get("SHPOKY")) + "#" + str(it.get("SHPOIT"))
                        + " (" + qtyText(itQty) + " → " + chunkQty + "단위×" + chunkQtys.size() + "차)");
                    continue;
                }
            }
            boardItemsSplit.add(it);
        }
        boardItems = boardItemsSplit;
        // ────────────────────────────────────────────────────────────────────

        // [옵션 B-1 — 빈패킹 상한 납품처별 적용]
        //   혼적 그룹에서 판지 품목을 '납품처별로 정렬'해 같은 납품처끼리 인접시킨 뒤,
        //   빈패킹 분할 임계치(capKgThreshold)를 '현재 빈에 담긴 납품처' 기준으로 동적 산정한다.
        //   같은 납품처(예:470185=18톤) 품목끼리는 그 납품처 MAX_TON 까지 한 빈에 묶여,
        //   교집합(1.4톤)으로 조기 분할되던 문제를 해소. (단독 그룹/미혼적은 기존 순서·상한 그대로)
        if (isMixedGroup) {
            boardItems = new ArrayList<>(boardItems);
            boardItems.sort(Comparator.comparing(it -> str(it.get("DPTNKY"))));
        }
        List<BoardBin> vehListB = new ArrayList<>();
        List<Map<String, Object>> curB = new ArrayList<>();
        double curKg = 0, curH = 0, curCbm = 0;
        String curDk = null;   // 현재 빈이 단일 납품처면 그 키(혼적 상한 산정용)

        if (cp.packMode > 0) {
            final List<Map<String, Object>> vcF = validCars;
            java.util.function.Function<List<Map<String, Object>>, VehInfo> bigOf = l -> {
                List<Map<String, Object>> cs = binValidCars(isMixedGroup, l, vcF, carOrder, vehInfo, ptnrInfoMap);
                return cs.isEmpty() ? VehInfo.EMPTY : vehInfo.getOrDefault(str(cs.get(0).get("CARTYPE")), VehInfo.EMPTY);
            };
            java.util.function.Predicate<List<Map<String, Object>>> fits = l -> {
                VehInfo bv = bigOf.apply(l);
                double kg = 0, cbm = 0;
                for (Map<String, Object> i : l) { kg += boardKg(i, skumaMap); cbm += getItemCbm(i, skumaMap); }
                if (kg > bv.loadKg * cp.boardMaxTonRatio) return false;
                if (cp.boardCbmCheck && cbm > bv.lengthM * bv.widthM * bv.effectiveHeightM * cp.boardMaxCbmRatio) return false;
                return !cp.board3dCheck || verifyBoards3D(l, skumaMap, bv, cp, pi.forkliftYn).fits;
            };
            java.util.function.ToDoubleFunction<List<Map<String, Object>>> size = l -> cp.packMode == 2
                ? verifyBoards3D(l, skumaMap, bigOf.apply(l), cp, pi.forkliftYn).usedFloorRatio
                : l.stream().mapToDouble(i -> boardKg(i, skumaMap)).sum();
            for (List<Map<String, Object>> l : packByFit(boardItems,
                    u -> str(u.get("SHPOKY")) + "|" + str(u.get("SHPOIT")), size, fits)) {
                double kg = 0, h = 0, cbm = 0;
                for (Map<String, Object> i : l) {
                    kg += boardKg(i, skumaMap); cbm += getItemCbm(i, skumaMap);
                    h = Math.max(h, Math.min(calcBoardHeight(i, skumaMap), cp.maxBoardHeightM));
                }
                vehListB.add(new BoardBin(new ArrayList<>(l), kg, h, cbm, vehListB.isEmpty() ? "" : "적재한도 초과"));
            }
        }
        for (Map<String, Object> it : cp.packMode > 0 ? new ArrayList<Map<String, Object>>() : boardItems) {
            double qtyKg  = boardKg(it, skumaMap);
            double itemH  = Math.min(calcBoardHeight(it, skumaMap), cp.maxBoardHeightM);
            double itemCbm = getItemCbm(it, skumaMap);
            String itDk   = str(it.get("DPTNKY"));

            // [B-1] 현재 빈이 단일 납품처이고 새 품목도 같은 납품처면, 그 납품처 MAX_TON 으로 상한 확장.
            //   (혼적 그룹에서만. 빈이 비었으면 이 품목 납품처 기준. 납품처가 바뀌면 교집합 기본값.)
            double effCapKg = capKgThreshold;
            if (isMixedGroup) {
                String binDk = curB.isEmpty() ? itDk : (itDk.equals(curDk) ? itDk : null);
                if (binDk != null && !binDk.isEmpty()) {
                    double limKg = ptnrInfoMap.getOrDefault(binDk, PtnrInfo.EMPTY).maxLoadKg;
                    double binMax = carOrder.stream()   // 전역 차종 제약까지 지킨 차 중 납품처 한도 이내 최대 적재량
                        .mapToDouble(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg)
                        .filter(kg -> kg <= limKg).max().orElse(0) * cp.boardMaxTonRatio;
                    if (binMax > effCapKg) effCapKg = binMax;   // 납품처 단독 상한이 더 크면 확장
                }
            }

            boolean ko = !curB.isEmpty() && (curKg + qtyKg > effCapKg);
            boolean co = cp.boardCbmCheck && !curB.isEmpty() && itemCbm > 0 && capCbmThreshold > 0
                         && (curCbm + itemCbm > capCbmThreshold);
            if (ko || co) {
                vehListB.add(new BoardBin(new ArrayList<>(curB), curKg, curH, curCbm, ko ? "중량초과" : "CBM초과"));
                curB.clear(); curKg = 0; curH = 0; curCbm = 0; curDk = null;
            }
            curB.add(it); curKg += qtyKg;
            curH = Math.max(curH, itemH);
            curCbm += itemCbm;
            curDk = curB.size() == 1 ? itDk : (itDk.equals(curDk) ? curDk : null);  // 혼합되면 null
        }
        if (!curB.isEmpty()) vehListB.add(new BoardBin(new ArrayList<>(curB), curKg, curH, curCbm, ""));

        for (int vbIdx = 0; vbIdx < vehListB.size(); vbIdx++) {
            BoardBin vb = vehListB.get(vbIdx);
            double vehKg = vb.totalKg;
            // [옵션 B-1] 혼적 그룹에서 '이 빈이 단일 납품처' 이면 그 납품처 단독 validCars/MAX_TON 적용.
            //   (단독 그룹/혼합 빈/미설정은 기존 그룹 validCars·pi.maxLoadKg 그대로 → 무영향)
            List<Map<String, Object>> binCars = binValidCars(isMixedGroup, vb.items, validCars, carOrder, vehInfo, ptnrInfoMap);
            // BOARD 재질: BOARD_MIN_FILL_RATIO 하한 적용 (Flask material_type='BOARD' 동일)
            String vehCar = selectCar(vehKg, binCars, vehInfo, dptnky, objective, cp, routeCostMap, true);
            VehInfo vi    = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY);
            double cap    = vi.loadKg;
            double fill   = cap > 0 ? vehKg / cap * 100 : 0;
            double costVal = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                              .getOrDefault(vehCar, 0.0);

            double vehEffH   = vi.effectiveHeightM;
            double vehCbmCap = vi.lengthM * vi.widthM * vehEffH;
            double cbmFill   = vehCbmCap > 0 ? vb.totalCbm / vehCbmCap * 100 : 0;

            List<String> notesB = new ArrayList<>();
            notesB.add(String.format("[%s] %s 선정 (적재%.0fkg / 한도%.0fkg / 적재율%.1f%%%s%s)",
                objective, vehCar, vehKg, cap, fill,
                vb.totalCbm > 0 ? String.format(" / CBM%.2fm³/%.1fm³(%.0f%%)", vb.totalCbm, vehCbmCap, cbmFill) : "",
                costVal > 0 ? String.format(" / 운송비%,.0f원", costVal) : ""));

            // 첫 차량에 판지 사전분할 요약 노트 반영(분할이 발생한 경우)
            if (vbIdx == 0 && !boardSplitNotes.isEmpty()) notesB.addAll(boardSplitNotes);

            // 비정수 Ream 경고
            if (cp.boardBulkIntOnly) {
                for (Map<String, Object> it : vb.items) {
                    String bqw = boardQtyWarn(it, cp.boardInnerSplit);
                    if (bqw != null) notesB.add(bqw);
                }
            }
            if (vbIdx > 0 && !vb.splitReason.isEmpty())
                notesB.add("[분할선적-판지] " + vb.splitReason + "으로 인한 후속 차량 배차");
            if (isDynBlocked) notesB.add("[동적배차불가] DYNAMIC_YN=N → 고정노선 전용 오더");
            else if ("Y".equals(pi.dynamicYn)) notesB.add("[동적배차가능] DYNAMIC_YN=Y");
            if (isMixedLoad) {
                notesB.add("[혼적-Z축] 원지 하단(바닥) / 판지 상단 배치 강제");
                notesB.add("[혼적-Y축] LIFO: 나중 하차→안쪽 / 먼저 하차→문 쪽");
            }

            // ── 판지 3D 물리검증 (BOARD_3D_CHECK_YN=N 이면 스킵) ───────
            BoardPhysics3D bp3d;
            if (cp.board3dCheck) {
                bp3d = verifyBoards3D(vb.items, skumaMap, vi, cp, pi.forkliftYn);
            } else {
                bp3d = BoardPhysics3D.fail("[3D-판지검증] 비활성화(BOARD_3D_CHECK_YN=N) — 스킵");
                bp3d.fits = true;  // 검증 스킵 시 업그레이드 로직 미동작하도록 통과 처리
            }
            notesB.add(bp3d.summary);
            notesB.addAll(bp3d.shelfNotes);

            // 3D 검증 실패 → 더 큰 차량으로 업그레이드 시도
            if (cp.board3dCheck && !bp3d.fits && !bp3d.summary.contains("스킵")) {
                boolean upgraded3d = false;
                for (Map<String, Object> c : smallFirst(binCars)) {   // 맞는 차 중 가장 작은 차
                    String ct = str(c.get("CARTYPE"));
                    if (sortKey(ct, carOrder) >= sortKey(vehCar, carOrder)) continue;
                    if (vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg < vehKg) continue;   // 중량도 담아야 한다
                    VehInfo cvi = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
                    BoardPhysics3D bp3dUp = verifyBoards3D(vb.items, skumaMap, cvi, cp, pi.forkliftYn);
                    if (bp3dUp.fits) {
                        notesB.add(String.format("[3D-판지-업그레이드] %s→%s (3D 공간 부족 해소)", vehCar, ct));
                        vehCar = ct; vi = cvi; upgraded3d = true;
                        // 업그레이드 후 적재율/CBM 재계산
                        cap        = vi.loadKg;
                        fill       = cap > 0 ? vehKg / cap * 100 : 0;
                        vehEffH    = vi.effectiveHeightM;
                        vehCbmCap  = vi.lengthM * vi.widthM * vehEffH;
                        cbmFill    = vehCbmCap > 0 ? vb.totalCbm / vehCbmCap * 100 : 0;
                        costVal    = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                                                  .getOrDefault(ct, 0.0);
                        notesB.add(bp3dUp.summary);
                        bp3d = bp3dUp;
                        break;
                    }
                }
                if (!upgraded3d) notesB.add("[3D-판지-수동확인] 가용 차량 중 3D 배치 가능한 차량 없음 — 수동 배차 필요");
            }
            // ─────────────────────────────────────────────────────────

            // ── 판지 차량 다운사이즈(Right-Sizing) ──────────────────────
            //  파주지점 18톤/1,234kg(적재율 6%)처럼 "선정 차량이 실제 적재량에 비해
            //  과도하게 큰" 저적재 케이스 방지. MIN_FILL_RATIO 미설정(0%) 환경에서도
            //  동작하도록, 선정 차보다 작은 차 중
            //    ① 중량·CBM 한도를 모두 만족하고(cap >= 적재중량, cbmCap >= 적재부피)
            //    ② 3D 물리검증(활성 시)을 통과하며
            //    ③ 중량 적재율이 하한(MIN_FILL/BOARD_MIN_FILL) 이상인
            //  "가장 작은" 차량으로 교체한다. 하한이 0이면 담을 수 있는 최소 차량을 선택.
            {
                double minFillPct = cp.boardMinFill * 100.0;  // processBoardItems 는 항상 판지(BOARD)
                String dsCar = vehCar; VehInfo dsVi = vi;
                double dsFill = fill;
                for (Map<String, Object> c : binCars) {
                    String ct = str(c.get("CARTYPE"));
                    // 현재 선정 차보다 작은 차만 후보 (sortKey 클수록 작은 차)
                    if (sortKey(ct, carOrder) <= sortKey(dsCar, carOrder)) continue;
                    VehInfo cvi = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
                    double ccap = cvi.loadKg;
                    if (ccap <= 0 || ccap < vehKg) continue;                 // 중량 담기 가능?
                    double ccbmCap = cvi.lengthM * cvi.widthM * cvi.effectiveHeightM;
                    if (vb.totalCbm > 0 && ccbmCap > 0 && ccbmCap < vb.totalCbm) continue; // 부피 담기 가능?
                    double cFill = ccap > 0 ? vehKg / ccap * 100 : 0;
                    if (minFillPct > 0 && cFill < minFillPct) continue;      // 하한 미달 금지
                    if (cp.board3dCheck) {                                    // 3D 배치 가능?
                        BoardPhysics3D chk = verifyBoards3D(vb.items, skumaMap, cvi, cp, pi.forkliftYn);
                        if (!chk.fits) continue;
                    }
                    // 더 작은(=적재율 더 높은) 차량 채택
                    if (cFill > dsFill) { dsFill = cFill; dsCar = ct; dsVi = cvi; }
                }
                if (!dsCar.equals(vehCar)) {
                    notesB.add(String.format("[판지-적정화] %s→%s (적재율 %.1f%%→%.1f%%, 과대차량 다운사이즈)",
                            vehCar, dsCar, fill, dsFill));
                    vehCar = dsCar; vi = dsVi;
                    cap       = vi.loadKg;
                    fill      = cap > 0 ? vehKg / cap * 100 : 0;
                    vehEffH   = vi.effectiveHeightM;
                    vehCbmCap = vi.lengthM * vi.widthM * vehEffH;
                    cbmFill   = vehCbmCap > 0 ? vb.totalCbm / vehCbmCap * 100 : 0;
                    costVal   = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                                            .getOrDefault(vehCar, 0.0);
                }
                // MIN_FILL_RATIO 미설정 안내 (저적재 원인 진단용)
                if (minFillPct <= 0 && fill < 30.0) {
                    notesB.add(String.format(
                        "[적재율경고] 적재율 %.1f%% — MIN_FILL_RATIO(BOARD_MIN_FILL_RATIO) 미설정(0%%)으로 " +
                        "최소적재 하한이 적용되지 않았습니다. 저적재 방지를 원하면 제약조건을 설정하세요.", fill));
                }
            }
            // ─────────────────────────────────────────────────────────

            Map<String, Object> vrow = new LinkedHashMap<>();
            // [이슈1] 혼적/동적 그룹이면 dptnm 을 "이 차량(vb.items)에 실제 적재된 납품처" 기준으로 확정.
            String dptnmDisp = isMixedGroup ? mixedLabelOf(vb.items, dptnm.startsWith("동적(")) : dptnm;
            vrow.put("dptnky", dptnky); vrow.put("dptnm", dptnmDisp); vrow.put("rqshpd", rqshpd);
            vrow.put("cartype", vehCar);
            vrow.put("total_kg",   round2(vehKg));
            vrow.put("load_cap",   cap);
            vrow.put("spare_kg",   round2(cap - vehKg));
            vrow.put("fill_ratio", round2(fill));
            // [배차결과최소분할] 이 차량에 담긴 같은 납품문서 분할조각을 1건으로 병합(배차결과 기준).
            vb.items = mergeSplitChunksPerVehicle(vb.items);
            vrow.put("items",      vb.items);
            vrow.put("item_cnt",   vb.items.size());
            // [HL 자동설정PLT] PLT 개수 = 적재 품목들의 납품수량(PLT) 합계 (PS 스코프는 0 → 무영향)
            vrow.put("hl_autoplt_qty", hlAutoPltQtyOf(cp, vb.items));
            vrow.put("material_type", "BOARD");
            vrow.put("roll_count",    0);
            vrow.put("total_cbm",     round4(vb.totalCbm));
            vrow.put("cbm_cap",       round2(vehCbmCap));
            vrow.put("cbm_fill",      round2(cbmFill));
            vrow.put("route_cost",    costVal);
            vrow.put("objective",     objective);
            vrow.put("profile_id",    pid);
            vrow.put("profile_nm",    str(prof.get("PROFILE_NM")));
            vrow.put("notes",         notesB);
            vrow.put("physics3d_board_fits",        bp3d.fits);
            vrow.put("physics3d_board_floor_pct",   round2(bp3d.usedFloorRatio));
            vrow.put("physics3d_board_max_height",  round2(bp3d.maxHeightM));
            vrow.put("physics3d_board_vol_m3",      round4(bp3d.usedVolM3));
            vrow.put("is_mixed",      isMixedGroup);
            vrow.put("is_mixed_load", isMixedLoad);
            // [이슈1] 라벨을 그룹 후보 전체가 아닌 "이 차량(vb.items)에 실제 적재된 납품처" 기준으로 생성
            //  (이 메서드에는 isDynGroup 파라미터가 없어, 전달받은 dptnm 접두로 동적 여부 판정)
            vrow.put("mixed_dptnm",   isMixedGroup ? mixedLabelOf(vb.items, dptnm.startsWith("동적(")) : "");
            vrow.put("forklift_yn",   pi.forkliftYn);
            vrow.put("dynamic_yn",    pi.dynamicYn);
            vrow.put("deadline_time", pi.deadlineTime);
            vrow.put("max_ton_label", pi.maxTonLabel);
            allVehicles.add(vrow);
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  원지+판지 재질 혼적 후처리 (ALLOW_MATERIAL_MIX=Y)
    // ════════════════════════════════════════════════════════════════
    //  원지 차량(방금 배차된 rollVehStart..rollVehEnd)의 남은 여유 공간에
    //  판지를 실어 별도 판지 차량 발생을 줄인다.
    //  물리 모델: 판지는 원지 위에 쌓지 않고, 원지가 차지하지 않은 "바닥 길이(Y축)
    //  빈 구간"에 세로로 나란히 적재한다(엑셀 §4-1 원지하단/판지상단 취지 준수, 3D 충돌 회피).
    //  각 원지 차량에 대해 아래 3개 제약을 모두 만족하는 판지만 greedy 로 이동한다.
    //    ① 여유 중량   : spare_kg          >= 판지 중량
    //    ② 여유 바닥길이: (100-원지바닥점유%)/100 × 차량길이(m) >= 판지 바닥 점유 길이(m)
    //    ③ 높이        : 판지 적재높이     <= 차량 유효높이(effectiveHeightM)
    //  담지 못한 판지는 리스트로 반환 → 호출부에서 processBoardItems 로 별도 배차.
    private List<Map<String, Object>> fillBoardsIntoRollVehicles(
        List<Map<String, Object>> boardItems,
        List<Map<String, Object>> allVehicles,
        int rollVehStart, int rollVehEnd,
        Map<String, VehInfo> vehInfo,
        Map<String, SkuInfo> skumaMap,
        Map<String, PtnrInfo> ptnrInfoMap,
        ConstraintParams cp
    ) {
        // 큰 판지부터(무게 큰 순) 채워 넣어 여유공간 활용도 향상
        List<Map<String, Object>> remaining = new ArrayList<>(boardItems);
        remaining.sort((a, b) -> Double.compare(
            boardKg(b, skumaMap), boardKg(a, skumaMap)));

        for (int vi = rollVehStart; vi < rollVehEnd && !remaining.isEmpty(); vi++) {
            Map<String, Object> rv = allVehicles.get(vi);
            if (!"ROLL".equals(str(rv.get("material_type")))) continue;

            String cartype = str(rv.get("cartype"));
            VehInfo vInfo  = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
            if (vInfo.loadKg <= 0 || vInfo.lengthM <= 0 || vInfo.widthM <= 0) continue;

            // 현재 원지 차량의 여유 자원
            double spareKg     = dbl(rv.get("spare_kg"));
            double rollFloorPct = dbl(rv.get("physics3d_roll_floor_pct")); // 원지 바닥 점유율(%)
            double vehLenM     = vInfo.lengthM;
            double vehWidM     = vInfo.widthM;
            double vehEffH     = vInfo.effectiveHeightM > 0 ? vInfo.effectiveHeightM : vInfo.heightM;
            // 여유 바닥 길이(Y축, m). 원지 바닥 점유율이 비정상(0/미검증)이면 안전하게 여유 없음 처리 회피 위해
            // 점유율 0~100 범위로 clamp.
            double usedPct     = Math.max(0.0, Math.min(100.0, rollFloorPct));
            double spareFloorLenM = (100.0 - usedPct) / 100.0 * vehLenM;
            double vehFloorAreaSpare = spareFloorLenM * vehWidM;  // 여유 바닥 면적(m²)

            if (spareKg <= 0 || spareFloorLenM <= 0.01) continue;

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rvItems = (List<Map<String, Object>>) rv.get("items");
            @SuppressWarnings("unchecked")
            List<String> rvNotes = (List<String>) rv.get("notes");

            double usedKg = 0, usedFloorAreaM2 = 0;
            List<Map<String, Object>> moved = new ArrayList<>();

            Iterator<Map<String, Object>> it = remaining.iterator();
            while (it.hasNext()) {
                Map<String, Object> bi = it.next();
                double bKg = boardKg(bi, skumaMap);
                if (bKg <= 0) continue;
                // 판지 납품처의 진입한도(MAX_TON)를 넘는 차에는 싣지 않는다.
                double limKg = ptnrInfoMap.getOrDefault(str(bi.get("DPTNKY")), PtnrInfo.EMPTY).maxLoadKg;
                if (limKg > 0 && vInfo.loadKg > limKg) continue;

                // 판지 적재 높이/바닥 면적 산정
                double bH   = Math.min(calcBoardHeight(bi, skumaMap), cp.maxBoardHeightM);
                if (bH <= 0) bH = cp.maxBoardHeightM;
                double bCbm = getItemCbm(bi, skumaMap);
                // 바닥 점유 면적 = 부피 / 적재높이 (근사). 높이 0 방어.
                double bFloorArea = bH > 0 ? bCbm / bH : bCbm / Math.max(0.1, cp.maxBoardHeightM);

                // ① 여유 중량  ② 여유 바닥 면적  ③ 높이 제약
                //  MIX_3D_CHECK_YN=Y(기본): 바닥면적(Y축)·높이까지 3D 물리검증
                //  MIX_3D_CHECK_YN=N       : 3D 물리검증(바닥면적·높이) 스킵, 중량 제약만 적용
                boolean okKg   = (usedKg + bKg) <= spareKg;
                boolean okArea = !cp.mix3dCheck || (usedFloorAreaM2 + bFloorArea) <= vehFloorAreaSpare;
                boolean okH    = !cp.mix3dCheck || bH <= vehEffH + 0.001;

                if (okKg && cp.mix3dCheck && cp.board3dCheck) {
                    // 실제 판지 배치 길이로 확인(원지 점유 + 판지 점유 ≤ 적재함 길이)
                    List<Map<String, Object>> t = new ArrayList<>(moved);
                    t.add(bi);
                    BoardPhysics3D bp = verifyBoards3D(t, skumaMap, vInfo, cp, str(rv.get("forklift_yn")));
                    okArea = okH = bp.fits && usedPct / 100.0 * vehLenM + bp.usedLengthM <= vehLenM + 0.001;
                }

                if (okKg && okArea && okH) {
                    usedKg          += bKg;
                    usedFloorAreaM2 += bFloorArea;
                    moved.add(bi);
                    it.remove();
                }
            }

            if (!moved.isEmpty()) {
                // 원지 차량 vrow 갱신 (중량/여유/적재율/품목/재질 표시)
                rvItems.addAll(moved);
                double newKg   = dbl(rv.get("total_kg")) + usedKg;
                double cap     = dbl(rv.get("load_cap"));
                double newFill = cap > 0 ? newKg / cap * 100 : 0;
                rv.put("total_kg",    round2(newKg));
                rv.put("spare_kg",    round2(cap - newKg));
                rv.put("fill_ratio",  round2(newFill));
                rv.put("item_cnt",    rvItems.size());
                rv.put("material_type", "MIXED");        // 원지+판지 혼적 차량
                rv.put("material_mix_yn", "Y");
                rv.put("board_moved_cnt", moved.size());
                rv.put("board_moved_kg",  round2(usedKg));
                double floorUsePct = vehFloorAreaSpare > 0
                    ? usedFloorAreaM2 / vehFloorAreaSpare * 100 : 0;
                rvNotes.add(String.format(
                    "[재질혼적] 원지 차량 여유공간에 판지 %d건(%.0fkg) 혼적 적재 " +
                    "(여유중량 %.0fkg / 여유바닥길이 %.2fm 사용, 판지 바닥점유 %.0f%%)",
                    moved.size(), usedKg, spareKg, spareFloorLenM, floorUsePct));
                rvNotes.add("[재질혼적-배치] 판지는 원지 미점유 바닥구간(Y축)에 나란히 적재 — 원지 위 적재 금지");
                rvNotes.add(cp.mix3dCheck
                    ? "[재질혼적-3D검증] MIX_3D_CHECK_YN=Y — 바닥면적(Y축)·높이 3D 물리검증 적용"
                    : "[재질혼적-3D검증] MIX_3D_CHECK_YN=N — 3D 물리검증 스킵(중량 제약만 적용)");
            }
        }
        // ★[진단로그 — 혼적 빈패킹 잔여 판지] 원지 차량 여유공간에 담지 못하고 remaining 으로
        //   반환되는 판지 chunk 내역(SHPOKY/SHPOIT/원본SHPOIT/수량)을 찍는다. '별도 배차 대상'이
        //   이후 경로에서 누락되는지(미배차 잔량 원인) 추적용.
        if (!remaining.isEmpty()) {
            StringBuilder _sb = new StringBuilder();
            for (Map<String, Object> _r : remaining) {
                _sb.append(String.format("{%s/%s org=%s qty=%d split=%s} ",
                    str(_r.get("SHPOKY")), str(_r.get("SHPOIT")),
                    str(_r.get("ORG_SHPOIT")), (int) dbl(_r.get("QTSHPO")),
                    str(_r.get("IS_SPLIT"))));
            }
            if (!cp.quiet) log.info("[배차진단-혼적잔여] 원지차량 여유에 못담은 판지 {}건 → 별도배차 대상: {}",
                remaining.size(), _sb.toString().trim());
        }
        return remaining;  // 담지 못한 판지 (별도 배차 대상)
    }

    /**
     * 적재뷰(2D·3D) 배치 좌표. 3D 판정과 같은 함수로 놓으므로 판정을 통과한 차는 화면에도 모두 들어간다.
     *  순서: 원지 → 판지. GROUP_BY_PTNR_YN=Y 이면 납품처끼리 구분하고, LOAD_HEAVY_FRONT_YN=Y 이면 무거운 품목을 앞에 둔다.
     *  그대로 놓아 적재함을 넘으면 중량 순서 → 납품처 구분 순으로 양보해, 들어가는 배치 중 가장 덜 바꾼 것을 쓴다.
     *  바닥에 나란히 안 들어가면 원지 위 적재(unifiedFit 과 같은 조건)를 본다.
     *  @return {car_l, car_w, items:[{sku,key,qty}], blocks:[{i,t,x,y,z,w,l,h,n,...}], ...} (단위 mm, 적재할 품목이 없으면 null)
     */
    private Map<String, Object> loadPlan(List<Map<String, Object>> items, String cartype, String forkliftYn,
                                         Map<String, VehInfo> vehInfo, Map<String, SkuInfo> skumaMap,
                                         ConstraintParams cp, InchMaps inchMaps) {
        VehInfo vi = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
        double carW = vi.widthM * 1000.0, carL = vi.lengthM * 1000.0;
        if (carW <= 0 || carL <= 0 || items == null) return null;
        Map<Map<String, Object>, Integer> idx = new IdentityHashMap<>();
        for (int i = 0; i < items.size(); i++) idx.put(items.get(i), i);

        boolean byPtnr = cp.groupByPtnr && items.stream().map(it -> str(it.get("DPTNKY"))).distinct().count() > 1;
        List<Map<String, Object>> ordered = items;
        if (cp.loadHeavyFront) ordered = sortHeavyFrontWithinPtnr(items, skumaMap, cp);
        else if (byPtnr) {
            Map<String, List<Map<String, Object>>> g = new LinkedHashMap<>();
            for (Map<String, Object> it : items) g.computeIfAbsent(str(it.get("DPTNKY")), k -> new ArrayList<>()).add(it);
            ordered = g.values().stream().flatMap(List::stream).collect(Collectors.toList());
        }
        List<RollUnit> units = rollUnits(ordered.stream().filter(this::isRollItem).collect(Collectors.toList()),
                                         skumaMap, cp, inchMaps, cartype);
        List<BoardBlock> boards = boardBlocks(ordered.stream().filter(this::isBoardItem).collect(Collectors.toList()),
                                              skumaMap, cp).blocks;
        if (units.isEmpty() && boards.isEmpty()) return null;

        // ── 후보 배치 ──
        double rollCap = vi.effectiveHeightM * 1000.0;
        if (cp.rollMaxHeightM > 0) rollCap = Math.min(rollCap, cp.rollMaxHeightM * 1000.0);
        double gap = cp.rollTierGapM() * 1000.0, boardCap = boardCapMm(vi, cp, forkliftYn);
        int[][] rollModes  = byPtnr ? new int[][]{{0, 1, 0}, {1, 1, 1}, {0, 0, 3}, {1, 0, 4}, {2, 0, 5}}   // {mode, 납품처 구분, 양보 정도}
                                    : new int[][]{{0, 0, 0}, {1, 0, 1}, {2, 0, 2}};
        int[][] boardModes = byPtnr ? new int[][]{{0, 1, 0}, {1, 1, 1}, {0, 0, 3}, {1, 0, 5}}
                                    : new int[][]{{0, 0, 0}, {1, 0, 2}};
        List<BoardPlan> bps = new ArrayList<>();
        for (int[] m : boardModes) bps.add(planBoards(boards, carW, boardCap, cp, m[0] == 1, m[1] == 1, m[2]));
        double limit = carL * (1.0 + (boards.isEmpty() ? cp.rollDeadSpacePct : 0) / 100.0) + 1.5;
        double effH  = rollEffH(cartype, forkliftYn, vehInfo, cp) * 1000.0;
        if (cp.rollMaxHeightM > 0) effH = Math.min(effH, cp.rollMaxHeightM * 1000.0);

        RollPlan  rBest = null;
        BoardPlan bBest = null;
        boolean stacked = false, fits = false;
        int rLoose = 0;
        for (int pass = 0; pass < 2 && !fits; pass++) {      // 0=바닥에 나란히, 1=원지 위에 판지
            if (pass == 1 && (units.isEmpty() || boards.isEmpty() || cp.mixBoardBottomForce)) break;
            for (int t = cp.rollStackMinimize ? 1 : cp.maxStack; t <= cp.maxStack && !fits; t++) {
                int best = Integer.MAX_VALUE;
                for (int[] m : rollModes) {
                    RollPlan r = planRolls(units, carW, rollCap, gap, t, m[0], m[1] == 1);
                    for (BoardPlan b : bps) {
                        if (m[2] + b.loose >= best) continue;
                        boolean ok = !r.over && (pass == 0
                            ? r.lengthMm + b.lengthMm <= limit
                            : r.lengthMm <= limit && b.lengthMm <= r.lengthMm + 1.0
                              && r.heightMm() + cp.rollHeightMarginM * 1000.0 + b.heightMm <= effH + 1.0);
                        if (!ok) continue;
                        best = m[2] + b.loose;
                        rBest = r; bBest = b; rLoose = m[2]; fits = true; stacked = pass == 1;
                    }
                }
            }
        }
        if (!fits) {                                         // 못 싣는 차: 가장 촘촘한 배치에서 들어가는 것까지만 그린다
            int[] m = rollModes[rollModes.length - 1];
            rBest = planRolls(units, carW, rollCap, gap, cp.maxStack, m[0], false);
            bBest = bps.get(bps.size() - 1);
            rLoose = m[2];
        }

        // ── 좌표 출력 ──
        List<Map<String, Object>> out = new ArrayList<>();
        int missRolls = 0, missBoards = 0;
        double end = 0, topZ = stacked ? rBest.heightMm() : 0;
        for (RollColumn c : rBest.columns) {
            if (c.y + c.pitchMm > limit || c.pitchMm > carW + 0.5) { missRolls += c.rolls.size(); continue; }
            end = Math.max(end, c.y + c.pitchMm);
            double z = 0;
            for (int t = 0; t < c.rolls.size(); t++) {
                RollUnit u = c.rolls.get(t);
                double in = (c.pitchMm - u.footMm()) / 2;     // 넓은 롤 위의 좁은 롤은 가운데에 놓는다
                Map<String, Object> b = planBlock(idx.get(u.item()), "R", c.x + in, c.y + in, z, u.footMm(), u.footMm(), u.heightMm(), 1);
                b.put("tier", t + 1);
                b.put("tiers", c.rolls.size());
                if (c.zigzag) b.put("zz", 1);
                if (t > 0 && cp.rollTierPallet) b.put("pal", mm(gap));
                out.add(b);
                z += u.heightMm() + gap;
            }
        }
        double y0 = stacked ? 0 : end;
        for (BoardCell c : bBest.cells) {
            if (y0 + c.y + c.bl > limit || c.bw > carW + 0.5) { missBoards += c.stack.stream().mapToInt(BoardStack::n).sum(); continue; }
            int tier = 1;
            for (BoardStack st : c.stack) {
                Map<String, Object> b = planBlock(idx.get(st.blk().item), st.blk().isPlt ? "D" : "S",
                    c.x, y0 + c.y, topZ + st.z(), c.bw, c.bl, st.blk().hMm, st.n());
                if (c.merged) b.put("sok", c.stack.size());
                else { b.put("tier", tier); b.put("tiers", c.stack.stream().mapToInt(BoardStack::n).sum()); }
                tier += st.n();
                out.add(b);
            }
        }
        List<Map<String, Object>> its = new ArrayList<>();
        for (Map<String, Object> it : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sku", str(it.get("SKUKEY")));
            m.put("key", str(it.get("SHPOKY")) + "|" + str(it.get("SHPOIT")));
            m.put("qty", round4(dbl(it.get("QTSHPO"))));
            its.add(m);
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("car_l", mm(carL));
        plan.put("car_w", mm(carW));
        boolean heightOver = !units.isEmpty() && rBest.heightMm() > rollCap * (1.02 + cp.rollDeadSpacePct / 100.0)
            || bBest.heightMm > boardCap * (1.02 + cp.boardDeadSpacePct / 100.0);
        plan.put("fits", fits && !heightOver);
        plan.put("height_over", heightOver);
        plan.put("stacked", stacked);
        plan.put("tier_pallet_mm", cp.rollTierPallet && !units.isEmpty() ? mm(gap) : 0);
        // 적재함에 다 넣으려고 바꾼 설정: PTNR=납품처 구분, WEIGHT=중량 우선 순서
        int loose = Math.max(rLoose, bBest.loose);
        plan.put("relaxed", !fits ? "" : byPtnr && loose >= 3 ? "PTNR" : loose > 0 && cp.loadHeavyFront ? "WEIGHT" : "");
        plan.put("miss_rolls", missRolls);
        plan.put("miss_boards", missBoards);
        plan.put("items", its);
        plan.put("blocks", out);
        return plan;
    }

    private static double mm(double v) { return Math.round(v * 10.0) / 10.0; }

    /** n>1 이면 같은 것을 위로 n개 쌓았다는 뜻(h 는 1개 높이). t: R=원지, D=판지 단, S=판지 속 */
    private static Map<String, Object> planBlock(Integer i, String t, double x, double y, double z,
                                                 double w, double l, double h, int n) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("i", i); b.put("t", t);
        b.put("x", mm(x)); b.put("y", mm(y)); b.put("z", mm(z));
        b.put("w", mm(w)); b.put("l", mm(l)); b.put("h", Math.round(h * 1000.0) / 1000.0);
        if (n > 1) b.put("n", n);
        return b;
    }

    /** 판지 배치 후보. byPtnr 이면 납품처마다 새 줄에서 시작하고 속합짐도 같은 납품처끼리만 한다. */
    private BoardPlan planBoards(List<BoardBlock> blocks, double carWmm, double capMm, ConstraintParams cp,
                                 boolean longFirst, boolean byPtnr, int loose) {
        Map<String, List<BoardBlock>> grp = new LinkedHashMap<>();
        for (BoardBlock b : blocks) grp.computeIfAbsent(byPtnr ? b.ptnr : "", k -> new ArrayList<>()).add(b);
        BoardPlan p = new BoardPlan();
        p.loose = loose;
        for (List<BoardBlock> l : grp.values()) {
            List<BoardCell> cells = boardCells(mergeSok(l, cp), cp, capMm);
            double len = placeCells(cells, carWmm, longFirst);
            for (BoardCell c : cells) { c.y += p.lengthMm; p.heightMm = Math.max(p.heightMm, c.hMm); }
            p.lengthMm += len;
            p.cells.addAll(cells);
        }
        return p;
    }

    private static class BoardPlan {
        final List<BoardCell> cells = new ArrayList<>();
        double lengthMm, heightMm;
        int loose;
    }

    /** 원지+판지를 한 차에 실을 수 있는지 확인한 결과 */
    private static class UnifiedFit { boolean ok, stacked; double neededH, effH; String reason = ""; }

    /** 원지와 판지가 이 차에 함께 실리는가. 바닥에 나란히 놓는 것을 먼저 보고, 안 되면
     *  원지 위 적재(MIX_BOARD_BOTTOM_FORCE=N 일 때만)를 실제 판지 1단 높이로 확인한다. */
    private UnifiedFit unifiedFit(List<Map<String, Object>> rolls, List<Map<String, Object>> boards, String ct,
                                  Map<String, VehInfo> vehInfo, Map<String, SkuInfo> skumaMap, InchMaps inchMaps,
                                  ConstraintParams cp, String forkliftYn) {
        UnifiedFit u = new UnifiedFit();
        VehInfo vi = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
        u.effH = rollEffH(ct, forkliftYn, vehInfo, cp);
        if (cp.rollMaxHeightM > 0) u.effH = Math.min(u.effH, cp.rollMaxHeightM);
        double rollH = 0, boardH = 0, rollLen = 0, boardLen = 0;
        if (cp.roll3dCheck) {
            RollPhysics3D r = verifyRolls3D(rolls, skumaMap, vi, cp, inchMaps, ct);
            if (!r.fits && !r.summary.contains("스킵")) { u.reason = "원지 3D 적재불가(" + ct + ")"; return u; }
            rollH = r.stackHeightM + cp.rollHeightMarginM; rollLen = r.usedLengthM;
        } else {
            for (Map<String, Object> it : rolls) {
                double h = rollWidthMm(it, skumaMap, str(it.get("SKUKEY"))) / 1000.0;
                int t = cp.rollTiersWithin(u.effH, h);
                rollH = Math.max(rollH, h * t + cp.rollTierGapM() * (t - 1) + cp.rollHeightMarginM);
            }
        }
        if (cp.board3dCheck) {
            BoardPhysics3D b = verifyBoards3D(boards, skumaMap, vi, cp, forkliftYn);
            if (!b.fits && !b.summary.contains("스킵")) { u.reason = "판지 3D 적재불가(" + ct + ")"; return u; }
            boardH = b.maxHeightM; boardLen = b.usedLengthM;
        } else {
            for (Map<String, Object> it : boards) boardH = Math.max(boardH, Math.min(calcBoardHeight(it, skumaMap), cp.maxBoardHeightM));
        }
        if (!cp.mix3dCheck || rollLen + boardLen <= vi.lengthM + 0.001) {
            u.neededH = Math.max(rollH, boardH);
            u.ok = u.neededH <= u.effH * 1.02;
        }
        if (!u.ok && !cp.mixBoardBottomForce && rollH + boardH <= u.effH + 0.001 && boardLen <= rollLen + 0.001) {
            u.ok = true; u.stacked = true; u.neededH = rollH + boardH;
        }
        if (!u.ok) u.reason = String.format("바닥 길이 원지%.2fm+판지%.2fm > 적재함%.2fm, 위로 쌓으면 높이 %.2fm(가용 %.2fm) — %s",
            rollLen, boardLen, vi.lengthM, rollH + boardH, u.effH, ct);
        return u;
    }

    // ════════════════════════════════════════════════════════════════
    //  [B] 원지+판지 합산중량 통합 단일차량 배차 (MIX_UNIFIED_VEHICLE_YN=Y)
    //
    //  목적: 같은 그룹의 원지와 판지가 각각 저적재 차량 2대로 분리 배차되는 것을
    //        방지하고, 두 재질의 총중량을 합산하여 한 번에 실을 수 있는 더 큰 차량
    //        1대로 통합 배차하여 차량 수·비용을 줄인다.
    //
    //  판정 절차:
    //    1) 원지 총중량 + 판지 총중량 = 합산중량 산출
    //    2) 합산중량을 수용하는 차량을 selectCar(목적식 반영)로 선택
    //    3) 선택 차량의 적재한도 >= 합산중량 (중량 수용 검증)
    //    4) 높이 검증: 원지 다단 높이 + 판지 적재 높이 <= 차량 가용높이
    //         - MIX_BOARD_SINGLE_TIER_YN=Y 이면 판지는 1단(단일 높이)만 가산
    //    5) 모두 통과 시 통합 vehicle 1대 생성(material_type=MIXED) → true 반환
    //       하나라도 실패하면 false 반환(호출부가 기존 개별 배차로 폴백)
    // ════════════════════════════════════════════════════════════════
    private boolean tryUnifiedMixedDispatch(
        List<Map<String, Object>> rollItems,
        List<Map<String, Object>> boardItems,
        String dptnky, String dptnm, String rqshpd,
        List<Map<String, Object>> validCars,
        Map<String, VehInfo> vehInfo,
        List<Map<String, Object>> carOrder,
        InchMaps inchMaps,
        Map<String, SkuInfo> skumaMap,
        Map<String, Map<String, Double>> routeCostMap,
        Map<String, PtnrInfo> ptnrInfoMap,
        String objective, ConstraintParams cp,
        long pid, Map<String, Object> prof,
        boolean isMixedGroup, boolean isDynBlocked, PtnrInfo pi,
        List<Map<String, Object>> allVehicles
    ) {
        // 1) 합산중량 산출
        double rollKg  = rollItems.stream()
            .mapToDouble(it -> itemRollKg(it, skumaMap, cp.rollSingleKg)).sum();
        double boardKgSum = boardItems.stream()
            .mapToDouble(it -> boardKg(it, skumaMap)).sum();
        double unifiedKg = rollKg + boardKgSum;
        if (unifiedKg <= 0) return false;

        // 2) 합산중량 수용 차량 선택
        //  목적식 selectCar는 'cap>=needKg 중 적재율 최대'를 고르지만, 수용 차량이 없으면
        //  validCars.get(0)을 반환하는 특성이 있어 통합 가능 여부 판단이 모호해진다.
        //  → 여기서는 '합산중량을 수용하는 차량'이 validCars에 하나라도 있는지 명시적으로
        //    확인하고, 있으면 그 중 목적식 기준 차량을, 없으면 명확한 사유로 폴백한다.
        double maxCapAvail = 0.0; String maxCapCar = "";
        for (Map<String, Object> c : validCars) {
            double cc = vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg;
            if (cc > maxCapAvail) { maxCapAvail = cc; maxCapCar = str(c.get("CARTYPE")); }
        }
        // 수용 가능한 최대 차량조차 합산중량 미만이면 → 통합 불가(물리적으로 한 차에 못 실음)
        if (maxCapAvail < unifiedKg) {
            String reason = String.format(
                "[통합배차-불가] 원지%.0fkg+판지%.0fkg=합산%.0fkg 가 허용차량 최대한도 %.0fkg(%s)를 초과 "
                + "→ 한 차량 통합 불가, 재질별 분리 배차로 진행 (더 큰 차량 허용 또는 분할 필요)",
                rollKg, boardKgSum, unifiedKg, maxCapAvail, maxCapCar.isEmpty() ? "?" : maxCapCar);
            if (!cp.quiet) log.info("[AutoDispatch]{}", reason);
            // 폴백 사유를 결과에 노출하기 위해 플래그/메시지 보관(호출부에서 원지 차량 노트에 부착)
            _lastUnifiedFallbackReason = reason;
            return false;
        }
        // 합산중량 수용 차량 선택(목적식 반영). 단, 반환 차량이 합산중량 미만이면
        // 수용 가능한 '가장 작은' 차량으로 승급 선택(통합을 최대한 성사).
        String vehCar = selectCar(unifiedKg, validCars, vehInfo, dptnky, objective, cp, routeCostMap);
        VehInfo vi = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY);
        double cap = vi.loadKg;
        if (cap < unifiedKg) {
            // selectCar가 수용 불가 차량을 돌려준 경우: 합산중량 이상 중 가장 작은 차량으로 재선정
            String smallestFit = ""; double smallestFitCap = Double.MAX_VALUE;
            for (Map<String, Object> c : validCars) {
                String ct = str(c.get("CARTYPE"));
                double cc = vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg;
                if (cc >= unifiedKg && cc < smallestFitCap) { smallestFitCap = cc; smallestFit = ct; }
            }
            if (!smallestFit.isEmpty()) { vehCar = smallestFit; cap = smallestFitCap; vi = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY); }
        }
        if (cap <= 0 || cap < unifiedKg) {
            String reason = String.format(
                "[통합배차-불가] 합산%.0fkg 수용 차량 선정 실패(선정=%s/%.0fkg) → 재질별 분리 배차",
                unifiedKg, vehCar, cap);
            if (!cp.quiet) log.info("[AutoDispatch]{}", reason);
            _lastUnifiedFallbackReason = reason;
            return false;
        }

        // 4) 3D 검증: 고른 차에 안 실리면, 합산중량을 담는 더 큰 허용 차량을 작은 것부터 확인한다.
        UnifiedFit uf = unifiedFit(rollItems, boardItems, vehCar, vehInfo, skumaMap, inchMaps, cp, pi.forkliftYn);
        for (Map<String, Object> c : smallFirst(validCars)) {
            if (uf.ok) break;
            String ct = str(c.get("CARTYPE"));
            VehInfo cv = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
            if (cv.loadKg < unifiedKg || sortKey(ct, carOrder) >= sortKey(vehCar, carOrder)) continue;
            UnifiedFit f = unifiedFit(rollItems, boardItems, ct, vehInfo, skumaMap, inchMaps, cp, pi.forkliftYn);
            if (f.ok) { uf = f; vehCar = ct; vi = cv; cap = cv.loadKg; }
        }
        double neededH = uf.neededH, effH = uf.effH;
        if (!uf.ok) {
            String reason = "[통합배차-불가] " + uf.reason + " → 한 차량 통합 불가, 재질별 분리 배차";
            if (!cp.quiet) log.info("[AutoDispatch]{}", reason);
            _lastUnifiedFallbackReason = reason;
            return false;
        }

        // 5) 통합 vehicle 생성
        List<Map<String, Object>> mergedItems = new ArrayList<>();
        // KG_WEIGHT 미설정 원지 보정
        for (Map<String, Object> it : rollItems) {
            Map<String, Object> itc = new HashMap<>(it);
            if (dbl(itc.get("KG_WEIGHT")) <= 0)
                itc.put("KG_WEIGHT", itemRollKg(it, skumaMap, cp.rollSingleKg));
            mergedItems.add(itc);
        }
        mergedItems.addAll(boardItems);

        int totalRc = rollItems.stream()
            .filter(it -> isRoll(str(it.get("SKUKEY"))))
            .mapToInt(it -> itemRollCount(it, skumaMap, cp.rollSingleKg)).sum();
        double fill   = cap > 0 ? unifiedKg / cap * 100 : 0;
        double costVal = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                         .getOrDefault(vehCar, 0.0);

        List<String> notes = new ArrayList<>();
        if (isDynBlocked) notes.add("[동적배차불가] DYNAMIC_YN=N → 고정노선 전용 오더");
        else if ("Y".equals(pi.dynamicYn)) notes.add("[동적배차가능] DYNAMIC_YN=Y");
        notes.add(String.format(
            "[통합배차] 원지 %.0fkg + 판지 %.0fkg = 합산 %.0fkg → %s 1대 통합 "
            + "(한도%.0fkg / 적재율%.1f%%%s) — 재질별 분리 배차 대비 차량 수 절감",
            rollKg, boardKgSum, unifiedKg, vehCar, cap, fill,
            costVal > 0 ? String.format(" / 운송비%,.0f원", costVal) : ""));
        // 혼적 Z축 배치 노트
        if (!uf.stacked) {
            notes.add("[혼적-Z축] 원지와 판지를 바닥에 나란히 배치(Y축 분리)");
        } else if (cp.mixBoardBottomForce) {
            notes.add("[혼적-Z축] 판지 하단 고정강제 — 원지·판지 모두 바닥 배치(Y축 분리), 상하 적층 안함");
        } else {
            notes.add("[혼적-Z축] 원지 하단(바닥) / 판지 상단 배치 (파손 방지)");
        }
        notes.add(cp.mixBoardSingleTier
            ? "[혼적-판지단수] 판지 1단 적재만 허용(MIX_BOARD_SINGLE_TIER_YN=Y)"
            : "[혼적-판지단수] 판지 다단 적재 허용");
        notes.add("[혼적-Y축] LIFO: 나중 하차→안쪽 / 먼저 하차→문 쪽 배치");
        notes.add(String.format("[통합배차-높이] 필요 %.2fm / 차량가용 %.2fm — OK", neededH, effH));

        Map<String, Object> vrow = new LinkedHashMap<>();
        // [이슈1] 혼적/동적 그룹이면 dptnm 을 "이 차량(mergedItems)에 실제 적재된 납품처" 기준으로 확정.
        String dptnmDisp = isMixedGroup ? mixedLabelOf(mergedItems, dptnm.startsWith("동적(")) : dptnm;
        vrow.put("dptnky",        dptnky);   vrow.put("dptnm",    dptnmDisp);
        vrow.put("rqshpd",        rqshpd);   vrow.put("cartype",  vehCar);
        vrow.put("total_kg",      round2(unifiedKg));
        vrow.put("load_cap",      cap);
        vrow.put("spare_kg",      round2(cap - unifiedKg));
        vrow.put("fill_ratio",    round2(fill));
        // [배차결과최소분할] 이 차량에 담긴 같은 납품문서 분할조각을 1건으로 병합(배차결과 기준).
        mergedItems = mergeSplitChunksPerVehicle(mergedItems);
        vrow.put("items",         mergedItems);
        vrow.put("item_cnt",      mergedItems.size());
        // [HL 자동설정PLT] PLT 개수 = 적재 품목들의 납품수량(PLT) 합계 (PS 스코프는 0 → 무영향)
        vrow.put("hl_autoplt_qty", hlAutoPltQtyOf(cp, mergedItems));
        vrow.put("material_type", "MIXED");          // 원지+판지 통합 혼적 차량
        vrow.put("material_mix_yn", "Y");
        vrow.put("load_stacked_yn", uf.stacked ? "Y" : "N"); // 원지 위에 판지를 올려야 실리는 차
        vrow.put("unified_dispatch_yn", "Y");         // 통합배차로 생성됨 표식
        vrow.put("roll_count",    totalRc);
        vrow.put("board_moved_cnt", boardItems.size());
        vrow.put("board_moved_kg",  round2(boardKgSum));
        vrow.put("route_cost",    costVal);
        vrow.put("objective",     objective);
        vrow.put("profile_id",    pid);
        vrow.put("profile_nm",    str(prof.get("PROFILE_NM")));
        vrow.put("notes",         notes);
        vrow.put("is_mixed",      isMixedGroup);
        vrow.put("is_mixed_load", true);
        // [이슈1] 라벨을 그룹 후보 전체가 아닌 "이 차량(mergedItems)에 실제 적재된 납품처" 기준으로 생성
        //  (통합배차 메서드에는 isDynGroup 파라미터가 없어, 전달받은 dptnm 접두로 동적 여부 판정)
        vrow.put("mixed_dptnm",   isMixedGroup ? mixedLabelOf(mergedItems, dptnm.startsWith("동적(")) : "");
        vrow.put("forklift_yn",   pi.forkliftYn);
        vrow.put("dynamic_yn",    pi.dynamicYn);
        vrow.put("deadline_time", pi.deadlineTime);
        vrow.put("max_ton_label", pi.maxTonLabel);
        allVehicles.add(vrow);

        if (!cp.quiet) log.info("[AutoDispatch][통합배차] 성공: {} 1대 (합산 {}kg, 적재율 {}%)",
                 vehCar, round2(unifiedKg), round2(fill));
        return true;
    }

    // ════════════════════════════════════════════════════════════════
    //  기타 품목 배차
    // ════════════════════════════════════════════════════════════════

    private void processOtherItems(
        List<Map<String, Object>> otherItems,
        String dptnky, String dptnm, String rqshpd,
        List<Map<String, Object>> validCars,
        Map<String, VehInfo> vehInfo,
        Map<String, Map<String, Double>> routeCostMap,
        String objective, ConstraintParams cp,
        long pid, Map<String, Object> prof,
        boolean isDynBlocked, PtnrInfo pi,
        List<Map<String, Object>> allVehicles
    ) {
        double totalKg = otherItems.stream().mapToDouble(it -> {
            double gw = dbl(it.get("KG_WEIGHT"));
            if (gw <= 0) gw = dbl(it.get("GRSWGT"));
            if (gw <= 0) gw = dbl(it.get("QTSHPO"));
            return gw;
        }).sum();

        String vehCar  = selectCar(totalKg, validCars, vehInfo, dptnky, objective, cp, routeCostMap);
        double cap     = vehInfo.getOrDefault(vehCar, VehInfo.EMPTY).loadKg;
        double fill    = cap > 0 ? totalKg / cap * 100 : 0;
        double costVal = routeCostMap.getOrDefault(dptnky, Collections.emptyMap())
                          .getOrDefault(vehCar, 0.0);

        List<String> notesO = new ArrayList<>();
        notesO.add(String.format("[%s] %s 선정 (기타품목 %d건 / 적재%.0fkg / 한도%.0fkg / 적재율%.1f%%%s)",
            objective, vehCar, otherItems.size(), totalKg, cap, fill,
            costVal > 0 ? String.format(" / 운송비%,.0f원", costVal) : ""));
        if (isDynBlocked) notesO.add("[동적배차불가] DYNAMIC_YN=N → 고정노선 전용 오더");

        Map<String, Object> vrow = new LinkedHashMap<>();
        // [이슈1] 혼적/동적 그룹이면 dptnm 을 "이 차량(otherItems)에 실제 적재된 납품처" 기준으로 확정.
        //  (이 메서드에는 isMixedGroup 파라미터가 없어, 전달받은 dptnm 의 접두로 혼적/동적 여부 판정.
        //   혼적 그룹이면 호출부에서 dptnm 이 "동적("/"혼적(" 접두로 전달됨)
        boolean otherIsMixed = dptnm.startsWith("동적(") || dptnm.startsWith("혼적(");
        String dptnmDisp = otherIsMixed ? mixedLabelOf(otherItems, dptnm.startsWith("동적(")) : dptnm;
        vrow.put("dptnky", dptnky); vrow.put("dptnm", dptnmDisp); vrow.put("rqshpd", rqshpd);
        vrow.put("cartype", vehCar);
        vrow.put("total_kg",      round2(totalKg));
        vrow.put("load_cap",      cap);
        vrow.put("spare_kg",      round2(cap - totalKg));
        vrow.put("fill_ratio",    round2(fill));
        // [배차결과최소분할] 이 차량에 담긴 같은 납품문서 분할조각을 1건으로 병합(배차결과 기준).
        otherItems = mergeSplitChunksPerVehicle(otherItems);
        vrow.put("items",         otherItems);
        vrow.put("item_cnt",      otherItems.size());
        // [HL 자동설정PLT] PLT 개수 = 적재 품목들의 납품수량(PLT) 합계 (PS 스코프는 0 → 무영향)
        vrow.put("hl_autoplt_qty", hlAutoPltQtyOf(cp, otherItems));
        vrow.put("material_type", "OTHER");
        vrow.put("roll_count",    0);
        vrow.put("total_cbm",     0.0);
        vrow.put("cbm_cap",       0.0);
        vrow.put("cbm_fill",      0.0);
        vrow.put("route_cost",    costVal);
        vrow.put("objective",     objective);
        vrow.put("profile_id",    pid);
        vrow.put("profile_nm",    str(prof.get("PROFILE_NM")));
        vrow.put("notes",         notesO);
        vrow.put("is_mixed",      false);
        vrow.put("is_mixed_load", false);
        vrow.put("mixed_dptnm",   "");
        vrow.put("forklift_yn",   pi.forkliftYn);
        vrow.put("dynamic_yn",    pi.dynamicYn);
        vrow.put("deadline_time", pi.deadlineTime);
        vrow.put("max_ton_label", pi.maxTonLabel);
        allVehicles.add(vrow);
    }

    // ════════════════════════════════════════════════════════════════
    //  목적식별 차량 선정 함수
    // ════════════════════════════════════════════════════════════════

    private String selectCar(double needKg,
                              List<Map<String, Object>> validCars,
                              Map<String, VehInfo> vehInfo,
                              String dptnky, String objective,
                              ConstraintParams cp,
                              Map<String, Map<String, Double>> routeCostMap) {
        return selectCar(needKg, validCars, vehInfo, dptnky, objective, cp, routeCostMap, false);
    }

    /** materialType='BOARD' 이면 BOARD_MIN_FILL_RATIO 하한이 적용됩니다 (Flask _select_car 완전 호환) */
    private String selectCar(double needKg,
                              List<Map<String, Object>> validCars,
                              Map<String, VehInfo> vehInfo,
                              String dptnky, String objective,
                              ConstraintParams cp,
                              Map<String, Map<String, Double>> routeCostMap,
                              boolean isBoard) {
        if ("MAX_FILL".equals(objective))  return selectCarMaxFill(needKg, validCars, vehInfo, cp);
        if ("MIN_COST".equals(objective))  return selectCarMinCost(needKg, validCars, vehInfo, dptnky, cp, routeCostMap, isBoard);
        return selectCarMinVehicles(needKg, validCars, vehInfo, cp, isBoard);
    }

    /** MIN_VEHICLES: 적재율 최대 (First-Fit Decreasing 기반) */
    private String selectCarMinVehicles(double needKg,
                                         List<Map<String, Object>> validCars,
                                         Map<String, VehInfo> vehInfo,
                                         ConstraintParams cp, boolean isBoard) {
        double minFill = isBoard ? cp.boardMinFill : cp.minFill;
        String best = null; double bestRatio = -1;
        String fallback = null; double fallbackRatio = -1;
        for (Map<String, Object> c : validCars) {
            String ct = str(c.get("CARTYPE"));
            double cap = vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg;
            if (cap <= 0) continue;
            double r = needKg / cap;
            if (cap >= needKg) {
                if (minFill > 0 && r < minFill) {
                    if (r > fallbackRatio) { fallbackRatio = r; fallback = ct; }
                    continue;
                }
                if (r > bestRatio) { bestRatio = r; best = ct; }
            }
        }
        if (best != null) return best;
        if (fallback != null) return fallback;
        return validCars.isEmpty() ? "판별불가" : str(validCars.get(0).get("CARTYPE"));
    }

    /** MAX_FILL: 적재율 최대화 (Best-Fit, MIN_FILL 하한 준수) */
    private String selectCarMaxFill(double needKg,
                                    List<Map<String, Object>> validCars,
                                    Map<String, VehInfo> vehInfo,
                                    ConstraintParams cp) {
        String best = null; double bestRatio = -1;
        for (Map<String, Object> c : validCars) {
            String ct = str(c.get("CARTYPE"));
            double cap = vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg;
            if (cap <= 0) continue;
            double ratio = needKg / cap;
            if (ratio > cp.maxFill) continue;  // 초과 금지
            if (ratio < cp.minFill) continue;  // 하한 미달 금지
            if (cap >= needKg && ratio > bestRatio) { bestRatio = ratio; best = ct; }
        }
        if (best != null) return best;
        return selectCarMinVehicles(needKg, validCars, vehInfo, cp, false);
    }

    /** MIN_COST: TMS_ROUTE_COST 기반 최저비용 */
    private String selectCarMinCost(double needKg,
                                     List<Map<String, Object>> validCars,
                                     Map<String, VehInfo> vehInfo,
                                     String dptnky, ConstraintParams cp,
                                     Map<String, Map<String, Double>> routeCostMap,
                                     boolean isBoard) {
        Map<String, Double> costs = routeCostMap.getOrDefault(dptnky, Collections.emptyMap());
        String bestCar = null; double bestCost = Double.MAX_VALUE;
        // 중량을 담는 차가 있으면 그중에서만 고른다. 한도를 넘는 차는 담을 차가 하나도 없을 때만 가산 요금으로 비교한다.
        boolean anyHolds = validCars.stream()
            .anyMatch(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg >= needKg);
        for (Map<String, Object> c : validCars) {
            String ct  = str(c.get("CARTYPE"));
            double cap = vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg;
            if (cap <= 0 || (anyHolds && cap < needKg)) continue;
            double baseCost = costs.getOrDefault(ct, 0.0);
            if (baseCost <= 0) baseCost = cap / 1000.0 * 100_000.0;  // fallback 추정
            double actualCost;
            if (cap < needKg) {
                actualCost = baseCost * cp.penalty;
            } else {
                double wasteRatio = (cap - needKg) / cap;
                actualCost = baseCost * (1.0 + wasteRatio * 0.1);
            }
            if (actualCost < bestCost) { bestCost = actualCost; bestCar = ct; }
        }
        if (bestCar != null) return bestCar;
        return selectCarMinVehicles(needKg, validCars, vehInfo, cp, isBoard);
    }

    // ════════════════════════════════════════════════════════════════
    //  DB 조회 헬퍼
    // ════════════════════════════════════════════════════════════════

    /** TMS_DS_DISPATCH_PROFILE 로드 — Oracle: FETCH FIRST N ROWS ONLY */
    // (하위호환) scope 미지정 → PS
    private Map<String, Object> loadProfile(Integer profileId) { return loadProfile(profileId, "PS"); }

    private Map<String, Object> loadProfile(Integer profileId, String scope) {
        String sc = "HL".equalsIgnoreCase(scope) ? "HL" : "PS";
        List<Map<String, Object>> rows;
        if (profileId != null) {
            // 명시 ID 로드(프론트가 active 조회로 얻은 스코프별 프로파일 ID를 그대로 전달).
            rows = tmsJdbc.queryForList("SELECT * FROM KNRAWMS.TMS_DS_DISPATCH_PROFILE WHERE PROFILE_ID=?", profileId);
        } else {
            // 폴백: 해당 스코프의 첫 활성 프로파일(COALESCE(SCOPE,'PS') 로 기존 데이터 PS 귀속).
            rows = tmsJdbc.queryForList(
                "SELECT * FROM KNRAWMS.TMS_DS_DISPATCH_PROFILE WHERE ACTIVE_YN='Y' AND COALESCE(SCOPE,'PS')=? " +
                "ORDER BY PROFILE_ID FETCH FIRST 1 ROWS ONLY", sc);
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 출고 아이템 조회 — Oracle KNRAWMS: TMS_SHPDH, TMS_SHPDI, BZPTN */
    private List<Map<String, Object>> fetchItemsByDate(String yyyymmdd, String ptnrkyFilter) {
        StringBuilder sql = new StringBuilder(
            "SELECT h.SHPOKY, h.DPTNKY, b.NAME01 AS DPTNM, h.RQSHPD, " +
            "       i.SHPOIT, i.SKUKEY, i.QTSHPO, i.DESC01 AS SKUNM, " +
            "       i.GRSWGT, i.WGTUNT, i.UOMKEY, i.LENGTH, i.WIDTHW AS WIDTH_MM, i.HEIGHT, " +
            // [HL 전용] 납품수량(PLT) — 출고예정정보와 동일 산식(생활 SKUG05='20'만 QTYORG 기준 PAL 환산).
            //   그 외(PS 판지'10' 등)는 0 → 기존 PS 자동배차 데이터/계산 무영향.
            "       CASE WHEN TRIM(COALESCE(i.SKUG05,''))='20' " +
            "            THEN NVL(TRIM(KNRAWMS.SZF_GET_CONVERT_QTY(h.WAREKY, i.SKUKEY, i.QTYORG, i.UOMKEY, 'PAL')), 0) " +
            "            ELSE 0 END AS ORD_PLTQTY " +
            "FROM KNRAWMS.TMS_SHPDH h JOIN KNRAWMS.TMS_SHPDI i ON h.SHPOKY=i.SHPOKY " +
            "LEFT JOIN KNRAWMS.BZPTN b ON h.DPTNKY=b.PTNRKY AND b.PTNRTY='CT' " +
            "WHERE h.RQSHPD=?"
        );
        List<Object> args = new ArrayList<>();
        args.add(yyyymmdd);
        if (!ptnrkyFilter.isEmpty()) { sql.append(" AND h.DPTNKY=?"); args.add(ptnrkyFilter); }
        return wmsJdbc.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 차량 순서 로드 — TMS_DS_VEHICLE: Oracle KNRAWMS / CMCDV: Oracle KNRAWMS (2-step, Cross-Schema)
     * Step 1: TMS_DS_VEHICLE, Step 2: KNRAWMS.CMCDV (2-step)
     */
    // 스코프 대응 차량 제품군 공통코드 (PS=TMS_CARCLASS10 / HL=TMS_CARCLASS20)
    private static String carclassKey(String scope) {
        return "HL".equalsIgnoreCase(scope) ? "TMS_CARCLASS20" : "TMS_CARCLASS10";
    }

    // (하위호환) scope 미지정 → PS
    private List<Map<String, Object>> loadCarOrder() { return loadCarOrder("PS"); }

    private List<Map<String, Object>> loadCarOrder(String scope) {
        // Step 1: Oracle KNRAWMS TMS_DS_VEHICLE
        List<Map<String, Object>> all = tmsJdbc.queryForList(
            "SELECT v.CARTYPE, v.LOAD_TON, v.SORT_SEQ, v.CARCLASS_CD FROM KNRAWMS.TMS_DS_VEHICLE v ORDER BY v.SORT_SEQ DESC"
        );
        // Step 2: Oracle KNRAWMS.CMCDV — USE_YN 필터(스코프별 제품군)
        List<Map<String, Object>> ccRows = wmsJdbc.queryForList(
            "SELECT CMCDVL, USARG1 FROM KNRAWMS.CMCDV WHERE CMCDKY=?", carclassKey(scope)
        );
        Map<String, String> useYnMap = new HashMap<>();
        for (Map<String, Object> r : ccRows) useYnMap.put(str(r.get("CMCDVL")), str(r.get("USARG1")));
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> v : all) {
            String cc = str(v.get("CARCLASS_CD"));
            String useYn = useYnMap.getOrDefault(cc, "Y");
            if ("Y".equalsIgnoreCase(useYn) || useYn.isEmpty()) result.add(v);
        }
        return result;
    }

    /** 차량 상세 정보 로드 — TMS_DS_VEHICLE: Oracle KNRAWMS / CMCDV USE_YN 필터: Oracle KNRAWMS → 2-step */
    // (하위호환) scope 미지정 → PS
    private Map<String, VehInfo> loadVehInfo() { return loadVehInfo("PS"); }

    private Map<String, VehInfo> loadVehInfo(String scope) {
        List<Map<String, Object>> rows = tmsJdbc.queryForList(
            "SELECT v.CARTYPE, v.LENGTH_M, v.WIDTH_M, v.HEIGHT_M, v.LOAD_TON, " +
            "       v.PALLET_HEIGHT_M, v.CARCLASS_CD FROM KNRAWMS.TMS_DS_VEHICLE v"
        );
        // CMCDV USE_YN 필터 (Oracle, 스코프별 제품군)
        List<Map<String, Object>> ccRows = wmsJdbc.queryForList(
            "SELECT CMCDVL, USARG1 FROM KNRAWMS.CMCDV WHERE CMCDKY=?", carclassKey(scope)
        );
        Map<String, String> useYnMap = new HashMap<>();
        for (Map<String, Object> r : ccRows) useYnMap.put(str(r.get("CMCDVL")), str(r.get("USARG1")));
        Map<String, VehInfo> result = new HashMap<>();
        for (Map<String, Object> r : rows) {
            String cc = str(r.get("CARCLASS_CD"));
            String useYn = useYnMap.getOrDefault(cc, "Y");
            if (!"Y".equalsIgnoreCase(useYn) && !useYn.isEmpty()) continue;
            VehInfo vi = new VehInfo();
            vi.heightM          = dbl(r.get("HEIGHT_M"));
            vi.palletHeightM    = dbl(r.get("PALLET_HEIGHT_M"));
            vi.effectiveHeightM = Math.max(0, vi.heightM - vi.palletHeightM);
            vi.widthM           = parseVehicleWidth(str(r.get("WIDTH_M")));
            vi.lengthM          = dbl(r.get("LENGTH_M"));
            vi.loadKg           = dbl(r.get("LOAD_TON")) * 1000.0;
            vi.classCode        = str(r.get("CARCLASS_CD"));
            result.put(str(r.get("CARTYPE")), vi);
        }
        return result;
    }

    /** 차종별 1단 등록수량(인치·평량별). 차량유형관리 화면이 보여 주는 TMS_DS_VEHICLE 값을 쓰고,
     *  비어 있는 칸만 TMS_DS_INCH12 / TMS_DS_INCH3 값으로 채운다. */
    private InchMaps loadInchMaps() {
        InchMaps m = new InchMaps();
        for (Map<String, Object> r : tmsJdbc.queryForList("SELECT CARTYPE,GRM_COND,MAX_COUNT FROM KNRAWMS.TMS_DS_INCH12"))
            putInch(m.inch12, r.get("CARTYPE"), str(r.get("GRM_COND")), r.get("MAX_COUNT"));
        for (Map<String, Object> r : tmsJdbc.queryForList("SELECT CARTYPE,GRM_COND,MAX_COUNT FROM KNRAWMS.TMS_DS_INCH3"))
            putInch(m.inch3, r.get("CARTYPE"), str(r.get("GRM_COND")), r.get("MAX_COUNT"));
        for (Map<String, Object> r : tmsJdbc.queryForList(
                "SELECT CARTYPE,INCH12_LT300,INCH12_GE300,INCH3_LT300,INCH3_GE300 FROM KNRAWMS.TMS_DS_VEHICLE")) {
            for (String g : new String[]{ "LT300", "GE300" }) {
                putInch(m.inch12, r.get("CARTYPE"), g, r.get("INCH12_" + g));
                putInch(m.inch3,  r.get("CARTYPE"), g, r.get("INCH3_" + g));
            }
        }
        return m;
    }

    private static void putInch(Map<String, Map<String, Integer>> m, Object cartype, String grm, Object cnt) {
        if (cnt != null) m.computeIfAbsent(str(cartype), k -> new HashMap<>()).put(grm, (int) dbl(cnt));
    }

    /** 차종별 1단 적재 가능 롤 수(rollKey 별)를 정한다. 원지 3D 검증을 쓰면 적재함 길이·폭과 롤 너비로 실제 놓이는 수를 쓰므로
     *  등록수량보다 더 실리면 더 싣고, 덜 실리면 덜 싣는다. 3D 검증을 끄거나 차량 치수가 없으면 등록수량을 쓴다. */
    private void fillFloorCaps(InchMaps m, Map<String, VehInfo> vehInfo, ConstraintParams cp) {
        Set<String> cars = new HashSet<>(vehInfo.keySet());
        cars.addAll(m.inch12.keySet());
        cars.addAll(m.inch3.keySet());
        for (String ct : cars) {
            VehInfo vi = vehInfo.getOrDefault(ct, VehInfo.EMPTY);
            double w = vi.widthM * 1000.0, l = vi.lengthM * 1000.0;
            Map<String, Integer> r12 = m.inch12.getOrDefault(ct, Collections.emptyMap());
            Map<String, Integer> r3  = m.inch3.getOrDefault(ct, Collections.emptyMap());
            boolean real = cp.roll3dCheck && w > 0 && l > 0;
            Map<String, Integer> c12 = new HashMap<>(), c3 = new HashMap<>();
            c12.put("LT300",        real ? rollSlots(1500, w, l) : r12.getOrDefault("LT300", 0));
            c12.put("LT300_NARROW", real ? rollSlots(1400, w, l) : r12.getOrDefault("LT300", 0));
            c12.put("GE300",        real ? rollSlots(1500, w, l) : r12.getOrDefault("GE300", 0));
            for (String g : new String[]{ "LT300", "GE300" })
                c3.put(g, real ? rollSlots(1100, w, l) : r3.getOrDefault(g, 0));
            m.cap12.put(ct, c12);
            m.cap3.put(ct, c3);
        }
    }

    /** SKUMA 로드 — Oracle KNRAWMS */
    private Map<String, SkuInfo> loadSkumaMap() {
        List<Map<String, Object>> rows = wmsJdbc.queryForList(
            "SELECT SKUKEY, GRSWGT, ASKL04, ASKL05, CUBICM FROM KNRAWMS.SKUMA WHERE MTYPE='P'"
        );
        Map<String, SkuInfo> result = new HashMap<>();
        for (Map<String, Object> r : rows) {
            SkuInfo si = new SkuInfo();
            si.grswgt  = dbl(r.get("GRSWGT"));
            si.wMm     = parseIntSafe(str(r.get("ASKL04")));
            si.lMm     = parseIntSafe(str(r.get("ASKL05")));
            si.cubicm  = dbl(r.get("CUBICM"));
            result.put(str(r.get("SKUKEY")), si);
        }
        return result;
    }

    /**
     * 운송비 로드 — TMS_ROUTE_COST: Oracle KNRAWMS / CMCDV: Oracle KNRAWMS → 2-step
     * Cross-DB 조인 불가 → CARCLASS 코드명 별도 조회 후 매핑
     */
    private Map<String, Map<String, Double>> loadRouteCostMap(String costDate) {
        // Step 1: Oracle KNRAWMS TMS_ROUTE_COST
        List<Map<String, Object>> rows = tmsJdbc.queryForList(
            "SELECT rc.PTNRKY, rc.CARCLASS, rc.COST " +
            "FROM KNRAWMS.TMS_ROUTE_COST rc " +
            "WHERE rc.DATE_START<=? AND rc.DATE_END>=?", costDate, costDate
        );
        // Step 2: Oracle KNRAWMS.CMCDV — CARCLASS 코드 → 차종명 매핑
        //   ※ CMCDVL LIKE 'Z%' : 차량유형(톤수) 코드만 조회.
        //     고정차량 사양(CMCDVL=차량번호, Z로 시작 안 함)은 자동배차/엔진 로직에서 제외 → 현재기능 유지.
        List<Map<String, Object>> ccRows = wmsJdbc.queryForList(
            "SELECT CMCDVL, CDESC1 FROM KNRAWMS.CMCDV WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL LIKE 'Z%'"
        );
        Map<String, String> ccMap = new HashMap<>();
        for (Map<String, Object> r : ccRows) ccMap.put(str(r.get("CMCDVL")), str(r.get("CDESC1")));

        Map<String, Map<String, Double>> result = new HashMap<>();
        for (Map<String, Object> r : rows) {
            String ct = ccMap.get(str(r.get("CARCLASS")));
            if (ct != null && !ct.isEmpty()) {
                result.computeIfAbsent(str(r.get("PTNRKY")), k -> new HashMap<>())
                      .put(ct, dbl(r.get("COST")));
            }
        }
        return result;
    }

    /** 납품처 TMS 정보 로드 — BZPTN_DETAIL, CMCDV: Oracle KNRAWMS */
    private Map<String, PtnrInfo> loadPtnrInfo(List<String> dptnkyList,
                                                 Map<String, VehInfo> vehInfo) {
        if (dptnkyList.isEmpty()) return Collections.emptyMap();
        String ph = dptnkyList.stream().map(x -> "?").collect(Collectors.joining(","));
        List<Map<String, Object>> rows = wmsJdbc.queryForList(
            "SELECT PTNRKY,DEADLINE_TIME,FORKLIFT_YN,MAX_TON,DYNAMIC_YN," +
            "       HANDWORK_YN,AUTO_ALLOC_YN,DYNAMIC_DIST_M,AUTO_PLT " +
            "FROM KNRAWMS.BZPTN_DETAIL WHERE PTNRKY IN (" + ph + ") AND PTNRTY='CT'",
            dptnkyList.toArray()
        );
        // CARCLASS10 코드명 매핑 (Oracle)
        //   ※ CMCDVL LIKE 'Z%' : 차량유형(톤수) 코드만 조회.
        //     고정차량 사양(CMCDVL=차량번호, Z로 시작 안 함)은 자동배차/엔진 로직에서 제외 → 현재기능 유지.
        List<Map<String, Object>> ccRows = wmsJdbc.queryForList(
            "SELECT CMCDVL,CDESC1 FROM KNRAWMS.CMCDV WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL LIKE 'Z%'"
        );
        // 코드→라벨 맵 (방어적): 원본키 + 정규화키(trim/대문자) 동시 등록하여
        //   MAX_TON 값의 공백·대소문자 차이로 변환 실패하지 않도록 함.
        Map<String, String> ccMap = new HashMap<>();
        for (Map<String, Object> r : ccRows) {
            String code = str(r.get("CMCDVL")).trim();
            String lbl  = str(r.get("CDESC1")).trim();
            if (!code.isEmpty()) { ccMap.put(code, lbl); ccMap.put(code.toUpperCase(), lbl); }
        }

        Map<String, PtnrInfo> result = new HashMap<>();
        for (Map<String, Object> r : rows) {
            PtnrInfo pi = new PtnrInfo();
            String mt   = str(r.get("MAX_TON")).trim();
            pi.deadlineTime = str(r.get("DEADLINE_TIME"));
            pi.forkliftYn   = str(r.get("FORKLIFT_YN"));
            // 동적여부: 미설정(빈 값)은 'Y'(동적 가능)로 간주 — 요구사항3.
            //   'N' 만 명시적 동적 제외. (Y/미설정 → 동적 그룹핑 후보)
            {
                String dy = str(r.get("DYNAMIC_YN")).toUpperCase().trim();
                pi.dynamicYn = dy.isEmpty() ? "Y" : dy;
            }
            pi.handworkYn   = str(r.get("HANDWORK_YN")).toUpperCase();
            pi.autoAllocYn  = str(r.get("AUTO_ALLOC_YN")).toUpperCase();
            try { pi.dynamicDistM = Double.parseDouble(str(r.get("DYNAMIC_DIST_M"))); }
            catch (Exception ignore) { pi.dynamicDistM = 0; }
            // 자동설정PLT(AUTO_PLT): 코드값 '01'~'24' → PLT당 개수(int). 빈 값/0 = 미선택(미적용).
            try {
                String ap = str(r.get("AUTO_PLT")).trim();
                pi.autoPlt = ap.isEmpty() ? 0 : (int) Math.round(Double.parseDouble(ap));
            } catch (Exception ignore) { pi.autoPlt = 0; }
            // MAX_TON 미설정(빈 값)이면 기본 18톤을 적용 (요구사항: PS제약조건관리·PS배차 자동배차 공통)
            //  MAX_TON 은 코드값(예: Z180). 코드→라벨(18톤) 변환하여 vehInfo(CARTYPE 라벨 키)와 매칭.
            //  변환/매칭 실패 시 maxLoadKg=0 이 되어 진입제한이 통째로 무시되던 버그 방지:
            //  라벨·원본코드 양쪽으로 vehInfo 를 조회한다.
            if (mt == null || mt.isEmpty()) {
                pi.maxTonLabel = DEFAULT_MAX_TON_LABEL;
            } else {
                pi.maxTonLabel = ccMap.getOrDefault(mt, ccMap.getOrDefault(mt.toUpperCase(), mt));
            }
            pi.maxLoadKg = resolveMaxLoadKg(pi.maxTonLabel, mt, vehInfo);
            result.put(str(r.get("PTNRKY")), pi);
        }
        // BZPTN_DETAIL 행 자체가 없는 납품처(=MAX_TON 미설정)도 기본 18톤 적용
        double defaultMaxLoadKg = vehInfo.getOrDefault(DEFAULT_MAX_TON_LABEL, VehInfo.EMPTY).loadKg;
        for (String dk : dptnkyList) {
            if (!result.containsKey(dk)) {
                PtnrInfo pi = new PtnrInfo();
                pi.maxTonLabel = DEFAULT_MAX_TON_LABEL;
                pi.maxLoadKg   = defaultMaxLoadKg;
                pi.dynamicYn   = "Y";   // BZPTN_DETAIL 미존재 → 동적여부 미설정 → Y 간주(요구3)
                result.put(dk, pi);
            }
        }
        return result;
    }

    /**
     * 납품처 최대진입톤수(MAX_TON)의 적재한도(kg)를 방어적으로 조회.
     *  vehInfo 의 키는 TMS_DS_VEHICLE.CARTYPE(라벨, 예 "18톤").
     *  ① 라벨(ccMap 변환 결과, 예 "18톤")로 조회
     *  ② 실패 시 원본 코드(mt, 예 "Z180")로 조회 — 혹시 CARTYPE가 코드로 등록된 환경 대비
     *  ③ 그래도 없으면 라벨 뒤 '톤' 앞 숫자로 CARTYPE 매칭 시도(예 "18톤")
     *  모두 실패하면 0(=진입제한 미적용) 대신, 기본 18톤 한도로 폴백하여
     *  '변환 실패로 진입제한이 통째로 무시되는' 상황을 방지한다.
     */
    private double resolveMaxLoadKg(String maxTonLabel, String rawCode,
                                    Map<String, VehInfo> vehInfo) {
        if (maxTonLabel != null && !maxTonLabel.isEmpty()) {
            double kg = vehInfo.getOrDefault(maxTonLabel, VehInfo.EMPTY).loadKg;
            if (kg > 0) return kg;
            // 공백 차이 대비
            double kg2 = vehInfo.getOrDefault(maxTonLabel.trim(), VehInfo.EMPTY).loadKg;
            if (kg2 > 0) return kg2;
        }
        if (rawCode != null && !rawCode.isEmpty()) {
            double kg = vehInfo.getOrDefault(rawCode, VehInfo.EMPTY).loadKg;
            if (kg > 0) return kg;
        }
        // 최종 폴백: 기본 최대톤수(18톤) 한도 — 0으로 두면 진입제한이 전면 무시되므로 방지
        double def = vehInfo.getOrDefault(DEFAULT_MAX_TON_LABEL, VehInfo.EMPTY).loadKg;
        return def;   // vehInfo에 18톤도 없으면 0 (이 경우만 제한 미적용)
    }

    // ════════════════════════════════════════════════════════════════
    //  [고정차량 매칭] 자동배차 결과 후처리 — 엔진/제약조건 무수정
    // ════════════════════════════════════════════════════════════════
    /**
     * 자동배차 결과 차량목록(allVehicles)에, 차량관리(VHCMA)에서 고정차량(FIX_YN='Y')으로
     * 등록된 차량의 차량번호를 '톤수(CARTYPE) 매칭'으로 1:1 배정한다.
     *
     * <p>★ 배차 엔진/제약조건은 전혀 변경하지 않는다. 이미 확정된 결과 차량의
     *   선정 톤수(cartype)에 맞는 고정차량 번호를 라벨링(vehicle_no/fix_yn)만 추가한다.
     *   → 배차 대수·톤수·적재율 등 배차 결과 자체는 불변(PS/HL 무영향).</p>
     *
     * <p>매칭 우선순위(같은 톤수 후보가 여러 대일 때):
     *   ① 제품군(scope: PS=10 / HL=20) 일치 → ② 출하지점(SHIP_POINT) 일치 → ③ 등록순.
     *   한 차량번호는 한 결과차량에만 배정(소진). 매칭 실패 시 vehicle_no 공란.</p>
     */
    private void applyFixedVehicles(List<Map<String, Object>> allVehicles, String scope,
                                    Map<String, VehInfo> vehInfo) {
        if (allVehicles == null || allVehicles.isEmpty()) return;

        // 제품군 코드: HL='20', PS(기본)='10'
        String pgCode = "HL".equalsIgnoreCase(scope) ? "20" : "10";

        // ★ [핵심 정정] VHCMA 에는 CARTYPE(톤수 라벨) 컬럼이 물리적으로 없다(ORA-00904).
        //   실제 톤수(차형)는 VEHICLE_CLASS(= TMS_DS_VEHICLE 의 CARCLASS_CD 코드)로 저장된다.
        //   (VehicleService.saveVhcma / VhcmaRepositoryImpl.COLS 주석과 동일 — CARTYPE/CARCLASS_CD 미존재)
        //   따라서 조회·매칭 모두 '코드(VEHICLE_CLASS = carclass_cd)' 기준으로 수행한다.
        //   결과차량(vrow)의 톤수 라벨(cartype, 예 '18톤')은 vehInfo map 으로 carclass_cd 코드로 변환해 비교.

        // 라벨(cartype) → carclass_cd 역매핑 (vehInfo: 라벨 → VehInfo{classCode})
        Map<String, String> labelToCode = new HashMap<>();
        if (vehInfo != null) {
            for (Map.Entry<String, VehInfo> e : vehInfo.entrySet()) {
                String label = e.getKey() == null ? "" : e.getKey().trim();
                String code  = (e.getValue() == null || e.getValue().classCode == null)
                             ? "" : e.getValue().classCode.trim();
                if (!label.isEmpty() && !code.isEmpty()) labelToCode.put(label, code);
            }
        }

        // ── VHCMA 고정차량 조회 (FIX_YN='Y', 사용중, 미삭제, 제품군 일치) ──
        //   VEHICLE_CLASS(차형 코드) 기준. 등록순(CREDAT/CRETIM) 정렬 → 우선순위 ③.
        //
        //   ★ [핵심 정정] USE_YN 조건: 기존 NVL(USE_YN,'Y')='Y' 는 USE_YN 이 공백(' ')일 때
        //     탈락한다(Oracle NVL 은 NULL 만 치환, 공백은 그대로 → ' '='Y' = false).
        //     실제 운영 데이터는 USE_YN 이 공백인 고정차량이 존재(진단① 로그: USE= 빈값)하므로,
        //     VhcmaRepositoryImpl 의 사용여부 판정과 동일하게 '명시적 N(미사용)만 제외' 방식으로
        //     변경한다 → TRIM(COALESCE(USE_YN,'')) <> 'N' (공백/NULL/Y = 사용).
        //     DEL_YN 도 동일 관용(명시적 Y 만 삭제)으로 유지.
        List<Map<String, Object>> fixedCars;
        try {
            // ★★ [최종 근본원인] Oracle 에서 TRIM(' ') / TRIM('') 은 빈문자열이 아니라 NULL 을 반환한다.
            //   기존 조건 TRIM(COALESCE(USE_YN,'')) <> 'N' 은 USE_YN 이 공백이면
            //   TRIM → NULL → (NULL <> 'N') = UNKNOWN → 행 제외(= 메인조회 0건의 진짜 원인).
            //   진단① 로그에서 USE[]=FAIL, VC=FAIL 로 확정됨(제품군 PG=PASS, DEL=PASS).
            //   → TRIM 부등호 비교를 제거하고, NULL/공백을 명시적으로 치환한 뒤 비교한다:
            //     · USE_YN : NVL 로 공백치환 후 TRIM → 'N' 이 아닌 것(공백/NULL/Y)만 사용으로 간주.
            //                NVL(TRIM(USE_YN),'Y') 로 'TRIM 결과 NULL=공백=사용' 을 보장.
            //     · DEL_YN : NVL(TRIM(DEL_YN),'N') <> 'Y' (TRIM NULL → 'N' = 미삭제).
            //     · VEHICLE_CLASS : NVL(TRIM(...),'') 로 치환 후 길이 비교(LENGTH>0).
            //   PRODUCT_GROUP 은 숫자만 추출 비교 유지('10','010',' 10 ' 등 모두 10 일치).
            fixedCars = wmsJdbc.queryForList(
                "SELECT VEHICLE_NO, VEHICLE_CLASS, SHIP_POINT, PRODUCT_GROUP " +
                "FROM KNRAWMS.VHCMA " +
                "WHERE NVL(FIX_YN,'N')='Y' " +
                "  AND NVL(TRIM(USE_YN),'Y') <> 'N' " +
                "  AND NVL(TRIM(DEL_YN),'N') <> 'Y' " +
                "  AND REGEXP_REPLACE(COALESCE(PRODUCT_GROUP,''), '[^0-9]', '') = ? " +
                "  AND LENGTH(NVL(TRIM(VEHICLE_CLASS),'')) > 0 " +
                "ORDER BY NVL(CREDAT,'99999999'), NVL(CRETIM,'999999'), VEHICLE_NO",
                pgCode);
        } catch (Exception e) {
            log.warn("[고정차량매칭] VHCMA 조회 실패(무시): {}", e.getMessage());
            return;
        }
        if (fixedCars.isEmpty()) {
            // [고정차량진단①] 메인조회 0건 → 어느 조건에서 탈락하는지 조건별로 분해하여 특정.
            //   PRODUCT_GROUP 에 보이지 않는 문자(선행0/전각공백/NBSP/제어문자)가 있으면 '10'
            //   비교가 실패할 수 있으므로, Oracle DUMP() 로 원시 바이트/길이까지 노출한다.
            try {
                List<Map<String, Object>> anyFixed = wmsJdbc.queryForList(
                    "SELECT VEHICLE_NO, VEHICLE_CLASS, SHIP_POINT, PRODUCT_GROUP, FIX_YN, USE_YN, DEL_YN, " +
                    "       LENGTH(PRODUCT_GROUP) AS PG_LEN, DUMP(PRODUCT_GROUP) AS PG_DUMP, " +
                    "       CASE WHEN TRIM(COALESCE(USE_YN,'')) <> 'N' THEN 'PASS' ELSE 'FAIL' END AS USE_CHK, " +
                    "       CASE WHEN TRIM(COALESCE(DEL_YN,'')) <> 'Y' THEN 'PASS' ELSE 'FAIL' END AS DEL_CHK, " +
                    "       CASE WHEN TRIM(COALESCE(PRODUCT_GROUP,'')) = ? THEN 'PASS' ELSE 'FAIL' END AS PG_CHK, " +
                    "       CASE WHEN TRIM(COALESCE(VEHICLE_CLASS,'')) <> '' THEN 'PASS' ELSE 'FAIL' END AS VC_CHK " +
                    "FROM KNRAWMS.VHCMA WHERE NVL(FIX_YN,'N')='Y'", pgCode);
                // ★ String.format 금지: DUMP() 출력 등 값에 '%' 가 섞이면 '%s' 포맷 예외 발생.
                //   순수 문자열 연결(concat)로 안전하게 구성한다.
                StringBuilder sb = new StringBuilder();
                for (Map<String, Object> fc : anyFixed) {
                    sb.append("{차량=").append(str(fc.get("VEHICLE_NO")))
                      .append(", 차형코드='").append(str(fc.get("VEHICLE_CLASS")))
                      .append("', 제품군='").append(str(fc.get("PRODUCT_GROUP")))
                      .append("'(len=").append(str(fc.get("PG_LEN")))
                      .append(", DUMP=").append(str(fc.get("PG_DUMP")))
                      .append("), USE[").append(str(fc.get("USE_YN")))
                      .append("]=").append(str(fc.get("USE_CHK")))
                      .append(", DEL[").append(str(fc.get("DEL_YN")))
                      .append("]=").append(str(fc.get("DEL_CHK")))
                      .append(", PG=").append(str(fc.get("PG_CHK")))
                      .append(", VC=").append(str(fc.get("VC_CHK")))
                      .append("} ");
                }
                log.warn("[고정차량진단①] 제품군='{}'(PS=10/HL=20) 메인조회 0건. "
                       + "FIX_YN='Y' 전체 {}대 조건별 판정 → {} "
                       + "(FAIL 인 조건이 탈락 원인. PG FAIL 이면 제품군값/숨은문자, len/DUMP 확인)",
                       pgCode, anyFixed.size(), sb.length() == 0 ? "(없음)" : sb.toString());
            } catch (Exception diagEx) {
                log.info("[고정차량매칭] 제품군 {} 고정차량(FIX_YN=Y) 없음 — 매칭 생략 (진단조회 실패: {})",
                         pgCode, diagEx.getMessage());
            }
            return;
        }

        // 차형코드(VEHICLE_CLASS = carclass_cd) → 후보 차량번호 큐 (등록순). 소진 방식으로 1:1 배정.
        //   value: [ {VEHICLE_NO, SHIP_POINT} ... ]
        Map<String, Deque<Map<String, String>>> byCode = new HashMap<>();
        for (Map<String, Object> fc : fixedCars) {
            String code = str(fc.get("VEHICLE_CLASS")).trim();
            if (code.isEmpty()) continue;
            Map<String, String> info = new HashMap<>();
            info.put("VEHICLE_NO", str(fc.get("VEHICLE_NO")).trim());
            info.put("SHIP_POINT", str(fc.get("SHIP_POINT")).trim());
            byCode.computeIfAbsent(code, k -> new ArrayDeque<>()).addLast(info);
        }
        // [고정차량진단②] 고정차량 차형코드(VEHICLE_CLASS) 분포 — 결과차량 carclass_cd 와 일치해야 매칭됨.
        log.info("[고정차량진단②] 제품군 {} 고정차량 {}대 차형코드(VEHICLE_CLASS)별 후보: {}",
                 pgCode, fixedCars.size(),
                 byCode.entrySet().stream()
                     .map(e -> "'" + e.getKey() + "'×" + e.getValue().size())
                     .collect(Collectors.joining(", ")));

        // 결과 차량에 차형코드 일치 고정차량 배정 (우선순위 ②: 출하지점 일치 먼저 소진)
        int matched = 0;
        Set<String> resultCodes = new LinkedHashSet<>();   // [진단③] 결과차량 차형코드 분포
        Set<String> noMatchCodes = new LinkedHashSet<>();  // [진단③] 고정차량 후보가 없던 차형코드
        for (Map<String, Object> v : allVehicles) {
            // 기본값(미배정) 세팅 — 프론트 컬럼 표시용
            v.putIfAbsent("vehicle_no", "");
            v.putIfAbsent("fix_yn", "N");

            // 결과차량 톤수 라벨(cartype) → 차형코드(carclass_cd) 변환.
            //   vrow 에 carclass_cd 가 이미 있으면 그대로, 없으면 vehInfo(라벨→코드)로 변환.
            String label = str(v.get("cartype")).trim();
            String code  = str(v.getOrDefault("carclass_cd", v.getOrDefault("CARCLASS_CD", ""))).trim();
            if (code.isEmpty() && !label.isEmpty()) code = labelToCode.getOrDefault(label, "");
            if (code.isEmpty()) continue;
            resultCodes.add(code);
            Deque<Map<String, String>> q = byCode.get(code);
            if (q == null || q.isEmpty()) { noMatchCodes.add(code); continue; }

            // 결과 차량의 출하지점(있으면) — 현재 결과 vrow에는 출하지점이 없을 수 있어
            //   wareky 계열 키를 방어적으로 조회(없으면 "").
            String vWareky = str(v.getOrDefault("wareky",
                             v.getOrDefault("ship_point", v.getOrDefault("WAREKY", "")))).trim();

            // 우선순위 ②: 출하지점 일치 후보를 먼저 찾고, 없으면 큐 선두(등록순) 사용.
            Map<String, String> pick = null;
            if (!vWareky.isEmpty()) {
                for (Iterator<Map<String, String>> it = q.iterator(); it.hasNext(); ) {
                    Map<String, String> cand = it.next();
                    if (vWareky.equals(cand.get("SHIP_POINT"))) { pick = cand; it.remove(); break; }
                }
            }
            if (pick == null) pick = q.pollFirst();   // 등록순 선두

            if (pick != null) {
                v.put("vehicle_no", pick.get("VEHICLE_NO"));
                v.put("fix_yn", "Y");
                matched++;
                // [고정차량진단④] 어느 결과차량(톤수라벨/차형코드)에 어떤 차량번호가 배정됐는지 추적.
                //   1.4톤 등 엉뚱한 톤수에 18톤 차량번호가 붙는 증상(번짐)의 근원을 특정한다.
                log.info("[고정차량진단④] 배정 → cartype='{}', carclass_cd(code)='{}', vehicle_no='{}'",
                         label, code, pick.get("VEHICLE_NO"));
            }
        }
        log.info("[고정차량매칭] 제품군 {} — 고정차량 {}대 중 결과차량 {}대에 배정 완료",
                 pgCode, fixedCars.size(), matched);
        // [고정차량진단③] 배정 0건인데 고정차량은 있었다면 → 차형코드(VEHICLE_CLASS) 불일치가 원인.
        //   결과차량 차형코드 vs 고정차량 차형코드를 나란히 로그로 노출.
        if (matched == 0 && !fixedCars.isEmpty()) {
            log.warn("[고정차량진단③] 제품군 {} 고정차량 {}대 존재하나 배정 0건 → 차형코드(VEHICLE_CLASS) 불일치 의심. "
                   + "결과차량 차형코드={}, 고정차량 차형코드={}, 매칭실패 결과코드={} "
                   + "(양쪽 차형코드가 정확히 같아야 매칭됨)",
                   pgCode, fixedCars.size(),
                   resultCodes.stream().map(s -> "'" + s + "'").collect(Collectors.joining(",")),
                   byCode.keySet().stream().map(s -> "'" + s + "'").collect(Collectors.joining(",")),
                   noMatchCodes.stream().map(s -> "'" + s + "'").collect(Collectors.joining(",")));
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  그룹핑
    // ════════════════════════════════════════════════════════════════

    /**
     * [PS 동적배차] 동적거리·동적대상 기반 그룹핑.
     *
     *  요구사항(PS제약조건관리 '동적' 제약 연동):
     *   1) 납품처관리 동적거리(BZPTN_DETAIL.DYNAMIC_DIST_M) 기준으로 동적대상 판정
     *   2) 동적대상(BZPTN_DISTANCE)에서 USE_YN='N'(미사용) 쌍은 동적 제외
     *   3) 동적여부(BZPTN_DETAIL.DYNAMIC_YN)=N 납품처는 동적배차 제외(미설정=Y 간주)
     *   4) 위 1·2를 동적 그룹핑 기준으로 사용(구 AREA_CD 기준 대체)
     *
     *  알고리즘:
     *   · 동적 후보 = DYNAMIC_YN != 'N' (Y 또는 미설정) 인 납품처
     *   · BZPTN_DISTANCE 에서 USE_YN='Y' 이고 두 납품처 모두 동적 후보이며
     *     DISTANCE <= (출발지 DYNAMIC_DIST_M) 인 쌍을 '연결'로 간주
     *   · 연결관계를 Union-Find 로 병합 → 같은 컴포넌트끼리 동적 그룹(혼적)
     *   · 어디에도 연결되지 않은 납품처는 단독 그룹(납품처 단위, 동적 제외)
     *   · RQSHPD(납품요청일)가 다르면 같은 그룹이라도 분리(요청일 단위 배차 유지)
     */
    private Map<String, List<Map<String, Object>>> buildDynamicGroups(
            List<Map<String, Object>> items, boolean allowMixedLoad,
            Map<String, PtnrInfo> ptnrInfoMap, int dynamicMaxGroupSize) {

        // 대상 납품처 집합
        List<String> dks = items.stream()
            .map(it -> str(it.get("DPTNKY"))).filter(s -> !s.isEmpty())
            .distinct().collect(Collectors.toList());
        if (dks.size() <= 1) {
            // 납품처 1개 이하 → 동적 병합 의미 없음 → 기존 그룹핑
            return buildGroups(items, allowMixedLoad);
        }

        // 동적 후보 여부: DYNAMIC_YN != 'N' (Y 또는 미설정 → 동적 가능)
        java.util.function.Predicate<String> isDynCand = dk -> {
            PtnrInfo pi = ptnrInfoMap.getOrDefault(dk, PtnrInfo.EMPTY);
            return !"N".equals(pi.dynamicYn);   // 미설정("")·"Y" → 동적 후보
        };

        // Union-Find 초기화 (동적 후보만)
        Map<String, String> parent = new HashMap<>();
        for (String dk : dks) if (isDynCand.test(dk)) parent.put(dk, dk);

        // 유효 연결(동적거리 조건 통과) 쌍의 거리 보존 — 그룹 최대 납품처 수 분할 시 사용.
        //  key = "from|to"(정렬) → 거리. 가까운 납품처끼리 우선 묶어 하위그룹 분할.
        Map<String, Double> edgeDist = new HashMap<>();

        // BZPTN_DISTANCE 조회: USE_YN='Y' 이고 양쪽 모두 대상 납품처인 쌍
        //   DISTANCE <= 출발지(FROM) DYNAMIC_DIST_M 인 경우만 연결.
        List<String> candList = new ArrayList<>(parent.keySet());
        if (candList.size() >= 2) {
            String ph = candList.stream().map(x -> "?").collect(Collectors.joining(","));
            List<Object> args = new ArrayList<>();
            args.addAll(candList);   // FROM IN (...)
            args.addAll(candList);   // TO   IN (...)
            List<Map<String, Object>> pairs;
            try {
                pairs = tmsJdbc.queryForList(
                    "SELECT PTNRKY_FROM, PTNRKY_TO, DISTANCE, NVL(USE_YN,'Y') AS USE_YN " +
                    "FROM KNRAWMS.BZPTN_DISTANCE " +
                    "WHERE NVL(USE_YN,'Y')='Y' " +
                    "  AND PTNRKY_FROM IN (" + ph + ") AND PTNRKY_TO IN (" + ph + ")",
                    args.toArray());
            } catch (Exception e) {
                log.warn("[AutoDispatch] BZPTN_DISTANCE 조회 실패 → 동적 그룹핑 생략: {}", e.getMessage());
                pairs = Collections.emptyList();
            }
            for (Map<String, Object> pr : pairs) {
                String from = str(pr.get("PTNRKY_FROM"));
                String to   = str(pr.get("PTNRKY_TO"));
                if (from.isEmpty() || to.isEmpty() || from.equals(to)) continue;
                if (!parent.containsKey(from) || !parent.containsKey(to)) continue;
                double dist = 0;
                try { dist = Double.parseDouble(str(pr.get("DISTANCE"))); } catch (Exception ignore) {}
                // 출발지 동적 허용거리 이내만 연결(요구사항1: 동적거리 기준)
                double fromLimit = ptnrInfoMap.getOrDefault(from, PtnrInfo.EMPTY).dynamicDistM;
                if (fromLimit > 0 && dist > fromLimit) continue;
                ufUnion(parent, from, to);
                // 유효 연결 거리 보존(양방향 동일 키) — 분할 시 가까운 쌍 우선 병합에 사용
                String ek = (from.compareTo(to) <= 0) ? (from + "|" + to) : (to + "|" + from);
                Double prev = edgeDist.get(ek);
                if (prev == null || dist < prev) edgeDist.put(ek, dist);
            }
        }

        // 그룹 구성: 동적 후보는 컴포넌트 루트(dyn_<root>)로, 비후보/미연결은 납품처 단위
        //   RQSHPD 를 키에 포함하여 납품요청일 단위 분리 유지.
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            String dk = str(it.get("DPTNKY"));
            String dm = str(it.get("DPTNM"));
            String rq = str(it.get("RQSHPD"));
            String key;
            if (parent.containsKey(dk)) {
                String root = ufFind(parent, dk);
                // 루트 컴포넌트 크기가 2 이상일 때만 동적 그룹(혼적), 단독이면 납품처 단위
                key = "_DYN_" + root + "|동적그룹|" + rq;
            } else {
                // 동적 제외(DYNAMIC_YN=N) → 납품처 단위 단독 배차
                key = dk + "|" + dm + "|" + rq;
            }
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(it);
        }

        // 동적 그룹 중 실제로 납품처가 1개뿐인 컴포넌트는 단독 그룹으로 환원
        //  (혼자면 '_DYN_' 접두 대신 납품처 단위 키로 재구성 → 혼적 로직 우회)
        Map<String, List<Map<String, Object>>> finalGroups = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : groups.entrySet()) {
            String k = e.getKey();
            List<Map<String, Object>> gi = e.getValue();
            if (k.startsWith("_DYN_")) {
                long distinctDk = gi.stream().map(it -> str(it.get("DPTNKY"))).distinct().count();
                if (distinctDk <= 1) {
                    // 단독 → 납품처 단위 키로 환원
                    Map<String, Object> f = gi.get(0);
                    String nk = str(f.get("DPTNKY")) + "|" + str(f.get("DPTNM")) + "|" + str(f.get("RQSHPD"));
                    finalGroups.computeIfAbsent(nk, x -> new ArrayList<>()).addAll(gi);
                    continue;
                }
            }
            finalGroups.computeIfAbsent(k, x -> new ArrayList<>()).addAll(gi);
        }

        // ── [DYNAMIC_MAX_GROUP_SIZE] 동적 그룹 최대 납품처 수 분할 ──────────────
        //  동적거리로 묶인 그룹의 납품처 수가 상한(dynamicMaxGroupSize)을 넘으면,
        //  "한 차량에 너무 많은 납품처가 동적 배차"되는 문제가 발생한다.
        //  → 그룹을 '서로 가까운 납품처끼리' N개 이하 하위그룹으로 분할한다.
        //  분할 방식(그리디): 아직 미배정 납품처 중 하나를 시드로 하위그룹을 열고,
        //   남은 납품처 중 '현재 하위그룹 구성원과의 최단 유효거리'가 가장 가까운
        //   납품처를 차례로 채워 N개를 채운다. 유효거리(edgeDist)가 없으면 멀리 간주.
        //  거리 정보가 전혀 없으면(테이블 조회 실패 등) 입력 순서대로 N개씩 분할.
        if (dynamicMaxGroupSize > 0) {
            Map<String, List<Map<String, Object>>> splitGroups = new LinkedHashMap<>();
            for (Map.Entry<String, List<Map<String, Object>>> e : finalGroups.entrySet()) {
                String k = e.getKey();
                List<Map<String, Object>> gi = e.getValue();
                if (!k.startsWith("_DYN_")) { splitGroups.put(k, gi); continue; }

                // 이 동적 그룹의 고유 납품처 목록(입력 순서 유지)
                List<String> dksInGroup = new ArrayList<>();
                for (Map<String, Object> it : gi) {
                    String dk = str(it.get("DPTNKY"));
                    if (!dk.isEmpty() && !dksInGroup.contains(dk)) dksInGroup.add(dk);
                }
                if (dksInGroup.size() <= dynamicMaxGroupSize) { splitGroups.put(k, gi); continue; }

                // 그리디 근접 분할 → 각 하위그룹에 납품처 배정
                List<List<String>> subs = new ArrayList<>();
                Set<String> remaining = new LinkedHashSet<>(dksInGroup);
                while (!remaining.isEmpty()) {
                    List<String> sub = new ArrayList<>();
                    String seed = remaining.iterator().next();
                    sub.add(seed); remaining.remove(seed);
                    while (sub.size() < dynamicMaxGroupSize && !remaining.isEmpty()) {
                        // 남은 납품처 중 현재 sub 구성원과 최단 유효거리인 것 선택
                        String best = null; double bestDist = Double.MAX_VALUE;
                        for (String cand : remaining) {
                            double near = Double.MAX_VALUE;
                            for (String m : sub) {
                                String ek = (cand.compareTo(m) <= 0) ? (cand + "|" + m) : (m + "|" + cand);
                                Double d = edgeDist.get(ek);
                                if (d != null && d < near) near = d;
                            }
                            if (near < bestDist) { bestDist = near; best = cand; }
                        }
                        // 유효거리 연결이 전혀 없으면 남은 것 중 임의(순서상 첫) 선택
                        if (best == null) best = remaining.iterator().next();
                        sub.add(best); remaining.remove(best);
                    }
                    subs.add(sub);
                }

                // 납품처 → 하위그룹 인덱스 매핑
                Map<String, Integer> dkToSub = new HashMap<>();
                for (int si = 0; si < subs.size(); si++)
                    for (String dk : subs.get(si)) dkToSub.put(dk, si);

                // 아이템을 하위그룹 키로 재분배. 하위그룹 납품처가 1개로 떨어지면
                //  단독 배차가 되도록 납품처 단위 키로 환원(혼적 로직 우회).
                for (Map<String, Object> it : gi) {
                    String dk = str(it.get("DPTNKY"));
                    int si = dkToSub.getOrDefault(dk, 0);
                    List<String> sub = subs.get(si);
                    String nk;
                    if (sub.size() <= 1) {
                        nk = dk + "|" + str(it.get("DPTNM")) + "|" + str(it.get("RQSHPD"));
                    } else {
                        nk = k + "|SUB" + si;   // 동적 하위그룹(여전히 _DYN_ 접두 유지 → 혼적 처리)
                    }
                    splitGroups.computeIfAbsent(nk, x -> new ArrayList<>()).add(it);
                }
                log.info("[AutoDispatch] 동적 그룹 분할(DYNAMIC_MAX_GROUP_SIZE={}): {} 납품처 {}개 → {}개 하위그룹",
                         dynamicMaxGroupSize, k, dksInGroup.size(), subs.size());
            }
            return splitGroups;
        }

        return finalGroups;
    }

    /** Union-Find: find (경로 압축) */
    private String ufFind(Map<String, String> parent, String x) {
        String p = parent.get(x);
        if (p == null) return x;
        if (!p.equals(x)) { p = ufFind(parent, p); parent.put(x, p); }
        return p;
    }
    /** Union-Find: union */
    private void ufUnion(Map<String, String> parent, String a, String b) {
        String ra = ufFind(parent, a), rb = ufFind(parent, b);
        if (!ra.equals(rb)) parent.put(ra, rb);
    }

    private Map<String, List<Map<String, Object>>> buildGroups(
            List<Map<String, Object>> items, boolean allowMixedLoad) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();

        if (allowMixedLoad) {
            // 우편번호 앞 3자리 기반 혼적 그룹
            List<String> allDks = items.stream()
                .map(it -> str(it.get("DPTNKY"))).distinct().collect(Collectors.toList());
            Map<String, String> postcdMap = new HashMap<>();
            if (!allDks.isEmpty()) {
                String ph = allDks.stream().map(x -> "?").collect(Collectors.joining(","));
                List<Map<String, Object>> prows = wmsJdbc.queryForList(
                    "SELECT PTNRKY, POSTCD FROM KNRAWMS.BZPTN WHERE PTNRKY IN (" + ph + ") AND PTNRTY='CT'",
                    allDks.toArray());
                for (Map<String, Object> r : prows) {
                    String pc = str(r.get("POSTCD"));
                    postcdMap.put(str(r.get("PTNRKY")), pc.length() >= 3 ? pc.substring(0,3) : pc);
                }
            }
            for (Map<String, Object> it : items) {
                String dk = str(it.get("DPTNKY")); String rq = str(it.get("RQSHPD"));
                String zip3 = postcdMap.getOrDefault(dk, "");
                String key  = !zip3.isEmpty() ? "_ZIP_" + zip3 + "|" + zip3 + "|" + rq
                                              : dk + "|" + str(it.get("DPTNM")) + "|" + rq;
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(it);
            }
        } else {
            for (Map<String, Object> it : items) {
                String key = str(it.get("DPTNKY")) + "|" + str(it.get("DPTNM")) + "|" + str(it.get("RQSHPD"));
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(it);
            }
        }
        return groups;
    }

    // ════════════════════════════════════════════════════════════════
    //  유효 차량 목록 (허용 차종 + MAX_TON 필터)
    // ════════════════════════════════════════════════════════════════

    private List<Map<String, Object>> getValidCars(
            String dptnky,
            List<Map<String, Object>> carOrder,
            Map<String, VehInfo> vehInfo,
            Set<String> allowedCartypes,
            Map<String, PtnrInfo> ptnrInfoMap,
            Map<String, Map<String, Map<String, Object>>> Cbt,
            ConstraintParams cp) {
        List<Map<String, Object>> cars = carOrder.stream()
            .filter(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg > 0)
            .collect(Collectors.toList());

        if (!allowedCartypes.isEmpty()) {
            cars = cars.stream()
                .filter(c -> allowedCartypes.contains(str(c.get("CARTYPE"))))
                .collect(Collectors.toList());
        }

        // ── 진입 톤수 제한 (ENTRY_TON_LIMIT): 설정값(ton) 초과 차량 후보 제외 ──
        // 납품처 마스터(MAX_TON)와 별개로, 제약조건관리 화면의 전역 진입 제한을 적용
        if (cp != null && cp.entryTonLimit > 0) {
            double limitKg = cp.entryTonLimit * 1000.0;
            List<Map<String, Object>> filtered = cars.stream()
                .filter(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg <= limitKg)
                .collect(Collectors.toList());
            if (!filtered.isEmpty()) cars = filtered;
        }

        if (!dptnky.isEmpty()) {
            PtnrInfo pi = ptnrInfoMap.getOrDefault(dptnky, PtnrInfo.EMPTY);
            if (pi.maxLoadKg > 0) {
                List<Map<String, Object>> filtered = cars.stream()
                    .filter(c -> vehInfo.getOrDefault(str(c.get("CARTYPE")), VehInfo.EMPTY).loadKg <= pi.maxLoadKg)
                    .collect(Collectors.toList());
                if (!filtered.isEmpty()) cars = filtered;
            }
            // FORCE_CARTYPE 납품처별 제약 (고정차량 지정)
            // FIXED_VEH_PRIORITY=Y 일 때만 고정차량을 최우선(사전할당)으로 강제 적용
            Map<String, Object> forceCr = Cbt.getOrDefault(dptnky, Collections.emptyMap())
                                            .get("FORCE_CARTYPE");
            if (forceCr != null && (cp == null || cp.fixedVehPriority)) {
                String forceCt = str(forceCr.get("CONST_VALUE"));
                List<Map<String, Object>> forced = cars.stream()
                    .filter(c -> forceCt.equals(str(c.get("CARTYPE"))))
                    .collect(Collectors.toList());
                if (!forced.isEmpty()) cars = forced;
            }
        }
        return cars;
    }

    // ════════════════════════════════════════════════════════════════
    //  SKUKEY 파싱 헬퍼
    // ════════════════════════════════════════════════════════════════

    private String getInch(String sk) {
        if (sk == null || sk.length() < 5) return "";
        String m = sk.substring(2, 5).toLowerCase();
        if (INCH12.contains(m)) return "12인치";
        if (INCH3.contains(m))  return "3인치";
        return "";
    }

    private String getGrm(String sk) {
        try {
            int g = Integer.parseInt(sk.substring(5, 8));
            return g >= 300 ? "GE300" : "LT300";
        } catch (Exception e) { return "LT300"; }
    }

    /** 1단 적재 가능 수를 세는 단위. 12인치 평량 240 이하는 너비가 1400mm 라 1500mm 인 LT300(241~299)과 따로 센다. */
    private String rollKey(String sk) {
        String g = getGrm(sk);
        return "LT300".equals(g) && "12인치".equals(getInch(sk)) && rollFootprintWidthMm(sk) < 1500 ? "LT300_NARROW" : g;
    }

    private boolean isRoll(String sk) {
        if (sk == null || sk.length() < 17) return false;
        if (!"-".equals(sk.substring(8, 9))) return false;
        return "0000".equals(sk.substring(13, 17));
    }

    private boolean isBoard(String sk) {
        if (sk == null || sk.length() < 17) return false;
        if (!"-".equals(sk.substring(8, 9))) return false;
        String lp = sk.substring(13, 17);
        return !lp.equals("0000") && lp.matches("\\d+");
    }

    private boolean isRollItem(Map<String, Object> it) {
        String sk  = str(it.get("SKUKEY"));
        String uom = str(it.get("UOMKEY"));
        if (isRoll(sk)) return true;
        return "R".equals(uom) && sk.length() > 0 && sk.charAt(0) == 'H';
    }

    private boolean isBoardItem(Map<String, Object> it) {
        if (isRollItem(it)) return false;
        return isBoard(str(it.get("SKUKEY")));
    }

    private int[] parseSkyueyDims(String sk) {
        try {
            int gsm = Integer.parseInt(sk.substring(5, 8));
            int wmm = Integer.parseInt(sk.substring(9, 13));
            return new int[]{gsm, wmm};
        } catch (Exception e) { return null; }
    }

    /**
     * 원지 '너비(mm)' — 프런트 출고예정정보 '너비(mm)' 컬럼(_WIDTH) 및
     * 적재 시뮬레이션 _lvRollWidthMm 와 동일 규칙.
     *   · 인치코드(SKUKEY 3~5번째 자리) + 평량(gsm, 6~8번째 자리) 기준.
     *   · 3인치 → 1100 / 12인치 & gsm<=240 → 1400 / 12인치 & gsm>240 → 1500.
     * ★ 세워 적재(수직 원통) 시 이 값이 바닥 원의 '가로폭(footprint 지름)' = X축 폭.
     *    판정 불가 시 0 반환(호출부에서 직경 fallback).
     */
    private double rollFootprintWidthMm(String sk) {
        String inch = getInch(sk);
        if ("3인치".equals(inch)) return 1100.0;
        if ("12인치".equals(inch)) {
            try {
                int g = Integer.parseInt(sk.substring(5, 8));
                return g <= 240 ? 1400.0 : 1500.0;
            } catch (Exception e) { return 1500.0; }
        }
        return 0.0;
    }

    /** 육각 밀착(지그재그) X간격 비율 = √3/2 ≈ 0.866 (프런트 _LV_ZZ_RATIO 와 동일). */
    private static final double ROLL_ZZ_RATIO = Math.sqrt(3) / 2.0;

    /**
     * 원지 열(X) 배치 열수 산출 — straight vs 지그재그(네스팅). 프런트 _lvPlanRollCols 와 동일.
     *   · straight 로 2열 이상 가능하면 그대로.
     *   · straight 1열뿐이면 지그재그 시도(dx=footMm×√3/2+2). 2열 이상 가능하면 채택.
     *   ★ A안: 기하학적으로 겹치지 않는 한도에서만 지그재그(실익 없으면 1열).
     * @return int[]{cols, zigzag(0/1)}
     */
    private int[] planRollCols(double footMm, double carWmm) {
        int straight = Math.max(1, (int) (carWmm / footMm));
        if (straight >= 2) return new int[]{straight, 0};
        // [요청: 원지 맞닿게] 지그재그 X간격 = footMm×(√3/2) — 인접 원 중심거리=footMm(접촉).
        //  기존엔 +2.0mm 안전여유로 '틈'을 뒀으나, 실제 상차는 원지끼리 맞닿게 적재 가능하므로
        //  여유를 제거해 '맞닿게(간격0)' 배치한다. 반올림 겹침 방지는 열 판정에만 미소 epsilon(0.5mm) 허용.
        double dx = footMm * ROLL_ZZ_RATIO;
        int zz = Math.max(1, (int) ((carWmm - footMm + 0.5) / dx) + 1);
        if (zz >= 2) return new int[]{zz, 1};   // zigzag=1 : 육각밀착(X·Y 맞닿음)
        // ── [X타이트 2열 재도입(#648, 올바른 기하)] 육각밀착(√3/2)으로도 2열이 안 되는 폭이라도,
        //    원지는 한 축(X)만 맞닿게 해서 지그재그 2열로 적재 가능(요청: 첨부 이미지 형태).
        //    · 좌열 중심 X=footMm/2, 우열 중심 X=carWmm−footMm/2 → 두 열 중심 X거리 = carWmm−footMm
        //    · 겹침방지(중심거리 ≥ footMm): Y엇갈림 dyStagger = √(footMm² − (carWmm−footMm)²)
        //      (#646 실패는 'X타이트 개념'이 아니라 Y행 피치를 footMm 로 고정해 겹친 구현버그였음.
        //       #648 에서 호출부가 dyStagger 를 정확히 반영 → 겹침 없음, 1열보다 Y 짧아 효율↑)
        //    · 성립 조건: carWmm−footMm < footMm (즉 carWmm < 2·footMm, 위 straight 에서 이미 1열 확정구간)
        //      이고 두 열 중심 X거리 > 0.5 (원지 1개 폭보다 차폭이 커야 2개가 좌우로 들어감).
        double centerDx = carWmm - footMm;   // 두 열 중심 간 X거리
        if (centerDx > 0.5 && centerDx < footMm) {
            return new int[]{2, 2};          // zigzag=2 : X만 맞닿음(Y 엇갈림) 2열
        }
        return new int[]{1, 0};
    }

    private int[] parseBoardDims(String sk) {
        if (sk == null || sk.length() < 17 || !"-".equals(sk.substring(8, 9))) return null;
        try {
            int w = Integer.parseInt(sk.substring(9, 13));
            int l = Integer.parseInt(sk.substring(13, 17));
            return new int[]{w, l};
        } catch (Exception e) { return null; }
    }

    // ════════════════════════════════════════════════════════════════
    //  물리량 계산 헬퍼
    // ════════════════════════════════════════════════════════════════

    private Double calcRollDiameter(double weightKg, String sk) {
        int[] dims = parseSkyueyDims(sk);
        if (dims == null) return null;
        int gsm = dims[0], wmm = dims[1];
        if (gsm <= 0 || wmm <= 0) return null;
        try {
            double widthM = wmm / 1000.0;
            double tM     = (gsm / 1000.0) / PAPER_DENSITY;
            double weightG = weightKg * 1000.0;
            double lM     = weightG / (gsm * widthM);
            double dSq    = 4.0 * lM * tM / Math.PI;
            return dSq > 0 ? Math.sqrt(dSq) * 1000.0 : null;
        } catch (Exception e) { return null; }
    }

    /** 원지 폭(mm) 해석 — TMS_SHPDI.WIDTH_MM → SKUMA.wMm → SKUKEY 파싱 → fallback 1000mm.
     *  원지를 세워 적재할 때 1단 높이 = 이 폭(축길이) 이 된다. */
    private double rollWidthMm(Map<String, Object> it, Map<String, SkuInfo> skumaMap, String sk) {
        double widthMm = dbl(it.get("WIDTH_MM"));
        if (widthMm <= 0) {
            SkuInfo sm = skumaMap.getOrDefault(sk, new SkuInfo());
            widthMm = sm.wMm > 0 ? sm.wMm : 0;
        }
        if (widthMm <= 0) {
            int[] dims = parseSkyueyDims(sk);
            if (dims != null && dims.length > 1) widthMm = dims[1];
        }
        if (widthMm <= 0) widthMm = 1000.0;
        return widthMm;
    }

    private double calcBoardHeight(Map<String, Object> it, Map<String, SkuInfo> skumaMap) {
        String sk  = str(it.get("SKUKEY"));
        SkuInfo sm = skumaMap.getOrDefault(sk, new SkuInfo());
        double grswgt = sm.grswgt, wMm = sm.wMm, lMm = sm.lMm;
        if (grswgt <= 0 || wMm <= 0 || lMm <= 0) {
            int[] bd = parseBoardDims(sk);
            if (bd != null) { wMm = bd[0]; lMm = bd[1]; }
        }
        if (grswgt <= 0 || wMm <= 0 || lMm <= 0) return 0.0;
        int[] dims = parseSkyueyDims(sk);
        if (dims == null || dims[0] <= 0) return 0.0;
        int gsm = dims[0];
        double tMm = (gsm / 1_000_000.0) / PAPER_DENSITY_G_PER_MM3;
        double grswgtG = grswgt * 1000.0;
        double areaMm2 = wMm * lMm;
        double gsmPerMm2 = gsm / 1_000_000.0;
        if (gsmPerMm2 * areaMm2 <= 0) return 0.0;
        double sheets = grswgtG / (gsmPerMm2 * areaMm2);
        return sheets * tMm / 1000.0;
    }

    private double getItemCbm(Map<String, Object> it, Map<String, SkuInfo> skumaMap) {
        String sk  = str(it.get("SKUKEY"));
        SkuInfo sm = skumaMap.getOrDefault(sk, new SkuInfo());
        double grswgt = sm.grswgt, wMm = sm.wMm, lMm = sm.lMm;
        if (wMm <= 0 || lMm <= 0) {
            int[] bd = parseBoardDims(sk);
            if (bd != null) { wMm = bd[0]; lMm = bd[1]; }
        }
        double qtyKg;
        if (dbl(it.get("KG_WEIGHT")) > 0) qtyKg = dbl(it.get("KG_WEIGHT"));
        else {
            String uom = str(it.get("UOMKEY")); double qtshpo = dbl(it.get("QTSHPO"));
            qtyKg = ("R".equals(uom) && grswgt > 0) ? qtshpo * grswgt : qtshpo;
        }
        if (qtyKg <= 0) return 0.0;
        double bundles = grswgt > 0 ? qtyKg / grswgt : 1.0;
        if (sm.cubicm > 0) return sm.cubicm * bundles;
        if (wMm > 0 && lMm > 0 && grswgt > 0) {
            int[] dims = parseSkyueyDims(sk);
            if (dims != null && dims[0] > 0) {
                int gsm = dims[0];
                double tMm = (gsm / 1_000_000.0) / PAPER_DENSITY_G_PER_MM3;
                double gsmPerMm2 = gsm / 1_000_000.0, areaMm2 = wMm * lMm;
                if (gsmPerMm2 * areaMm2 > 0) {
                    double grswgtG = grswgt * 1000.0;
                    double sheets  = grswgtG / (gsmPerMm2 * areaMm2);
                    double bundleH = sheets * tMm;
                    return (wMm / 1000.0) * (lMm / 1000.0) * (bundleH / 1000.0) * bundles;
                }
            }
        }
        return 0.0;
    }

    private double itemRollKg(Map<String, Object> it, Map<String, SkuInfo> skumaMap, double rollSingleKg) {
        double kw = dbl(it.get("KG_WEIGHT"));
        if (kw > 0) return kw;
        String sk  = str(it.get("SKUKEY"));
        String uom = str(it.get("UOMKEY"));
        double qty = dbl(it.get("QTSHPO"));
        if ("R".equals(uom) && isRoll(sk)) {
            double gw = skumaMap.getOrDefault(sk, new SkuInfo()).grswgt;
            if (gw > 0) return qty * gw;
            double itemGw = dbl(it.get("GRSWGT"));
            if (itemGw > 0) return qty * itemGw;
            return qty * rollSingleKg;
        }
        return qty;
    }

    private int itemRollCount(Map<String, Object> it, Map<String, SkuInfo> skumaMap, double rollSingleKg) {
        String sk  = str(it.get("SKUKEY"));
        String uom = str(it.get("UOMKEY"));
        // ── [버그수정 연계] 원지 롤 분할청크는 QTSHPO 가 'KG 단위'로 저장된다 ──────────
        //   (롤 분할 시 QTSHPO=롤수 → QTSHPO=KG 로 변경. 원본 TMS_SHPDI 데이터 파손 방지)
        //   따라서 분할청크에 한해 QTSHPO 를 '롤 개수'로 읽으면 KG(수천)를 롤수로 오인해
        //   Y축점유·총롤수가 폭증한다. 분할 시 보관해 둔 정확한 롤수(_SPLIT_ROLLS)를 최우선
        //   사용하고, 그 외에는 기존 산식(UOMKEY='R'→QTSHPO, 아니면 KG/1롤중량 역산)을 유지.
        double splitRolls = dbl(it.get("_SPLIT_ROLLS"));
        if (splitRolls > 0) return (int) Math.round(splitRolls);
        if ("R".equals(uom) && isRoll(sk)) return (int) dbl(it.get("QTSHPO"));
        double unitW = dbl(it.get("UNIT_WEIGHT"));
        double single = unitW > 0 ? unitW : rollSingleKg;
        double kg = itemRollKg(it, skumaMap, rollSingleKg);
        return kg > 0 && single > 0 ? (int) Math.ceil(kg / single) : 0;
    }

    private double boardKg(Map<String, Object> it, Map<String, SkuInfo> skumaMap) {
        double kw = dbl(it.get("KG_WEIGHT"));
        if (kw > 0) return kw;
        String uom = str(it.get("UOMKEY"));
        double qty = dbl(it.get("QTSHPO"));
        if ("R".equals(uom)) {
            String sk = str(it.get("SKUKEY"));
            double gw = skumaMap.getOrDefault(sk, new SkuInfo()).grswgt;
            if (gw > 0) return qty * gw;
            double itemGw = dbl(it.get("GRSWGT"));
            if (itemGw > 0) return qty * itemGw;
        }
        return qty;
    }

    private boolean canFitRollBin(RollBin b, double itemKg, String inch, String grm,
                                   int rc, double bigCap,
                                   Map<String, Integer> bI12, Map<String, Integer> bI3) {
        return canFitRollBin(b, itemKg, inch, grm, rc, bigCap, bI12, bI3, 1);
    }

    /**
     * [다단 반영 오버로드] 빈(차량)에 롤을 추가로 담을 수 있는지 검사.
     *  정원(MAX_COUNT) 상한을 '1단 정원' 이 아니라 '다단 정원(MAX_COUNT × effStack)' 으로
     *  적용한다 — 분할단계(chunkRolls)와 동일 기준.
     *  (버그수정) 기존엔 1단 정원만 상한으로 써서, 분할단계에서 다단(예:최대차 45롤)을
     *  반영해 조각을 크게 만들어도 빈패킹 재병합이 1단 정원(예:15롤)에 막혀 다시
     *  여러 대로 쪼개졌다(예: 25롤 → 9+8+8=3대). effStack 배수로 상한을 넓혀 해소.
     *  ※ 최종 높이/길이 적합성은 이후 verifyRolls3D(차량선정 루프)가 정밀 검증한다.
     */
    private boolean canFitRollBin(RollBin b, double itemKg, String inch, String grm,
                                   int rc, double bigCap,
                                   Map<String, Integer> bI12, Map<String, Integer> bI3,
                                   int effStack) {
        if (b.totalKg + itemKg > bigCap) return false;
        int st = Math.max(1, effStack);
        if ("12인치".equals(inch)) {
            int mc = bI12.getOrDefault(grm, 0) * st;   // 다단 정원
            if (mc > 0 && b.v12.getOrDefault(grm, 0) + rc > mc) return false;
        } else if ("3인치".equals(inch)) {
            int mc = bI3.getOrDefault(grm, 0) * st;     // 다단 정원
            if (mc > 0 && b.v3.getOrDefault(grm, 0) + rc > mc) return false;
        }
        return true;
    }

    /**
     * [A안 빈 통합용] 작은 빈(src)의 '모든 롤'을 대상 빈(dst)에 통째로 흡수할 수 있는지 검사.
     *  canFitRollBin 과 동일한 물리 제약만 사용한다:
     *   ① 합산중량(dst.totalKg + src.totalKg) ≤ 최대차 한도(bigCap)
     *   ② 인치×평량별 정원(MAX_COUNT): dst + src 의 각 (인치,평량) 롤수 합이 1대 정원 이내
     *  → 과적/정원초과를 유발하지 않음(3D 높이·바닥 검증은 이후 차량선정 루프가 수행).
     */
    private boolean canAbsorbRollBin(RollBin dst, RollBin src, double bigCap,
                                     Map<String, Integer> bI12, Map<String, Integer> bI3) {
        return canAbsorbRollBin(dst, src, bigCap, bI12, bI3, 1);
    }

    /**
     * [다단 반영 오버로드] 작은 빈(src)의 모든 롤을 대상 빈(dst)에 흡수 가능한지 검사.
     *  정원(MAX_COUNT) 상한을 '다단 정원(MAX_COUNT × effStack)' 으로 적용한다.
     *  (canFitRollBin 과 동일한 버그수정 취지 — 1단 정원 상한 때문에 합칠 수 있는
     *   빈이 합쳐지지 않아 분할대수가 과다해지던 문제 해소. 3D 적합성은 이후 검증.)
     */
    private boolean canAbsorbRollBin(RollBin dst, RollBin src, double bigCap,
                                     Map<String, Integer> bI12, Map<String, Integer> bI3,
                                     int effStack) {
        int st = Math.max(1, effStack);
        // ① 중량
        if (dst.totalKg + src.totalKg > bigCap) return false;
        // ② 12인치 평량별 다단 정원
        for (Map.Entry<String, Integer> e : src.v12.entrySet()) {
            int mc = bI12.getOrDefault(e.getKey(), 0) * st;
            if (mc > 0 && dst.v12.getOrDefault(e.getKey(), 0) + e.getValue() > mc) return false;
        }
        // ② 3인치 평량별 다단 정원
        for (Map.Entry<String, Integer> e : src.v3.entrySet()) {
            int mc = bI3.getOrDefault(e.getKey(), 0) * st;
            if (mc > 0 && dst.v3.getOrDefault(e.getKey(), 0) + e.getValue() > mc) return false;
        }
        return true;
    }

    /** 원지 품목 목록으로 빈(중량·인치별 롤 수)을 만든다. */
    private RollBin rollBinOf(List<Map<String, Object>> items, Map<String, SkuInfo> skumaMap, ConstraintParams cp) {
        RollBin b = new RollBin();
        for (Map<String, Object> it : items) {
            String sk = str(it.get("SKUKEY")), inch = getInch(sk), grm = rollKey(sk);
            int rc = itemRollCount(it, skumaMap, cp.rollSingleKg);
            b.items.add(it); b.totalKg += itemRollKg(it, skumaMap, cp.rollSingleKg);
            if ("12인치".equals(inch)) b.v12.merge(grm, rc, Integer::sum);
            else if ("3인치".equals(inch)) b.v3.merge(grm, rc, Integer::sum);
        }
        return b;
    }

    // (하위호환) 단수 미지정 → 1단(maxTiers=1)
    private String findCar(Map<String, Map<String, Integer>> inchMap,
                            String grm, int count,
                            List<Map<String, Object>> carOrder,
                            Map<String, VehInfo> vehInfo) {
        return findCar(inchMap, grm, count, carOrder, vehInfo, 1);
    }

    private String findCar(Map<String, Map<String, Integer>> inchMap,
                            String grm, int count,
                            List<Map<String, Object>> carOrder,
                            Map<String, VehInfo> vehInfo,
                            int maxTiers) {
        // ── 인치 기준수량(DS_INCH MAX_COUNT)으로 '필요 롤수(count)를 실을 수 있는
        //    가장 작은 차량'을 선정한다. ───────────────────────────────
        //  [개선] 과거에는 '1단(단층)' 정원만으로 판정하여, 1단 정원보다 롤수가 많으면
        //    (실제로는 다단 적재로 더 작은 차에 실리는데도) 무조건 최대차로 폴백 →
        //    적재율이 낮은데 큰 차가 선정되는 과대배차가 발생했다.
        //    → 차량의 다단 수용량 = 1단정원(MAX_COUNT) × 적용단수(maxTiers) 로 판정한다.
        //    (실제 단수·높이 적합성은 이후 verifyRolls3D 가 정밀 검증 → 필요 시 업그레이드)
        //  ★ [정렬 주의] carOrder 는 loadCarOrder() 에서 SORT_SEQ DESC 로 로드 →
        //    index 0 이 '가장 큰 차', 마지막이 '가장 작은 차'(sortKey 클수록 작은 차).
        //    따라서 '작은 차부터' 순회하려면 carOrder 를 reverse 해서 돌아야 한다.
        //  (히스토리) PR#372 에서 carOrder 를 ASC(작은차부터)로 착각하여 정순 순회로
        //    바꿨다가, 실제로는 큰 차부터 순회가 되어 3롤짜리가 18톤으로 과대선정됨.
        //    → 원래의 reversed(작은차부터) 순회로 원복(carOrder DESC 전제).
        int tiers = Math.max(1, maxTiers);
        List<Map<String, Object>> smallFirst = new ArrayList<>(carOrder);
        Collections.reverse(smallFirst);   // DESC → ASC: 작은 차부터
        for (Map<String, Object> car : smallFirst) {
            String ct  = str(car.get("CARTYPE"));
            int floorCap = inchMap.getOrDefault(ct, Collections.emptyMap()).getOrDefault(grm, 0);
            if (floorCap <= 0) continue;             // DS_INCH 미등록 차량은 인치판정 제외
            int stackCap = floorCap * tiers;         // 다단 수용량 = 1단정원 × 적용단수
            if (stackCap >= count) return ct;        // 필요수량을 담는 '가장 작은' 차
        }
        // 어떤 차도 (다단 포함) count 를 못 담음(초과) → LOAD_TON 입력된 가장 큰 차량
        //   (carOrder 는 큰 차부터이므로 정순 순회의 첫 유효 차량이 가장 큰 차)
        for (Map<String, Object> car : carOrder) {
            String ct = str(car.get("CARTYPE"));
            if (vehInfo.getOrDefault(ct, VehInfo.EMPTY).loadKg > 0) return ct;
        }
        return carOrder.isEmpty() ? "판별불가" : str(carOrder.get(0).get("CARTYPE"));
    }

    private List<Map<String, Object>> smallFirst(List<Map<String, Object>> cars) {
        List<Map<String, Object>> l = new ArrayList<>(cars);
        Collections.reverse(l);
        return l;
    }

    private int sortKey(String ct, List<Map<String, Object>> carOrder) {
        for (int i = 0; i < carOrder.size(); i++) {
            if (ct.equals(str(carOrder.get(i).get("CARTYPE")))) return i;
        }
        return 999;
    }

    private double rollEffH(String cartype, String forkliftYn, Map<String, VehInfo> vehInfo, ConstraintParams cp) {
        VehInfo vi = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
        // 포크리프트 보유 납품처: 전체 높이 사용 (파레트 불필요)
        if ("Y".equals(forkliftYn)) return vi.heightM;
        // 미보유: 유효높이 사용. 파레트 차감 적용 시 설정값(ROLL_PALLET_DEDUCT_M)만큼 추가 차감
        double h = vi.effectiveHeightM;
        if (cp != null && cp.rollPalletApply) {
            h = Math.max(0, vi.heightM - cp.rollPalletDeductM);
        }
        return h;
    }

    /** 판지 유효높이(m) — 원지 rollEffH 와 동일 취지(판지 전용 파레트 차감).
     *  포크리프트 보유 납품처: 전체 높이. 미보유 + BOARD_PALLET_APPLY_YN=Y: 파레트 차감값 적용. */
    private double boardEffH(String cartype, String forkliftYn, Map<String, VehInfo> vehInfo, ConstraintParams cp) {
        VehInfo vi = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
        if ("Y".equals(forkliftYn)) return vi.heightM;
        double h = vi.effectiveHeightM;
        if (cp != null && cp.boardPalletApply) {
            h = Math.max(0, vi.heightM - cp.boardPalletDeductM);
        }
        return h;
    }

    private String boardQtyWarn(Map<String, Object> it, boolean boardInnerSplit) {
        String uom = str(it.get("UOMKEY"));
        double qty = dbl(it.get("QTSHPO"));
        if ("R".equals(uom) && qty != Math.floor(qty)) {
            String action = boardInnerSplit ? "속단위분할허용(BOARD_INNER_SPLIT_ALLOW=Y)" : "분할불가";
            return "[BOARD_BULK_INTEGER_ONLY] " + str(it.get("SKUKEY")) + " 수량=" + qty + "R (비정수) → " + action;
        }
        return null;
    }

    /** [벌크 PLT 단위 전용] 벌크 판지 1개 품목을 PLT 경계 청크(1PLT 또는 자투리PLT)로 생성.
     *   origIt: 원본 판지 아이템, chunkR: 이 청크의 연수(R), totalR: 원본 총연수(R),
     *   totalKg/totalCbm: 원본 총중량·총CBM, seq: 청크 순번, isRemnant: 자투리(1PLT 미만) 여부.
     *   중량/CBM 은 연수 비율(chunkR/totalR)로 안분. SAP 납품분할 메타는 기존 사전분할과 동일 패턴. */
    private Map<String, Object> _mkBulkPltChunk(Map<String, Object> origIt, double chunkR, double totalR,
                                                double totalKg, double totalCbm, int seq, boolean isRemnant) {
        double frac = totalR > 0 ? chunkR / totalR : 1.0;
        Map<String, Object> chunk = new HashMap<>(origIt);
        chunk.put("QTSHPO",    round3(chunkR));
        chunk.put("KG_WEIGHT", round4(totalKg  * frac));
        chunk.put("BOARD_CBM", round4(totalCbm * frac));
        chunk.put("_SPLIT_FROM", origIt.get("SHPOIT"));
        chunk.put("_SPLIT_IDX",  seq);
        // [벌크PLT 표시] 자투리(1PLT 미만) 여부 — 미리보기/선적목록/납품문서에서 '자투리PLT' 로 표시.
        chunk.put("_BULK_REMNANT", isRemnant ? 1 : 0);
        // SAP 납품분할 메타(기존 ALLOW_SPLIT_ITEM 청크와 동일) — 배차저장 시 Z_TMS_DELIVERY_SPLIT 연계.
        chunk.put("IS_SPLIT",   1);
        chunk.put("SVBELN",     !str(origIt.get("SVBELN")).isEmpty()
                                ? str(origIt.get("SVBELN")) : str(origIt.get("SHPOKY")));
        chunk.put("SPOSNR",     str(origIt.get("SHPOIT")));
        chunk.put("SKUKEY",     str(origIt.get("SKUKEY")));
        chunk.put("SPLIT_QTY",  round3(chunkR));
        chunk.put("ORG_SHPOKY", str(origIt.get("SHPOKY")));
        chunk.put("ORG_SHPOIT", str(origIt.get("SHPOIT")));
        return chunk;
    }

    private String cval(Map<String, Map<String, Object>> C, String key, String def) {
        Map<String, Object> r = C.get(key);
        if (r == null) return def;
        Object v = r.get("CONST_VALUE");
        return v == null ? def : v.toString();
    }

    private ConstraintParams buildConstraintParams(Map<String, Map<String, Object>> C) {
        ConstraintParams cp = new ConstraintParams();
        cp.rollSingleKg     = cfloat(C, "ROLL_SINGLE_KG_FALLBACK",  600.0);
        cp.maxWeightKg      = cfloat(C, "MAX_WEIGHT_KG",            0.0);
        cp.minFill          = cfloat(C, "MIN_FILL_RATIO",           0.0) / 100.0;
        cp.maxFill          = cfloat(C, "MAX_FILL_RATIO",           100.0) / 100.0;
        cp.penalty          = cfloat(C, "COST_PENALTY_OVER",        1.5);
        double bMin         = cfloat(C, "BOARD_MIN_FILL_RATIO",     -1.0);
        cp.boardMinFill     = bMin >= 0 ? bMin / 100.0 : cp.minFill;
        // 분할 배차 허용: ALLOW_SPLIT_ITEM 우선, UI 화물탭 별칭 SPLIT_ALLOWED 폴백
        cp.allowSplit       = cboolMulti(C, true, "ALLOW_SPLIT_ITEM", "SPLIT_ALLOWED");
        cp.allowMixedLoad   = cbool(C, "ALLOW_MIXED_LOAD",          false);
        // ── 원지+판지 재질 혼적 허용 (신규): Y=한 차량에 원지+판지 혼적, N=재질별 분리 ──
        cp.materialMix      = cbool(C, "ALLOW_MATERIAL_MIX",        false);
        // ── 원지+판지 합산중량 통합 단일차량 배차 (신규): Y=합산중량 기준 더 큰 차 1대 ──
        cp.mixUnifiedVehicle = cbool(C, "MIX_UNIFIED_VEHICLE_YN",  false);
        // ── 혼적 Z축: 판지 하단 고정강제 / 판지 1단 적재만 (신규) ──
        cp.mixBoardBottomForce = cbool(C, "MIX_BOARD_BOTTOM_FORCE", false);
        cp.mixBoardSingleTier  = cbool(C, "MIX_BOARD_SINGLE_TIER_YN", false);
        // ── 혼적 Y축: 전면부터 순차(빈틈없이 연속) 적재 (신규, 기본 Y) ──
        //  Y=적재함 앞(진행방향)부터 원지→판지를 간격 없이 이어 배치(가운데 빈공간 제거, 안정성↑).
        cp.mixContiguousFront  = cbool(C, "MIX_CONTIGUOUS_FRONT_YN", true);
        // ── 롤 최대 적재 단수: MAX_ROLL_STACK_TIER 우선, 미설정 시 중복키 ROLL_MAX_TIER 폴백 ──
        double maxStackVal  = cfloatMulti(C, 2.0, "MAX_ROLL_STACK_TIER", "ROLL_MAX_TIER");
        cp.maxStack         = (int) maxStackVal;
        // ── 판지 최대 적재 단수(BOARD_MAX_STACK_TIER): 0=제한없음(높이 상한까지). >0=단수 제한 ──
        cp.boardMaxStack    = (int) cfloat(C, "BOARD_MAX_STACK_TIER", 0.0);
        // [판지단수진단] 제약 세트에 저장된 BOARD_MAX_STACK_TIER 원시값(파싱 전)과 파싱 결과 비교용.
        //   · 원시값이 "1" 이 아니거나(예: "1단"/빈값/키부재) 파싱 실패 시 cp.boardMaxStack=0(제한없음)이 되어 2단 발생.
        try {
            Map<String, Object> _bmsRow = C.get("BOARD_MAX_STACK_TIER");
            Object _bmsRaw = _bmsRow == null ? null : _bmsRow.get("CONST_VALUE");
            log.info("[판지단수진단] 제약로드 BOARD_MAX_STACK_TIER rawRow={} rawValue=[{}] -> cp.boardMaxStack={}",
                (_bmsRow == null ? "KEY_ABSENT" : "present"), _bmsRaw, cp.boardMaxStack);
        } catch (Exception _ignored) {}
        // ── 원지 단수 최소화(바닥 우선 안정 적재): Y=바닥에 다 깔리면 단수를 낮춤 ──
        cp.rollStackMinimize = cbool(C, "ROLL_STACK_MINIMIZE_YN", false);
        // ── 원지(롤) 분할 제약 ──────────────────────────────────────────────
        //  rollSplitAllowed: 원지 분할 허용. 명시 설정이 있으면 그 값, 없으면 공통
        //    분할허용(ALLOW_SPLIT_ITEM/SPLIT_ALLOWED)을 상속(별도 원지 금지 설정이 없으면
        //    기존 동작 유지).
        cp.rollSplitAllowed = cbool(C, "ROLL_SPLIT_ALLOWED", cp.allowSplit);
        //  rollIntegerOnly: 롤 정수 단위 강제(기본 Y) — 원지는 롤 개수 단위로만 분할.
        cp.rollIntegerOnly  = cbool(C, "ROLL_INTEGER_ONLY", true);
        //  rollMinQty: 분할 시 한 차량 최소 롤 수(기본 1, 1 미만은 1로 보정).
        cp.rollMinQty       = Math.max(1, (int) cfloat(C, "ROLL_MIN_QTY", 1.0));
        // ── 판지 최대 높이: MAX_BOARD_HEIGHT_M 우선, 미설정 시 중복키 BOARD_HEIGHT_MAX_M 폴백 ──
        cp.maxBoardHeightM  = cfloatMulti(C, 2.4, "MAX_BOARD_HEIGHT_M", "BOARD_HEIGHT_MAX_M");
        cp.boardBulkIntOnly = cbool(C, "BOARD_BULK_INTEGER_ONLY",   true);
        cp.boardInnerSplit  = cbool(C, "BOARD_INNER_SPLIT_ALLOW",   true);
        // ── [판지 벌크 PLT 단위 전용] BOARD_BULK_PLT_ONLY ──────────────────────────
        //  Y(기본): 벌크(SKUKEY 끝자리 'B') 판지는 '속(SOK) 단위 분할 금지' → PLT(단) 단위로만 배차.
        //           · 1PLT = PLT당개수(PLT_PER_UNIT) R. 벌크는 PLT 경계로만 청크 분할.
        //           · 벌크는 파렛트 단위 적재이므로 2단 적층 금지(1단만) — verifyBoards3D 에서 tiers=1 강제.
        //  N      : 기존 동작(중량/CBM 기준 분할, 단수 제약 BOARD_MAX_STACK_TIER 따름).
        cp.boardBulkPltOnly = cbool(C, "BOARD_BULK_PLT_ONLY",       true);

        // ══ 신규 반영 제약조건 ══════════════════════════════════════════

        // 진입 톤수 제한 (COMMON §1-1): 0 = 제한없음, >0 = 해당 톤수 초과 차량 배차 후보 제외
        cp.entryTonLimit    = cfloat(C, "ENTRY_TON_LIMIT",          0.0);

        // 고정차량 최우선 배차 (COMMON §1-3): Y = 고정차량 매핑 오더 사전할당
        cp.fixedVehPriority = cbool(C, "FIXED_VEH_PRIORITY",        false);

        // 그룹당 최대 배차 차량 수 (GLOBAL): 0/99 = 제한없음
        cp.maxVehPerGroup   = (int) cfloat(C, "MAX_VEHICLES_PER_GROUP", 99.0);

        // 동적 그룹 최대 납품처 수(DYNAMIC_MAX_GROUP_SIZE): 0/미설정 = 제한없음.
        //  >0 이면 동적거리로 묶인 그룹이 이 값을 초과할 때 가까운 납품처끼리 분할.
        cp.dynamicMaxGroupSize = (int) cfloat(C, "DYNAMIC_MAX_GROUP_SIZE", 0.0);

        // 3D 물리검증 토글 (ROLL/BOARD/MIX §*-4): N = 3D 검증 스킵
        cp.roll3dCheck      = cbool(C, "ROLL_3D_CHECK_YN",         true);
        cp.board3dCheck     = cbool(C, "BOARD_3D_CHECK_YN",        true);
        cp.mix3dCheck       = cbool(C, "MIX_3D_CHECK_YN",          true);
        // Dead Space 허용 비율(%) — 3D 검증 시 여유 마진으로 반영 (0 = 허용안함)
        cp.rollDeadSpacePct  = cfloat(C, "ROLL_3D_DEAD_SPACE_PCT",  0.0);
        cp.boardDeadSpacePct = cfloat(C, "BOARD_3D_DEAD_SPACE_PCT", 0.0);

        // 판지 CBM 검증 토글 (BOARD §3-1): N = CBM 이중검증(Double-Threshold) 스킵
        cp.boardCbmCheck    = cbool(C, "BOARD_CBM_CHECK_YN",       true);
        // 판지 CBM/중량 상한 비율(%) — Double-Threshold 임계치 (기본 100%)
        cp.boardMaxCbmRatio = cfloat(C, "BOARD_MAX_CBM_RATIO",     100.0) / 100.0;
        cp.boardMaxTonRatio = cfloat(C, "BOARD_MAX_TON_RATIO",     100.0) / 100.0;

        // 원지 높이 안전 여유 마진(m) (ROLL §2-2)
        cp.rollHeightMarginM = cfloat(C, "ROLL_HEIGHT_MARGIN_M",   0.0);
        // 파레트 차감 적용 여부 + 차감값(m) (ROLL §2-2): FORKLIFT_YN=N 납품처에 적용
        cp.rollPalletApply   = cbool(C, "ROLL_PALLET_APPLY_YN",    true);
        cp.rollPalletDeductM = cfloat(C, "ROLL_PALLET_DEDUCT_M",   0.15);
        // 다단 적재 시 원지 단 사이 목재 파렛트 추가 (ROLL §2-2) — N(기본)=기존 동작
        cp.rollTierPallet    = cbool(C, "ROLL_TIER_PALLET_YN",     false);
        // ── 판지 파레트 차감 (BOARD §3-4): FORKLIFT_YN=N 납품처에 적용 (원지와 동일 취지) ──
        cp.boardPalletApply   = cbool(C, "BOARD_PALLET_APPLY_YN",   true);
        cp.boardPalletDeductM = cfloat(C, "BOARD_PALLET_DEDUCT_M",  0.15);
        // ── 판지 합짐(판지 위 속포장 적재) 제약 (BOARD §3-4) ──
        //  boardInnerStack=N(기본): 합짐 안 함(기존 동작 유지). Y: 합짐 허용.
        cp.boardInnerStack    = cbool(C, "BOARD_INNER_STACK_YN",    false);
        cp.boardInnerMaxItems = (int) cfloat(C, "BOARD_INNER_MAX_ITEMS", 0.0);   // 0=제한없음
        cp.boardInnerSizeRatio = cfloat(C, "BOARD_INNER_SIZE_RATIO", 0.0);       // %(면적), 0=제한없음
        // ── 판지 속단위끼리 합짐(다단적재) 제약 (BOARD_SOK_*) — ★신규★ (판지⑤ 속포장 탭) ──
        //  BOARD_INNER_*(판지 1단 위 합짐)와 별개 — 서로 다른 속단위 품목끼리의 다단 합짐.
        cp.boardSokStack     = cbool(C, "BOARD_SOK_STACK_YN",      false);       // N(기본)=기존 동작 유지
        cp.boardSokMaxItems  = (int) cfloat(C, "BOARD_SOK_MAX_ITEMS", 0.0);      // 0=제한없음
        cp.boardSokSizeRatio = cfloat(C, "BOARD_SOK_SIZE_RATIO",   0.0);         // %(면적편차), 0=면적무관
        // ── 전역: 납품처 별 적재(GROUP_BY_PTNR_YN) — 동적차량 시 같은 납품처끼리 모아 앞→뒤 적재(원지·판지 공통) ──
        cp.groupByPtnr       = cbool(C, "GROUP_BY_PTNR_YN",        false);       // N(기본)=기존 동작 유지
        // ── 전역: 중량 우선 앞쪽 적재(LOAD_HEAVY_FRONT_YN) — 납품처 블록 보존 + 블록 내부 중량 내림차순 ──
        cp.loadHeavyFront    = cbool(C, "LOAD_HEAVY_FRONT_YN",     true);        // Y(기본)=블록 내 중량 큰 품목부터 앞쪽

        // ── 원지 다단 적재높이 상한(m) (ROLL §2-2) — 신규 ──
        //  0 = 미설정(차량 가용높이만 사용). 자동배차 시 차량 톤수별 높이와 min() 연동.
        cp.rollMaxHeightM    = cfloatMulti(C, 0.0, "ROLL_MAX_HEIGHT_M", "MAX_ROLL_HEIGHT_M");
        // ── 판지 최대높이 차량연동 여부 (기본 Y) ──
        cp.boardHeightVehLink = cbool(C, "BOARD_HEIGHT_VEH_LINK_YN", true);

        // ── HL 전용: 자동설정PLT 배차 사용유무 (HL_AUTOPLT_YN, 기본 N) ──
        //  Y = HL 자동배차 시 납품처관리 [자동설정PLT](PLT당 개수) 기준으로 납품처별 배차.
        //      (PS 배차는 이 값을 참조하지 않으므로 PS 무영향)
        cp.hlAutoPltYn       = cbool(C, "HL_AUTOPLT_YN",           false);

        return cp;
    }

    /** 여러 CONST_KEY를 우선순위대로 검사하여 최초로 명시된 값을 반환(중복/별칭 키 폴백) */
    private double cfloatMulti(Map<String, Map<String, Object>> C, double def, String... keys) {
        for (String k : keys) {
            Map<String, Object> r = C.get(k);
            if (r != null && r.get("CONST_VALUE") != null
                && !r.get("CONST_VALUE").toString().isBlank()) {
                try { return Double.parseDouble(r.get("CONST_VALUE").toString()); }
                catch (Exception ignored) { /* 다음 키 시도 */ }
            }
        }
        return def;
    }

    private double cfloat(Map<String, Map<String, Object>> C, String key, double def) {
        try { return Double.parseDouble(cval(C, key, String.valueOf(def))); }
        catch (Exception e) { return def; }
    }

    private boolean cbool(Map<String, Map<String, Object>> C, String key, boolean def) {
        String v = cval(C, key, def ? "Y" : "N");
        return "Y".equalsIgnoreCase(v);
    }

    /** 여러 키(별칭) 중 먼저 설정된 값을 Y/N 으로 해석. 모두 미설정이면 def. */
    private boolean cboolMulti(Map<String, Map<String, Object>> C, boolean def, String... keys) {
        for (String k : keys) {
            Map<String, Object> r = C.get(k);
            if (r != null && r.get("CONST_VALUE") != null
                && !r.get("CONST_VALUE").toString().isBlank()) {
                return "Y".equalsIgnoreCase(r.get("CONST_VALUE").toString().trim());
            }
        }
        return def;
    }

    private double parseVehicleWidth(String w) {
        try {
            String s = w.trim();
            if (s.contains("~")) return Double.parseDouble(s.split("~")[0].trim());
            return Double.parseDouble(s);
        } catch (Exception e) { return 2.4; }
    }

    private int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    // ── 산술 헬퍼 ─────────────────────────────────────────────────
    private static double dbl(Object v) {
        if (v == null) return 0.0;
        try { return Double.parseDouble(v.toString()); } catch (Exception e) { return 0.0; }
    }
    private static String str(Object v) { return v == null ? "" : v.toString().trim(); }

    /**
     * [이슈1] 선적목록 '납품처' 라벨을 "그 차량에 실제 적재된 품목(vehItems)" 기준으로 생성.
     *  · 동적/혼적 그룹(_DYN_/_ZIP_)은 여러 납품처가 "묶일 수 있는 후보"로 그룹핑되지만,
     *    차량 단위로 분할되면 실제 한 대에는 그 후보 중 일부(때론 1곳)만 적재된다.
     *  · 기존 버그: 라벨(dptnm)을 "그룹 후보 전체"로 만들어, 실제 1곳만 실린 차량에도
     *    "동적(A/B/C/...)" 처럼 적재되지 않은 납품처까지 표시됨.
     *  · 개선: 실제 적재 품목의 납품처(DPTNKY) distinct 로 라벨을 재구성.
     *    - 1곳  → 그 납품처명 단독(예: "성진지업(주)") → 혼적/동적 접두 없음.
     *    - 2곳+ → "동적(A/B)" 또는 "혼적(A/B)" (isDyn 에 따라 접두).
     *  @return 라벨 문자열(실제 적재 품목이 없으면 빈 문자열)
     */
    private static String mixedLabelOf(List<Map<String, Object>> vehItems, boolean isDyn) {
        if (vehItems == null || vehItems.isEmpty()) return "";
        // 실제 적재된 납품처 distinct (등장 순서 유지)
        java.util.LinkedHashMap<String, String> dkToDm = new java.util.LinkedHashMap<>();
        for (Map<String, Object> it : vehItems) {
            String dk = str(it.get("DPTNKY"));
            if (dk.isEmpty()) continue;
            dkToDm.putIfAbsent(dk, str(it.get("DPTNM")));
        }
        if (dkToDm.isEmpty()) return "";
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, String> e : dkToDm.entrySet()) {
            names.add(e.getValue().isEmpty() ? e.getKey() : e.getValue());
        }
        // 실제 적재 납품처가 1곳이면 접두 없이 단독명 → 혼적/동적 오표기 방지
        if (names.size() == 1) return names.get(0);
        return (isDyn ? "동적(" : "혼적(") + String.join("/", names) + ")";
    }

    private static long toLong(Object v, long def) {
        if (v == null) return def;
        try { return Long.parseLong(v.toString()); } catch (Exception e) { return def; }
    }
    private static Integer toInt(Object v) {
        if (v == null) return null;
        try { return Integer.parseInt(v.toString()); } catch (Exception e) { return null; }
    }
    private static double round2(double v)  { return Math.round(v * 100.0)   / 100.0; }
    /** 수량용 반올림 — SAP 납품수량(LFIMG)과 같은 소수 3자리. */
    private static double round3(double v)  { return Math.round(v * 1000.0)  / 1000.0; }
    private static String qtyText(double v) {
        return java.math.BigDecimal.valueOf(round3(v)).stripTrailingZeros().toPlainString();
    }

    /** 수량을 unit 단위로 나눈다. 마지막 조각이 나머지를 가져 합계는 항상 원본 수량과 같다. */
    static List<Double> splitQtyByUnit(double qty, double unit) {
        long total = Math.round(qty * 1000.0), step = Math.round(unit * 1000.0);
        List<Double> out = new ArrayList<>();
        if (step <= 0) { out.add(total / 1000.0); return out; }
        long remain = total;
        while (remain > 0) {
            // unit 이 무한소수(예: 4.3333)면 반올림 오차가 조각마다 쌓인다. 그 정도의 나머지는 마지막 조각에 합친다.
            long take = remain - step <= out.size() + 1 ? remain : step;
            out.add(take / 1000.0);
            remain -= take;
        }
        return out;
    }

    private static double round4(double v)  { return Math.round(v * 10000.0) / 10000.0; }

    // ══════════════════════════════════════════════════════════════════════════
    //  [배차결과 기준 최소 납품분할] 차량 확정 후, 한 차량(items)에 담긴
    //    '같은 납품문서+원본품목'의 분할조각(IS_SPLIT=1)을 1건으로 병합한다.
    //  ─ 배경: 벌크 판지는 PLT(1PLT=PLT_PER_UNIT 연) 경계로 사전 분할되어
    //    1PLT=여러 조각으로 쪼개진다. 이 조각들이 '한 차량'에 여러 개 담기면,
    //    SAP 납품분할(Z_TMS_DELIVERY_SPLIT)이 PLT 조각 수만큼(예:9R+9R=2건) 과도하게
    //    일어나, '배차결과(차량당 18R)'와 분할문서 수가 어긋난다(미리보기 59↔저장 57).
    //  ─ 요구(사용자 확정): PLT 단위 '적재'는 유지하되, SAP '분할'은 배차결과(차량에
    //    실제 실린 수량)대로 '최소'로 한다. 차량1=2PLT(18R) → 18R 1건 분할,
    //    차량2=1PLT(9R) → 9R 1건 분할. 혼적도 그 차량 실적재량만 합산한다.
    //  ─ 동작: 같은 (SVBELN + SPOSNR) 분할조각의 QTSHPO/KG_WEIGHT/SPLIT_QTY/BOARD_CBM 를
    //    합산해 1조각으로 만든다(_SPLIT_IDX 재부여). 비분할(IS_SPLIT≠1)/키 불명 조각은
    //    그대로 보존한다. 예외 시 원본 리스트를 그대로 반환(기존 동작 보존).
    //  ─ 적용: 각 경로의 vrow.put("items", ...) 직전에 호출(원지/판지/혼적/기타 공통).
    //    적재 계산(빈패킹/3D)은 이미 끝난 뒤이므로 적재 로직에는 영향 없음.
    // ══════════════════════════════════════════════════════════════════════════
    private List<Map<String, Object>> mergeSplitChunksPerVehicle(List<Map<String, Object>> items) {
        if (items == null || items.size() < 2) return items;
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            // 병합키(SVBELN|SPOSNR) → out 안의 대표(병합) 조각
            Map<String, Map<String, Object>> mergedByKey = new LinkedHashMap<>();
            int mergedCnt = 0;
            for (Map<String, Object> it : items) {
                boolean isSplit = (toInt(it.get("IS_SPLIT")) != null && toInt(it.get("IS_SPLIT")) == 1);
                String svbeln = str(it.get("SVBELN"));
                String sposnr = str(it.get("SPOSNR"));
                // 분할조각이 아니거나 키가 불완전하면 병합 대상 제외(그대로 보존)
                if (!isSplit || svbeln.isEmpty() || sposnr.isEmpty()) {
                    out.add(it);
                    continue;
                }
                String mk = svbeln + "|" + sposnr;
                Map<String, Object> rep = mergedByKey.get(mk);
                if (rep == null) {
                    mergedByKey.put(mk, it);
                    out.add(it);
                } else {
                    // 대표 조각에 수량/중량/CBM 합산 (배차결과=차량 실적재량 기준 1건으로)
                    double q  = dbl(rep.get("QTSHPO"))   + dbl(it.get("QTSHPO"));
                    double kg = dbl(rep.get("KG_WEIGHT"))+ dbl(it.get("KG_WEIGHT"));
                    double sq = dbl(rep.get("SPLIT_QTY"))+ dbl(it.get("SPLIT_QTY"));
                    rep.put("QTSHPO",    round4(q));
                    rep.put("KG_WEIGHT", round4(kg));
                    rep.put("SPLIT_QTY", round4(sq));
                    // 원지 조각은 롤 수도 합산한다(빠지면 3D 검증·적재뷰가 롤 수를 적게 본다).
                    if (rep.get("_SPLIT_ROLLS") != null || it.get("_SPLIT_ROLLS") != null) {
                        rep.put("_SPLIT_ROLLS", (int) Math.round(dbl(rep.get("_SPLIT_ROLLS")) + dbl(it.get("_SPLIT_ROLLS"))));
                    }
                    if (rep.get("BOARD_CBM") != null || it.get("BOARD_CBM") != null) {
                        rep.put("BOARD_CBM", round4(dbl(rep.get("BOARD_CBM")) + dbl(it.get("BOARD_CBM"))));
                    }
                    mergedCnt++;
                }
            }
            if (mergedCnt == 0) return items;   // 병합 없음 → 원본 유지(불필요한 재생성 방지)
            // _SPLIT_IDX 재부여 (SVBELN 단위로 1,2,3... — 가독/추적용. 분할 로직엔 무관)
            Map<String, Integer> idxBySv = new LinkedHashMap<>();
            for (Map<String, Object> it : out) {
                boolean isSplit = (toInt(it.get("IS_SPLIT")) != null && toInt(it.get("IS_SPLIT")) == 1);
                if (!isSplit) continue;
                String sv = str(it.get("SVBELN"));
                if (sv.isEmpty()) continue;
                int n = idxBySv.merge(sv, 1, Integer::sum);
                it.put("_SPLIT_IDX", n);
            }
            log.info("[배차결과최소분할] 차량 내 분할조각 병합 {}건 ({}조각 → {}조각). "
                   + "SAP 납품분할이 배차결과(차량 실적재량) 기준으로 최소화됨.",
                   mergedCnt, items.size(), out.size());
            return out;
        } catch (Exception e) {
            log.warn("[배차결과최소분할] 병합 중 예외(무시하고 원본 유지): {}", e.getMessage());
            return items;   // 안전: 실패 시 기존 동작
        }
    }

    // ── [HL 전용] 자동설정PLT 배차: 차량 적재 품목들의 '납품수량(PLT)'(ORD_PLTQTY) 합계 ──
    //   출고예정정보 '납품수량(PLT)'(SZF_GET_CONVERT_QTY PAL 환산, QTYORG 기준)을 품목 단위로 합산.
    //   PS 품목(SKUG05≠'20')은 쿼리에서 ORD_PLTQTY=0 으로 내려오므로 합계에 영향 없음.
    private static double sumOrdPltQty(List<Map<String, Object>> items) {
        if (items == null) return 0.0;
        return items.stream().mapToDouble(it -> dbl(it.get("ORD_PLTQTY"))).sum();
    }

    // ── [HL 전용] 자동설정PLT 배차 적용 시 vrow.hl_autoplt_qty 에 넣을 'PLT 개수' 산출 ──
    //   조건: HL 스코프(cp.hlAutoPltYn=true) + '자동설정PLT 배차 사용' 제약 ON.
    //   값: 해당 차량 적재 품목들의 납품수량(PLT) 합계(소수 2자리). PS 스코프는 항상 0(무영향).
    private static double hlAutoPltQtyOf(ConstraintParams cp, List<Map<String, Object>> items) {
        if (cp == null || !cp.hlAutoPltYn) return 0.0;
        return round2(sumOrdPltQty(items));
    }

    // ════════════════════════════════════════════════════════════════
    //  내부 VO / 데이터 클래스
    // ════════════════════════════════════════════════════════════════

    private static class RollBin {
        List<Map<String, Object>> items = new ArrayList<>();
        double totalKg = 0;
        Map<String, Integer> v12 = new HashMap<>();
        Map<String, Integer> v3  = new HashMap<>();
    }

    private static class BoardBin {
        List<Map<String, Object>> items;
        double totalKg, totalH, totalCbm;
        String splitReason;
        BoardBin(List<Map<String, Object>> items, double kg, double h, double cbm, String reason) {
            this.items = items; this.totalKg = kg; this.totalH = h;
            this.totalCbm = cbm; this.splitReason = reason;
        }
    }

    private static class VehInfo {
        double heightM, palletHeightM, effectiveHeightM, widthM, lengthM, loadKg;
        String classCode = "";
        static final VehInfo EMPTY = new VehInfo();
    }

    private static class SkuInfo {
        double grswgt = 0, cubicm = 0;
        int wMm = 0, lMm = 0;
    }

    private static class PtnrInfo {
        String deadlineTime = "", forkliftYn = "", dynamicYn = "", maxTonLabel = "";
        // ── 납품처 통합 제약(PTNR_MULTI) 추가 필드 ──
        String handworkYn  = "";   // 수작업 여부 (Y=수작업 대상 → 자동배차 제외)
        String autoAllocYn = "";   // 자동배차 여부 (N=자동배차 제외)
        double dynamicDistM = 0;   // 동적거리(동적 허용 거리, m)
        double maxLoadKg = 0;
        // ── HL 전용: 자동설정PLT (BZPTN_DETAIL.AUTO_PLT) ──
        //  납품처별 'PLT당 개수'(코드값 '01'~'24'). 미선택(빈 값/0)이면 HL 자동설정PLT 배차 미적용.
        int autoPlt = 0;
        static final PtnrInfo EMPTY = new PtnrInfo();
    }

    private static class InchMaps {
        Map<String, Map<String, Integer>> inch12 = new HashMap<>();
        Map<String, Map<String, Integer>> inch3  = new HashMap<>();
        // 배차에 쓰는 1단 적재 가능 수(차종 → rollKey → 롤 수). fillFloorCaps 가 채운다.
        final Map<String, Map<String, Integer>> cap12 = new HashMap<>();
        final Map<String, Map<String, Integer>> cap3  = new HashMap<>();
    }

    private static class ConstraintParams {
        int    packMode     = 0;   // 빈패킹 방식(dispatchOnce 가 설정): 0=기본, 1·2=3D 확인
        boolean quiet       = false; // 차량 최소화 시도 중 — 진단 로그 생략
        double rollCarMinKg = 0;   // 원지 1대일 때 차량 선정 최소 중량(dispatchOnce 가 설정)
        double rollSingleKg = 600.0, minFill = 0.0, maxFill = 1.0;
        double penalty = 1.5, boardMinFill = 0.0, maxBoardHeightM = 2.4;
        int maxStack = 2;
        boolean allowSplit = true, allowMixedLoad = false;
        boolean materialMix = false;       // 원지+판지 재질 혼적 허용 (ALLOW_MATERIAL_MIX)
        // ── 원지+판지 합산중량 통합 단일차량 배차 (MIX_UNIFIED_VEHICLE_YN) ──
        //  Y = 같은 그룹의 원지 총중량 + 판지 총중량을 합산하여, 그 합을 한 번에 실을 수
        //      있는 더 큰 차량 1대로 통합 배차(2대→1대 효율화). 중량/높이 검증 통과 시에만 적용.
        //  N = 기존처럼 원지·판지를 재질별로 개별 배차.
        boolean mixUnifiedVehicle = false;
        // ── 혼적 Z축: 판지 하단 고정강제 / 판지 1단 적재만 ──
        boolean mixBoardBottomForce  = false; // Y=판지를 (원지와 별도로) 바닥 고정 배치
        boolean mixBoardSingleTier   = false; // Y=판지 1단 적재만 허용(다단 금지)
        // ── 혼적 Y축: 전면부터 순차(빈틈없이 연속) 적재 — 원지 전면, 판지가 원지 바로 뒤에 ──
        //  Y=적재함 앞(진행방향)부터 원지→판지를 간격 없이 이어 배치하여 가운데 빈 공간을
        //  없애고 하중을 전면에 집중(안정성↑). 기본 Y(활성).
        boolean mixContiguousFront   = true;
        boolean boardBulkIntOnly = true, boardInnerSplit = true;
        boolean boardBulkPltOnly = true;   // 벌크('B') 판지 PLT 단위 전용(속 분할 금지 + 1단 적재)

        // ── 신규 반영 제약조건 ──
        double  entryTonLimit    = 0.0;    // 진입 톤수 제한 (0=제한없음)
        boolean fixedVehPriority = false;  // 고정차량 최우선 배차
        int     maxVehPerGroup   = 99;     // 그룹당 최대 배차 차량 수
        // ── 동적 그룹 최대 납품처 수(DYNAMIC_MAX_GROUP_SIZE) ──
        //  한 동적(혼적) 그룹(= 한 차량에 함께 싣는 동적 배차 묶음)에 포함될 수 있는
        //  '납품처(DPTNKY)' 개수 상한. 0/미설정=제한없음(기존 동작).
        //  >0 이면 buildDynamicGroups 에서 동적거리 기반으로 묶인 컴포넌트가 이 값을
        //  초과할 경우, 서로 가까운 납품처끼리 N개 이하 하위그룹으로 분할한다.
        //  → "한 차량에 너무 많은 납품처가 동적 배차되는" 문제를 방지.
        int     dynamicMaxGroupSize = 0;   // 동적 그룹 최대 납품처 수(0=제한없음)
        boolean roll3dCheck      = true;   // 원지 3D 검증 활성
        boolean board3dCheck     = true;   // 판지 3D 검증 활성
        boolean mix3dCheck       = true;   // 혼적 3D 검증 활성
        double  rollDeadSpacePct  = 0.0;   // 원지 Dead Space 허용 비율(%)
        double  boardDeadSpacePct = 0.0;   // 판지 Dead Space 허용 비율(%)
        boolean boardCbmCheck    = true;   // 판지 CBM 이중검증 활성
        double  boardMaxCbmRatio = 1.0;    // 판지 CBM 상한 비율 (기본 100%)
        double  boardMaxTonRatio = 1.0;    // 판지 중량 상한 비율 (기본 100%)
        double  rollHeightMarginM = 0.0;   // 원지 높이 안전 여유 마진(m)
        boolean rollPalletApply   = true;  // 파레트 차감 적용 여부
        double  rollPalletDeductM = 0.15;  // 파레트 차감값(m)
        // ── 다단 적재 시 파렛트 추가 (ROLL_TIER_PALLET_YN) — 원지 전용, 판지는 미적용 ──
        //  Y = 원지 1·2단, 2·3단 사이마다 목재 파렛트를 넣는다. 두께는 ROLL_PALLET_DEDUCT_M(미설정 0.15m).
        boolean rollTierPallet    = false;

        /** 원지 단과 단 사이 높이(m). 파렛트를 넣으면 파렛트 두께, 아니면 기존 물리 간격 30mm. */
        double rollTierGapM() {
            if (!rollTierPallet) return 0.030;
            return rollPalletDeductM > 0 ? rollPalletDeductM : 0.15;
        }

        /** 높이 상한(m) 안에 쌓을 수 있는 원지 단수. 최소 1단, 최대 maxStack.
         *  분할·정원·차량선정·3D 검증이 모두 이 식을 쓴다. */
        int rollTiersWithin(double capM, double rollHeightM) {
            if (rollHeightM <= 0) return 1;
            double gap = rollTierGapM();
            return Math.max(1, Math.min(maxStack, (int) ((capM + gap) / (rollHeightM + gap) + 1e-9)));
        }
        // ── 판지 파레트 차감 (BOARD_PALLET_APPLY_YN / BOARD_PALLET_DEDUCT_M) — 원지와 동일 취지 ──
        //  Y = FORKLIFT_YN=N 납품처에 파레트 높이 차감 적용. 차감값(m, 기본 0.15).
        boolean boardPalletApply   = true;
        double  boardPalletDeductM = 0.15;
        // ── 판지 합짐(판지 위 속포장 적재) 제약 (BOARD_INNER_*) ──
        //  boardInnerStack    : Y=판지 1단 위에 속포장(속단위) 합짐 적재 허용 / N=합짐 금지
        //  boardInnerMaxItems : 합짐 가능한 속포장 최대 품목수(품목코드 기준). 0=제한없음
        //  boardInnerSizeRatio: 합짐 1단규격 대비 허용비율(%, 면적 기준). 0=제한없음
        boolean boardInnerStack    = false;
        int     boardInnerMaxItems = 0;
        double  boardInnerSizeRatio = 0.0;
        // ── 판지 속단위끼리 합짐(다단적재) 제약 (BOARD_SOK_*) — ★신규★ ──
        //  ※ 위 BOARD_INNER_*(판지 1단 위에 속 얹기)와 다른 개념:
        //     BOARD_SOK_* = 서로 다른 '속단위(1PLT 미만) 품목끼리' 같은 바닥 셀에 다단으로 쌓아올림.
        //     (현재는 속단위 품목이 다르면 합짐 안 하고 각각 바닥 적재 → 상단 공간 낭비 해소 목적)
        //  boardSokStack     : Y=속단위 품목끼리 합짐(다단) 허용 / N(기본)=기존(속 품목별 바닥 각각 적재)
        //  boardSokMaxItems  : 한 합짐 스택에 함께 쌓을 속단위 품목(품목코드) 최대 수. 0=제한없음
        //  boardSokSizeRatio : 합짐 대상 속들의 바닥면적 편차 허용비율(%, 1단 최대 바닥면적 기준). 0=면적 무관
        boolean boardSokStack     = false;
        int     boardSokMaxItems  = 0;
        double  boardSokSizeRatio = 0.0;
        // ── 전역: 납품처 별 적재(GROUP_BY_PTNR_YN) — 동적차량 시 같은 납품처끼리 모아 앞→뒤 적재 ──
        //  Y = 한 차량에 여러 납품처(동적차량)가 실릴 때 같은 납품처 품목끼리 모아 진행방향 앞→뒤로 적재(원지·판지 공통).
        //  N(기본) = 기존 배치. ※ 현재는 3D/2D 적재뷰(프런트) 반영용으로 applied_constraints 로 전달.
        boolean groupByPtnr       = false;
        // ── 전역: 중량 우선 앞쪽 적재(LOAD_HEAVY_FRONT_YN) ──
        //  Y(기본) = 같은 납품처 품목끼리 중량이 큰 품목부터 진행방향 앞쪽으로 적재(원지·판지 공통).
        //           단, 납품처 블록 순서(GROUP_BY_PTNR_YN 등 상위 정렬)는 그대로 보존하고,
        //           각 납품처 블록 내부에서만 중량 내림차순으로 재정렬한다.
        //           (동적배차 시 납품처가 다른데 중량이 크다고 무조건 앞쪽으로 배치하지 않음)
        //  N = 기존 입력순서 유지(재정렬 안 함).
        boolean loadHeavyFront    = true;
        // ── 원지 다단 적재높이 상한(m) (ROLL §2-2) ──
        //  0 = 미설정(차량 가용높이만 사용). >0 = 차량 가용높이와 min() 적용.
        //  실제 적용 시 차량유형관리(TMS_DS_VEHICLE) 톤수별 높이값과 연동(min)됨.
        double  rollMaxHeightM   = 0.0;    // 원지 다단 적재 최대높이(m), 0=차량높이만
        // ── 원지 단수 최소화(바닥 우선 안정 적재) (ROLL_STACK_MINIMIZE_YN) ──
        //  Y = 적재함 바닥(Y축 길이)에 롤이 다 깔리면 단수를 낮춰(3단→1단) 낮고
        //      안정적으로 적재. 바닥에 다 못 깔릴 때만 필요한 만큼 단을 올림
        //      (필요 최소 단수). → 적재함 여유가 있으면 낮게 펴서 무게중심↓.
        //  N(기본) = 기존 동작(최대 단수까지 쌓아 바닥면적 최소화).
        //  ※ MAX_ROLL_STACK_TIER(최대 단수 상한)는 그대로 Hard Cap 으로 유지.
        boolean rollStackMinimize = false; // 원지 단수 최소화(바닥 우선)
        // ── 원지(롤) 분할 배차 제약 ──────────────────────────────────────
        //  rollSplitAllowed : 원지 전용 분할 허용. 미설정 시 공통 ALLOW_SPLIT_ITEM 따름.
        //  rollIntegerOnly  : Y(기본)=롤은 1롤(정수) 단위로만 분할(소수 롤 금지).
        //                     → 원지는 '중량만큼 쪼개기'가 아니라 '롤 개수 단위' 분할 보장.
        //  rollMinQty       : 분할 시 한 차량 최소 롤 수(기본 1).
        boolean rollSplitAllowed = true;  // 원지 분할 허용(미설정 시 ALLOW_SPLIT_ITEM 상속)
        boolean rollIntegerOnly  = true;  // 롤 정수 단위 강제(기본 Y)
        int     rollMinQty       = 1;     // 분할 시 한 차량 최소 롤 수
        // ── 판지 최대높이 차량연동 여부 ──
        //  Y = MAX_BOARD_HEIGHT_M/BOARD_HEIGHT_MAX_M 을 차량 톤수별 가용높이와 min() 연동
        boolean boardHeightVehLink = true; // 판지 최대높이 차량연동(기본 Y)
        // ── 판지 최대 적재 단수 (BOARD_MAX_STACK_TIER) ──
        //  원지의 MAX_ROLL_STACK_TIER 에 대응. 0 = 제한없음(높이 상한까지 적층).
        //  >0 = 판지 3D 적층 단수를 이 값 이하로 제한(높이 상한과 함께 min 적용).
        int boardMaxStack = 0; // 판지 최대 적재 단수(0=제한없음)
        // ── 개별 SKU 최대 중량(kg) (MAX_WEIGHT_KG) ──
        //  0 = 제한없음. >0 = 개별 아이템 중량이 이 값을 초과하면 경고 노트.
        double  maxWeightKg = 0.0;
        // ── HL 전용: 자동설정PLT 배차 사용유무 (HL_AUTOPLT_YN) ──
        //  Y = HL 자동배차 시 납품처관리 [자동설정PLT](PLT당 개수) 기준으로 납품처별 배차 적용.
        //      (AUTO_PLT 미선택 납품처는 미적용 — 기존 방식)
        //  N(기본) = 미적용. ※HL 스코프에서만 의미. PS 배차는 이 값을 참조하지 않음.
        boolean hlAutoPltYn = false;
    }

    // ════════════════════════════════════════════════════════════════
    //  3D 물리검증 엔진
    //
    //  ■ 원지(원통형 블록)
    //    - 단위 블록: 직경 D(mm) × 너비 W(mm) 의 원통
    //    - 차량 적재함 길이(L_car) 방향으로 원통 축 배치
    //    - 바닥 행 배치: 차량 너비(W_car)에 직경 D 기준 열(col) 수 = floor(W_car / D)
    //    - 단수(tier): floor(가용 높이 / D) 단까지 적층
    //    - 복수 SKU: 직경이 다른 롤은 같은 레이어에 혼재 불가 → 각 직경 그룹을 독립 레이어로 계획
    //    - 검증: 전체 롤 수 ≤ Σ(각 레이어의 tier × col × 바닥 점유 행 수)
    //
    //  ■ 판지(직육면체 블록)
    //    - 단위 블록: W(mm) × L(mm) × H(mm) (번들 1묶음 기준)
    //    - 차량 바닥(W_car × L_car)에 블록을 그리디 Shelf 배치
    //    - Shelf = 바닥에서 특정 Y(길이방향) 구간까지 채운 열
    //    - 블록 배치 시 회전 허용(W/L 교환): 차량 너비에 최적으로 맞는 방향 선택
    //    - 높이 누적: 같은 Shelf 내 블록의 최대 H = 해당 Shelf 점유 높이
    //    - 검증: 모든 번들 배치 후 Shelf 총 높이 ≤ 차량 가용 높이
    // ════════════════════════════════════════════════════════════════

    // ── 원지(원통) 3D 검증 결과 VO ───────────────────────────────────
    private static class RollPhysics3D {
        boolean fits;           // 차량에 물리적으로 적재 가능한가 (길이 AND 높이 모두 충족)
        boolean lengthOver;     // Y축(길이) 점유 초과 여부
        boolean heightOver;     // Z축(높이) 적재높이 상한 초과 여부  ← [A안 추가]
        double  heightCapM;     // 적용된 높이 상한(m) = min(차량유효높이, ROLL_MAX_HEIGHT_M)
        int     totalRolls;     // 검증 대상 총 롤 수
        int     maxCapacity;    // 해당 차량의 최대 수용 롤 수 (3D 기준)
        double  usedFloorRatio; // 바닥 점유율 (%)
        double  usedLengthM;    // 바닥 점유 길이 (m)
        double  stackHeightM;   // 최고 단 높이 (m)
        String  summary;        // 요약 메시지
        List<String> layerNotes = new ArrayList<>(); // 레이어별 배치 상세
        // ── 프런트 적재 시각화(_lvComputePlacement)와 동일 배치를 위한 레이아웃 정보 ──
        //  각 직경 레이어별: 열수(cols)/지그재그(zz)/1단수량(tier1Count)/단수(maxTiers)/
        //  가로폭(footMm)/높이(widthMm)/직경(diamMm)/총롤수(rolls)
        List<Map<String, Object>> rollLayout = new ArrayList<>();

        static RollPhysics3D fail(String reason) {
            RollPhysics3D r = new RollPhysics3D();
            r.fits = false; r.summary = reason; return r;
        }
    }

    // ── 판지(직육면체) 3D 검증 결과 VO ──────────────────────────────
    private static class BoardPhysics3D {
        boolean fits;           // 차량에 물리적으로 적재 가능한가
        int     totalBundles;   // 검증 대상 총 번들 수
        double  usedFloorRatio; // 바닥 점유율 (%)
        double  usedLengthM;    // 바닥 점유 길이 (m)
        double  maxHeightM;     // 최고 Shelf 높이 (m)
        double  usedVolM3;      // 적재 물품 총 체적 (m³)
        String  summary;        // 요약 메시지
        List<String> shelfNotes = new ArrayList<>();

        static BoardPhysics3D fail(String reason) {
            BoardPhysics3D r = new BoardPhysics3D();
            r.fits = false; r.summary = reason; return r;
        }
    }

    /**
     * [전역] 중량 우선 앞쪽 적재(LOAD_HEAVY_FRONT_YN) — (A)안: 납품처 블록 보존 + 블록 내부 중량 내림차순.
     *
     *  입력 items 의 "DPTNKY(납품처) 최초 등장 순서"를 납품처 블록 순서(1차 키)로 그대로 보존하고,
     *  각 납품처 블록 내부에서만 중량(KG) 내림차순으로 정렬한 새 리스트를 반환한다.
     *  → GROUP_BY_PTNR_YN 등 상위 정렬이 만든 납품처 블록 순서를 깨지 않으면서,
     *    같은 납품처 품목들 중 중량이 큰 것이 진행방향(Y축) 앞쪽에 오도록 한다.
     *    (동적배차 시 납품처가 다른데 중량이 크다고 무조건 앞쪽으로 당기지 않음 — 블록을 넘지 않음)
     *
     *  ※ 원본 리스트를 변형하지 않고 새 리스트를 반환하므로 호출측 데이터(배차 확정 등)에 영향 없음.
     *  ※ 중량 산정: 원지=itemRollKg(단중×개수), 판지(비원지)=KG_WEIGHT→GRSWGT fallback. 동일중량은 입력순서 유지(안정정렬).
     */
    private List<Map<String, Object>> sortHeavyFrontWithinPtnr(
            List<Map<String, Object>> items, Map<String, SkuInfo> skumaMap, ConstraintParams cp) {
        if (items == null || items.size() <= 1) return items;
        // 1) DPTNKY 최초 등장 순서 → 블록 순서(1차 키) 보존
        Map<String, Integer> ptnrOrder = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            String dk = str(it.get("DPTNKY"));
            if (!ptnrOrder.containsKey(dk)) ptnrOrder.put(dk, ptnrOrder.size());
        }
        // 2) 안정정렬: (납품처 블록 순서 asc) → (블록 내 중량 desc). 동일 조건은 원래 입력순서 유지.
        List<Map<String, Object>> out = new ArrayList<>(items);
        out.sort(Comparator
                .<Map<String, Object>>comparingInt(it -> ptnrOrder.getOrDefault(str(it.get("DPTNKY")), Integer.MAX_VALUE))
                .thenComparing(Comparator.comparingDouble(
                        (Map<String, Object> it) -> heavyKgForSort(it, skumaMap, cp)).reversed()));
        return out;
    }

    /** 중량 우선 정렬용 품목 중량(KG): 원지=itemRollKg, 비원지(판지)=KG_WEIGHT→GRSWGT fallback. */
    private double heavyKgForSort(Map<String, Object> it, Map<String, SkuInfo> skumaMap, ConstraintParams cp) {
        if (isRollItem(it)) return itemRollKg(it, skumaMap, cp.rollSingleKg);
        double kg = dbl(it.get("KG_WEIGHT"));
        if (kg <= 0) kg = dbl(it.get("GRSWGT"));
        return kg;
    }

    /**
     * 원지(원통형) 3D 물리검증
     *
     * @param items      원지 아이템 목록 (각 아이템에 SKUKEY, QTSHPO, KG_WEIGHT, WIDTH_MM 포함)
     * @param skumaMap   SKU 마스터 (GRSWGT, wMm 참조)
     * @param vi         배차 대상 차량 정보
     * @param cp         제약 파라미터 (maxStack, rollSingleKg)
     */
    private RollPhysics3D verifyRolls3D(List<Map<String, Object>> items,
                                         Map<String, SkuInfo> skumaMap,
                                         VehInfo vi, ConstraintParams cp,
                                         InchMaps inchMaps, String cartype) {
        double carWmm = vi.widthM  * 1000.0;   // 차량 너비 (mm)
        double carLmm = vi.lengthM * 1000.0;   // 차량 길이 (mm)
        // ── 원지 다단 적재 최고높이 = 차량 톤수별 가용높이(effectiveHeightM) ──
        //  ROLL_MAX_HEIGHT_M(원지 다단 적재높이)이 설정되어 있으면 차량 가용높이와
        //  min() 연동 → 실제 자동배차 단수(tier) 계산 시 이 상한 내로 제한.
        double carHmm = vi.effectiveHeightM * 1000.0; // 차량 가용 높이 (mm)
        double heightCapMm = carHmm;
        if (cp.rollMaxHeightM > 0) {
            heightCapMm = Math.min(carHmm, cp.rollMaxHeightM * 1000.0);
        }

        if (carWmm <= 0 || carLmm <= 0 || heightCapMm <= 0)
            return RollPhysics3D.fail("차량 치수 정보 없음 — 3D검증 스킵");

        // 롤은 세워 싣는다. 바닥 배치 간격은 출고예정정보의 실제 너비(12인치 1500mm 등)다.
        List<RollUnit> units = rollUnits(items, skumaMap, cp, inchMaps, cartype);
        if (units.isEmpty()) return RollPhysics3D.fail("원통형 롤 없음");
        int totalRolls = units.size();
        RollPhysics3D result = new RollPhysics3D();
        result.totalRolls = totalRolls;

        final double gapMm = cp.rollTierGapM() * 1000.0;
        RollPlan plan = planRolls(units, carWmm, heightCapMm, gapMm, cp.maxStack, 2, false);
        int capTiers = plan.tiers();
        boolean capacityOver = plan.over;
        double usedLengthMm  = plan.lengthMm;

        // ── [단수 최소화] ROLL_STACK_MINIMIZE_YN=Y: 길이·정원 안에 들어오는 가장 낮은 단수로 배치 ──
        //  적재 가능 판정은 최대 단수 기준 그대로 두고, 표시·높이에만 낮춘 단수를 쓴다.
        RollPlan placed = plan;
        if (cp.rollStackMinimize && !plan.over) {
            for (int t = 1; t < capTiers; t++) {
                RollPlan low = planRolls(units, carWmm, heightCapMm, gapMm, t, 2, false);
                if (low.over || low.lengthMm > carLmm + 0.5) continue;
                placed = low;
                result.layerNotes.add(String.format(
                    "[3D-원지(단수최소화)] 롤%d개를 %d단 → %d단으로 낮춰도 적재함 길이 안에 들어옴", totalRolls, capTiers, t));
                break;
            }
        }
        int placeTiers = placed.tiers();
        result.stackHeightM = placed.heightMm() / 1000.0;
        int totalCap = plan.columns.size() * capTiers;

        // ── 인치·평량별 배치 정보(노트 + 화면 전달) ──
        Map<String, List<RollUnit>> byKind = new LinkedHashMap<>();
        for (RollUnit u : units) byKind.computeIfAbsent(u.kind() + "|" + u.footMm(), k -> new ArrayList<>()).add(u);
        for (List<RollUnit> l : byKind.values()) {
            RollUnit u = l.get(0);
            double hAvg = l.stream().mapToDouble(RollUnit::heightMm).average().orElse(0);
            double[] pt = rollPattern(u.footMm(), carWmm);
            int slots = rollSlots(u.footMm(), carWmm, carLmm);
            result.layerNotes.add(String.format(
                "[3D-원지(세워적재)] %s 너비%.0fmm/평균높이%.0fmm: 롤%d개 / 1단 최대 %d롤(차량유형관리 등록 %s) / %s",
                u.kind(), u.footMm(), hAvg, l.size(),
                slots, u.tier1() > 0 ? u.tier1() + "롤" : "없음",
                pt[1] == 1 ? "2열 지그재그(2면 맞닿음)" : pt[1] == 2 ? "2열 지그재그(1면 맞닿음)" : (int) pt[0] + "열 평행"));
            Map<String, Object> lo = new LinkedHashMap<>();
            lo.put("diam_mm",     round2(l.stream().mapToDouble(RollUnit::diamMm).average().orElse(0)));
            lo.put("foot_mm",     round2(u.footMm()));
            lo.put("width_mm",    round2(hAvg));
            lo.put("cols",        (int) pt[0]);
            lo.put("zigzag",      pt[1] > 0);
            lo.put("max_tiers",   placeTiers);
            lo.put("tier_pallet_mm", cp.rollTierPallet ? round2(gapMm) : 0); // 단 사이 목재 파렛트 두께(0=없음)
            lo.put("tier1_count", slots);       // 이 차 1단에 실제로 놓이는 롤 수
            lo.put("use_inch",    slots > 0);
            lo.put("rolls",       l.size());
            lo.put("inch",        u.kind().substring(0, u.kind().indexOf('/')));
            lo.put("grm_cond",    u.kind().substring(u.kind().indexOf('/') + 1));
            result.rollLayout.add(lo);
        }
        result.layerNotes.add(String.format("[3D-원지(세워적재)] 바닥 %d자리 × 최대 %d단(실배치 %d단), Y축점유 %.0fmm%s",
            plan.columns.size(), capTiers, placeTiers, usedLengthMm, plan.over ? " → 롤 너비가 차폭 초과" : ""));
        if (cp.rollTierPallet && placeTiers > 1) {
            result.layerNotes.add(String.format(
                "[3D-원지-단사이파렛트] %d단 적재 기준 단 사이 목재 파렛트 %.0fcm × %d층 추가 → 적재높이 %.2fm",
                placeTiers, gapMm / 10.0, placeTiers - 1, result.stackHeightM));
        }

        result.maxCapacity  = totalCap;
        result.usedLengthM  = usedLengthMm / 1000.0;
        result.usedFloorRatio = carLmm > 0 ? Math.min(100.0, usedLengthMm / carLmm * 100.0) : 0.0;
        // 길이는 적재함을 넘을 수 없다. 여유는 Dead Space 허용 비율(ROLL_3D_DEAD_SPACE_PCT)로 설정한 만큼만 준다.
        double rollMargin = 1.02 + (cp.rollDeadSpacePct / 100.0);
        // ── [A안] 적재 가능 판정 = 길이(Y축) AND 높이(Z축) 모두 충족 ──────────────
        //  (기존) fits = 길이만 검사 → 원지 다단 높이가 차량 유효높이/ROLL_MAX_HEIGHT_M 을
        //         초과해도 '적재가능'으로 통과되어 과높이 배차가 발생했다(판지엔 있던 검사가
        //         원지엔 누락). → 판지 verifyBoards3D 와 동일하게 높이 초과도 fits 에 반영.
        //  높이 상한(heightCapMm) = min(차량 유효높이, ROLL_MAX_HEIGHT_M×1000).
        //  적재높이(stackHeightM) 가 상한×여유마진 을 넘으면 heightOver=true → 적재불가.
        result.heightCapM  = heightCapMm / 1000.0;
        result.lengthOver  = capacityOver || usedLengthMm > carLmm * (1.0 + cp.rollDeadSpacePct / 100.0) + 0.5;
        result.heightOver  = (result.stackHeightM * 1000.0 > heightCapMm * rollMargin);
        result.fits        = !result.lengthOver && !result.heightOver;

        String overReason = result.fits ? "OK"
            : (result.lengthOver && result.heightOver) ? "OVERFLOW(길이+높이초과)"
            : result.heightOver ? "OVERFLOW(높이초과)"
            : "OVERFLOW(길이초과)";
        result.summary = String.format(
            "[3D-원지검증] %s / 총%d롤 / Y축점유%.0fmm/%.0fmm(%.0f%%) / 최고단높이%.2fm(상한%.2fm) / %s",
            result.fits ? "적재가능" : "적재불가(차량업그레이드필요)",
            totalRolls, usedLengthMm, carLmm, result.usedFloorRatio,
            result.stackHeightM, heightCapMm / 1000.0, overReason);
        // 높이 초과인 경우 레이어 노트에 명시적 사유 추가(배차 결과 노트로 노출됨).
        if (result.heightOver) {
            result.layerNotes.add(String.format(
                "[3D-원지-높이초과] 원지 적재높이 %.2fm > 적재가능높이 상한 %.2fm "
                + "(차량 유효높이/ROLL_MAX_HEIGHT_M 기준) — 단수 축소 또는 차량 상향 필요",
                result.stackHeightM, heightCapMm / 1000.0));
        }
        return result;
    }

    // ════════════════════════════════════════════════════════════════
    //  [보완된 옵션A] 분할 단계 3D 실수용량 측정 헬퍼
    //  - 분할(chunkRolls) 상한을 '1단 정원(maxRc)' 대신 '다단+길이(Y축)까지
    //    반영한 실제 3D 수용 롤수'로 넓히기 위한 보조 메서드.
    //  - 추정식 재구현 대신 실제 검증기(verifyRolls3D)를 그대로 호출해
    //    3D 판정과 100% 일치시킨다(과분할/과적 괴리 제거).
    // ════════════════════════════════════════════════════════════════

    /**
     * 차량 유효높이가 허용하는 원지 적재 단수(effStack) 계산.
     *  effStack = min(maxStack, floor((유효높이 + 단간격) / (원지폭 + 단간격)))  (최소 1단)
     *  — 사용자 요구: 단수(최대 MAX_ROLL_STACK_TIER) 반영하되 '물리검증 시 차량 높이 이하로만'.
     *  분할단계와 빈패킹(정원 상한)에서 동일 기준을 쓰기 위한 공용 헬퍼.
     */
    private int rollEffStack(String cartype, Map<String, Object> it, String sk,
                             Map<String, SkuInfo> skumaMap, Map<String, VehInfo> vehInfo,
                             ConstraintParams cp, String forkliftYn) {
        double rollWm = rollWidthMm(it, skumaMap, sk) / 1000.0;
        double effH   = rollEffH(cartype, forkliftYn, vehInfo, cp);
        if (cp.rollMaxHeightM > 0) effH = Math.min(effH, cp.rollMaxHeightM);
        return cp.rollTiersWithin(effH, rollWm);
    }

    /**
     * 주어진 원지 아이템(it)을 'rolls 개'로 구성한 가상 아이템을 만들어
     * 지정 차량(cartype)에 3D로 적재 가능한지(fits) 검증한다.
     * (verifyRolls3D 를 분할 단계에서 재사용하기 위한 래퍼)
     */
    private boolean rolls3DFitsOnCar(Map<String, Object> baseItem, int rolls, double perRollKg,
                                      String cartype, Map<String, VehInfo> vehInfo,
                                      ConstraintParams cp, InchMaps inchMaps,
                                      Map<String, SkuInfo> skumaMap) {
        if (rolls <= 0) return true;
        VehInfo vi = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
        if (vi == VehInfo.EMPTY || vi.lengthM <= 0 || vi.widthM <= 0) return true; // 치수불명 → 3D 스킵(기존 동작 유지)
        Map<String, Object> probe = new HashMap<>(baseItem);
        // UOMKEY='R' + QTSHPO=롤수 로 구성 → itemRollCount 가 정확히 rolls 를 반환하도록.
        probe.put("UOMKEY", "R");
        probe.put("QTSHPO", (double) rolls);
        probe.put("KG_WEIGHT", round4(rolls * perRollKg));
        RollPhysics3D rp = verifyRolls3D(java.util.Collections.singletonList(probe),
                skumaMap, vi, cp, inchMaps, cartype);
        return rp.fits;
    }

    /**
     * 지정 차량(cartype)에 이 원지 아이템이 '중량·3D(길이+높이) 모두' 담기는
     * 최대 롤수를 이분탐색으로 측정한다. (1..hiCap 범위, 중량한도 선적용)
     *  - roll3dCheck=N 이면 3D 검증을 건너뛰고 중량 기준 상한만 반환.
     *  - 담을 수 있는 롤이 하나도 없으면 0 반환(호출측에서 1롤 보장 처리).
     */
    private int maxRollsFitOnCar(Map<String, Object> baseItem, int hiCap, double perRollKg,
                                  String cartype, Map<String, VehInfo> vehInfo,
                                  ConstraintParams cp, InchMaps inchMaps,
                                  Map<String, SkuInfo> skumaMap) {
        if (hiCap <= 0) return 0;
        // 1) 중량 한도 선적용
        VehInfo vi = vehInfo.getOrDefault(cartype, VehInfo.EMPTY);
        double cap = vi.loadKg > 0 ? vi.loadKg : 99_999_999.0;
        int byKg = perRollKg > 0 ? (int) Math.floor(cap / perRollKg) : hiCap;
        int hi = Math.min(hiCap, Math.max(0, byKg));
        if (hi <= 0) return 0;
        // 2) 3D 비활성 시 중량 기준 상한 그대로
        if (!cp.roll3dCheck) return hi;
        // 3) 이분탐색: fits(mid) 를 만족하는 최대값
        int lo = 1, best = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (rolls3DFitsOnCar(baseItem, mid, perRollKg, cartype, vehInfo, cp, inchMaps, skumaMap)) {
                best = mid; lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    /** 롤 1개. kind=인치/평량, tier1=차량유형관리 1단 등록수량(0=미등록, 안내용), footMm=실제 너비(바닥 배치 간격),
     *  diamMm=중량 역산 지름(참고), rank=적재 순서, ptnr=납품처 */
    private record RollUnit(double heightMm, String kind, int tier1, double footMm,
                            double diamMm, int rank, String ptnr, Map<String, Object> item) {}

    /** 바닥 한 자리에 쌓은 롤 묶음(아래부터). x·y 는 적재함 좌측 앞 기준 외접 사각형의 모서리(mm). */
    private static class RollColumn {
        final List<RollUnit> rolls = new ArrayList<>();
        double heightMm, pitchMm, x, y;
        int rank = Integer.MAX_VALUE;
        boolean zigzag;
        RollUnit bottom() { return rolls.get(0); }
        void add(RollUnit r, double gapMm) {
            heightMm += (rolls.isEmpty() ? 0 : gapMm) + r.heightMm();
            rolls.add(r);
            pitchMm = Math.max(pitchMm, r.footMm());
            rank    = Math.min(rank, r.rank());
        }
    }

    /** 원지 바닥 배치 결과 */
    private static class RollPlan {
        List<RollColumn> columns = new ArrayList<>();
        double lengthMm;
        boolean over;      // 롤 너비가 차폭 초과
        int    tiers()    { return columns.stream().mapToInt(c -> c.rolls.size()).max().orElse(1); }
        double heightMm() { return columns.stream().mapToDouble(c -> c.heightMm).max().orElse(0); }
    }

    /** 원지 품목 → 롤 목록. 납품처 순서를 지키고, LOAD_HEAVY_FRONT_YN=Y 이면 그 안에서 무거운 품목이 먼저다. */
    private List<RollUnit> rollUnits(List<Map<String, Object>> items, Map<String, SkuInfo> skumaMap,
                                     ConstraintParams cp, InchMaps inchMaps, String cartype) {
        if (cp.loadHeavyFront) items = sortHeavyFrontWithinPtnr(items, skumaMap, cp);
        List<RollUnit> out = new ArrayList<>();
        int rank = 0;
        for (Map<String, Object> it : items) {
            String sk  = str(it.get("SKUKEY"));
            if (!isRoll(sk) && !"R".equals(str(it.get("UOMKEY")))) continue;
            // QTSHPO 는 중량(KG)일 수 있으므로 롤 수는 itemRollCount 로만 구한다.
            int qty = Math.max(1, itemRollCount(it, skumaMap, cp.rollSingleKg));

            // 세운 높이(mm): TMS_SHPDI.WIDTH_MM → SKUMA → SKUKEY
            double hMm = dbl(it.get("WIDTH_MM"));
            if (hMm <= 0) hMm = skumaMap.getOrDefault(sk, new SkuInfo()).wMm;
            if (hMm <= 0) {
                int[] dims = parseSkyueyDims(sk);
                if (dims != null) hMm = dims[1];
            }
            if (hMm <= 0) hMm = 1000.0;

            Double d = calcRollDiameter(itemRollKg(it, skumaMap, cp.rollSingleKg) / qty, sk);
            double diamMm = d != null && d > 0 ? d : 800.0;
            double footMm = rollFootprintWidthMm(sk);
            if (footMm <= 0) footMm = diamMm;

            String inch = getInch(sk), grm = getGrm(sk);
            int tier1 = 0;
            if (inchMaps != null && cartype != null) {
                Map<String, Map<String, Integer>> im = "12인치".equals(inch) ? inchMaps.inch12
                                                     : "3인치".equals(inch) ? inchMaps.inch3 : Collections.emptyMap();
                tier1 = im.getOrDefault(cartype, Collections.emptyMap()).getOrDefault(grm, 0);
            }
            for (int i = 0; i < qty; i++)
                out.add(new RollUnit(hMm, inch + "/" + grm, tier1, footMm, diamMm, rank, str(it.get("DPTNKY")), it));
            rank++;
        }
        return out;
    }

    /** 바닥 배치 방식 {열 수, 0=평행 / 1=지그재그 2면 맞닿음 / 2=지그재그 1면 맞닿음, 열 간격, 앞뒤 간격} */
    private double[] rollPattern(double d, double carWmm) {
        int[] p = planRollCols(d, carWmm);
        if (p[1] == 1) return new double[]{ p[0], 1, d * ROLL_ZZ_RATIO, d / 2.0 };
        if (p[1] == 2) { double dx = carWmm - d; return new double[]{ 2, 2, dx, Math.sqrt(d * d - dx * dx) }; }
        return new double[]{ p[0], 0, d, d };
    }

    /** 지름 d 인 롤이 빈 적재함 바닥에 놓이는 개수 */
    private int rollSlots(double d, double carWmm, double carLmm) {
        if (d > carWmm + 0.5 || d > carLmm + 0.5) return 0;
        double[] p = rollPattern(d, carWmm);
        return p[1] == 0 ? (int) p[0] * (int) ((carLmm + 0.5) / d) : 1 + (int) ((carLmm - d + 0.5) / p[3]);
    }

    /** 원지 바닥 배치. mode 0=적재 순서 그대로, 1=같은 간격끼리 모음(순서는 앞선 품목 기준), 2=가장 촘촘하게.
     *  byPtnr=true 이면 mode 0·1 에서 납품처끼리 구분한다(다른 납품처 롤을 한 자리에 쌓지 않는다). */
    private RollPlan planRolls(List<RollUnit> units, double carWmm, double capMm, double gapMm, int maxTiers,
                               int mode, boolean byPtnr) {
        Map<String, List<RollUnit>> grp = new LinkedHashMap<>();
        for (RollUnit u : units)
            grp.computeIfAbsent((mode < 2 && byPtnr ? u.ptnr() : "") + "|" + stackGroup(u), k -> new ArrayList<>()).add(u);
        List<RollColumn> cols = new ArrayList<>();
        for (List<RollUnit> l : grp.values()) cols.addAll(stackRolls(l, capMm, gapMm, maxTiers));
        cols.sort(Comparator.comparingInt((RollColumn c) -> c.rank));
        if (mode > 0) {
            Map<String, List<RollColumn>> runs = mode == 2 ? new TreeMap<>(Comparator.reverseOrder()) : new LinkedHashMap<>();
            for (RollColumn c : cols)
                runs.computeIfAbsent((mode == 1 && byPtnr ? c.bottom().ptnr() : "") + "|" + String.format("%09.2f", c.pitchMm),
                                     k -> new ArrayList<>()).add(c);
            if (mode == 1 && byPtnr) {        // 납품처 순서를 지키고 그 안에서만 모은다
                Map<String, List<RollColumn>> p = new LinkedHashMap<>();
                for (List<RollColumn> r : runs.values()) p.computeIfAbsent(r.get(0).bottom().ptnr(), k -> new ArrayList<>()).addAll(r);
                cols = p.values().stream().flatMap(List::stream).collect(Collectors.toList());
            } else cols = runs.values().stream().flatMap(List::stream).collect(Collectors.toList());
        }
        RollPlan plan = new RollPlan();
        plan.columns  = cols;
        plan.over     = cols.stream().anyMatch(c -> c.pitchMm > carWmm + 0.5);
        plan.lengthMm = placeColumns(cols, carWmm);
        return plan;
    }

    /** 기둥을 앞에서부터 놓고 차지한 길이(mm)를 돌려준다. 간격이 바뀌는 곳에서는 앞 롤에 맞닿을 때까지 당긴다. */
    private double placeColumns(List<RollColumn> cols, double carWmm) {
        double len = 0;
        for (int from = 0, to; from < cols.size(); from = to) {
            double d = cols.get(from).pitchMm;
            for (to = from + 1; to < cols.size() && Math.abs(cols.get(to).pitchMm - d) < 0.01; ) to++;
            double[] p = rollPattern(d, carWmm);
            double bestShift = Double.MAX_VALUE;
            boolean mirror = false;
            for (int m = 0; m < 2 && (m == 0 || from > 0); m++) {
                double shift = 0;
                for (int k = from; k < to; k++) {
                    double[] xy = rollSlot(k - from, d, p, carWmm, m == 1);
                    for (int o = 0; o < from; o++) {
                        RollColumn q = cols.get(o);
                        double r = (d + q.pitchMm) / 2, dx = Math.abs(xy[0] + d / 2 - q.x - q.pitchMm / 2);
                        if (dx < r) shift = Math.max(shift, q.y + q.pitchMm / 2 + Math.sqrt(r * r - dx * dx) - xy[1] - d / 2);
                    }
                }
                if (shift < bestShift - 0.5) { bestShift = shift; mirror = m == 1; }
            }
            for (int k = from; k < to; k++) {
                RollColumn c = cols.get(k);
                double[] xy = rollSlot(k - from, d, p, carWmm, mirror);
                c.x = xy[0]; c.y = xy[1] + bestShift; c.zigzag = p[1] > 0;
                len = Math.max(len, c.y + d);
            }
        }
        return len;
    }

    private static double[] rollSlot(int k, double d, double[] p, double carWmm, boolean mirror) {
        int cols = Math.max(1, (int) p[0]);
        double x = (k % cols) * p[2], y = p[1] > 0 ? k * p[3] : (k / cols) * d;
        return new double[]{ mirror ? carWmm - d - x : x, y };
    }

    /** 한 자리에 함께 쌓을 수 있는 롤끼리 묶는 값. 12인치는 너비 1500mm 위에 1400mm 를 올릴 수 있어 함께 묶는다. */
    private static String stackGroup(RollUnit u) {
        return u.kind().startsWith("12인치") ? "12인치" : String.valueOf(u.footMm());
    }

    /** 넓은 롤부터(좁은 롤 위에 넓은 롤을 올리지 않는다), 같은 너비면 높은 롤부터, 높이가 가장 꽉 차는 자리에 올린다.
     *  올릴 자리가 없으면 새 자리를 쓴다. */
    private static List<RollColumn> stackRolls(List<RollUnit> rolls, double capMm, double gapMm, int maxTiers) {
        List<RollUnit> sorted = new ArrayList<>(rolls);
        sorted.sort(Comparator.comparingDouble((RollUnit r) -> -r.footMm()).thenComparingDouble(r -> -r.heightMm())
            .thenComparing(RollUnit::kind).thenComparingInt(RollUnit::rank));
        List<RollColumn> cols = new ArrayList<>();
        for (RollUnit r : sorted) {
            RollColumn best = null;
            for (RollColumn c : cols) {
                if (c.rolls.size() < maxTiers && c.heightMm + gapMm + r.heightMm() <= capMm + 0.5
                    && (best == null || c.heightMm > best.heightMm)) best = c;
            }
            if (best == null) { best = new RollColumn(); cols.add(best); }
            best.add(r, gapMm);
        }
        return cols;
    }

    /**
     * 판지(직육면체) 3D 물리검증 — Shelf 배치 알고리즘
     *
     * 차량 적재함: 너비(X=W_car) × 길이(Y=L_car) × 높이(Z=H_car)
     * 각 번들 블록: w × l × h (mm)
     *   w, l: SKUMA.ASKL04/05 또는 SKUKEY 파싱, 회전 허용(w↔l)
     *   h   : calcBoardHeight() — gsm/밀도/매수 기반 역산
     *
     * Shelf 배치:
     *   - 현재 Shelf의 Y 좌표부터 블록 l 만큼 전진
     *   - 해당 Shelf 내 X 방향으로 블록 w 씩 채움
     *   - Shelf 너비(X) 초과 → 다음 Shelf 행으로 이동 (Y 좌표 += l)
     *   - Shelf 총 높이(Z) = 해당 Shelf 내 블록 최대 h
     *   - 모든 Shelf의 최대 Z > H_car → 배치 불가 (차량 업그레이드 필요)
     */
    private BoardPhysics3D verifyBoards3D(List<Map<String, Object>> items,
                                           Map<String, SkuInfo> skumaMap,
                                           VehInfo vi, ConstraintParams cp) {
        return verifyBoards3D(items, skumaMap, vi, cp, null);
    }

    /** forkliftYn 오버로드 — 판지 파레트 차감(BOARD_PALLET_*)을 유효높이에 반영. */
    private BoardPhysics3D verifyBoards3D(List<Map<String, Object>> items,
                                           Map<String, SkuInfo> skumaMap,
                                           VehInfo vi, ConstraintParams cp, String forkliftYn) {
        double carWmm = vi.widthM  * 1000.0;
        double carLmm = vi.lengthM * 1000.0;
        double heightCapMm = boardCapMm(vi, cp, forkliftYn);

        if (carWmm <= 0 || carLmm <= 0 || heightCapMm <= 0)
            return BoardPhysics3D.fail("차량 치수 정보 없음 — 3D검증 스킵");

        BoardBlocks bb = boardBlocks(items, skumaMap, cp);
        int totalBundles = bb.totalBundles;
        if (totalBundles == 0) return BoardPhysics3D.fail("판지 번들 없음");

        BoardPhysics3D result = new BoardPhysics3D();
        result.totalBundles = totalBundles;
        result.usedVolM3    = bb.totalVolMm3 / 1e9;

        // ── 바닥 자리(단·속 적층 단위)로 나눠 적재함에 놓는다 ──
        List<BoardCell> cells = boardCells(mergeSok(bb.blocks, cp), cp, heightCapMm);
        double maxZ      = cells.stream().mapToDouble(c -> c.hMm).max().orElse(0);  // 실제 최고 적층 높이
        boolean overflow = false;
        for (Iterator<BoardCell> ci = cells.iterator(); ci.hasNext(); ) {
            BoardCell c = ci.next();
            if (Math.min(c.wMm, c.lMm) <= carWmm + 0.5) continue;
            result.shelfNotes.add(String.format("[3D-판지] %s 번들크기(%.0f×%.0fmm)가 차량너비(%.0fmm) 초과 → 수동검토",
                c.stack.get(0).blk().skukey, c.wMm, c.lMm, carWmm));
            overflow = true;
            ci.remove();
        }
        double usedLenMm = placeCells(cells, carWmm, true);
        if (usedLenMm > carLmm + 0.5) {
            overflow = true;
            result.shelfNotes.add(String.format("[3D-판지] Y축 점유 초과(%.0fmm > 차량길이%.0fmm) → 수용불가", usedLenMm, carLmm));
        }

        result.maxHeightM = maxZ / 1000.0;
        result.usedFloorRatio = carLmm > 0 ? Math.min(100.0, usedLenMm / carLmm * 100.0) : 0.0;
        result.usedLengthM    = usedLenMm / 1000.0;

        // 높이 초과 여부 — Dead Space 허용 비율(BOARD_3D_DEAD_SPACE_PCT) 반영
        //  적층 높이(maxZ)는 heightCapMm 상한 내에서 산출되므로 통상 초과 없음.
        double boardMargin = 1.02 + (cp.boardDeadSpacePct / 100.0);
        if (maxZ > heightCapMm * boardMargin) overflow = true;

        result.fits = !overflow;
        result.summary = String.format(
            "[3D-판지검증] %s / 총%d번들 / Y축점유%.0fmm/%.0fmm / 최고높이%.2fm/%.2fm(상한%.2fm) / 바닥점유%.0f%% / %s",
            result.fits ? "적재가능" : "적재불가(차량업그레이드필요)",
            totalBundles, usedLenMm, carLmm,
            result.maxHeightM, vi.effectiveHeightM, heightCapMm / 1000.0,
            result.usedFloorRatio, result.fits ? "OK" : "OVERFLOW");
        return result;
    }

    /** 판지 적재 최고높이(mm) = 차량 가용높이. MAX_BOARD_HEIGHT_M 이 있으면 차량연동 여부에 따라 함께 적용하고,
     *  BOARD_PALLET_APPLY_YN=Y·지게차 미보유면 파렛트 두께를 뺀다. */
    private double boardCapMm(VehInfo vi, ConstraintParams cp, String forkliftYn) {
        double carHmm = vi.effectiveHeightM * 1000.0;
        if (forkliftYn != null && cp.boardPalletApply && !"Y".equals(forkliftYn)) {
            double be = Math.max(0, vi.heightM - cp.boardPalletDeductM);
            if (be > 0) carHmm = be * 1000.0;
        }
        if (cp.maxBoardHeightM <= 0) return carHmm;
        double cfgMm = cp.maxBoardHeightM * 1000.0;
        return cp.boardHeightVehLink ? Math.min(carHmm, cfgMm) : cfgMm;
    }

    /** 판지 품목 → 단(파렛트)·속 블록. rank 는 입력 순서(적재 순서)다. */
    private BoardBlocks boardBlocks(List<Map<String, Object>> items, Map<String, SkuInfo> skumaMap, ConstraintParams cp) {
        // ── 1. 아이템별 번들 블록 추출 ────────────────────────────────
        //  [이슈3] 적재 단위를 "단(파렛트) + 속(SOK)" 로 통일 (프런트 _lvComputePlacement 동일).
        //   · 기존 버그: 번들을 GRSWGT(1연 단중) 기준으로 과도하게 잘게(수십~수백 번들) 생성 →
        //     각 번들 높이가 1연 수준으로 얇아, Shelf 배치에서 X/Y 바닥으로 넓게 펼쳐져
        //     바닥점유가 비정상적으로 커지고(캡쳐 78%) 속이 적층되지 않는 것처럼 보임.
        //   · 개선: 출고예정정보 PLT_PER_UNIT(1PLT당 연수)·SOK_PER_R(1R당 속) 기준으로
        //     '온전 파렛트(단)' 와 '잔여 속(SOK)' 두 종류 블록만 생성 → 번들 수 급감,
        //     각 블록이 제 높이(1단/1속)를 가져 Z축 적층이 정상 동작(펼침 방지).
        //   · SKUKEY 끝자리 'A'(속포장)+메타 완비일 때만 단/속 분리, 그 외('B'벌크/메타미비)는
        //     기존처럼 파렛트(단) 단위로만 적층 → PS 기존 동작 무영향.
        BoardBlocks out = new BoardBlocks();
        int rank = -1;

        // ── [판지 합짐] 1단 판지 기준 바닥면적(mm²) 집계 — 합짐 면적비율(BOARD_INNER_SIZE_RATIO) 기준 ──
        //  요구사항(Q4): "판지 파렛트 1단의 바닥 면적(가로×세로)" 을 기준으로, 합짐 속포장의
        //  바닥면적이 (기준면적 × 허용비율%) 이내여야 합짐 허용. 기준면적 = 단(PLT) 블록들의 최대 바닥면적.
        double maxDanAreaMm2 = 0.0;
        // 합짐 적용 품목(품목코드) 집계 — 최대 품목수(BOARD_INNER_MAX_ITEMS) 제한용
        java.util.Set<String> innerStackSkus = new java.util.LinkedHashSet<>();
        List<String> boardInnerNotes = new ArrayList<>();

        for (Map<String, Object> it : items) {
            rank++;
            String sk = str(it.get("SKUKEY"));
            SkuInfo sm = skumaMap.getOrDefault(sk, new SkuInfo());

            // 치수 추출: SKUMA.ASKL04(W), ASKL05(L) → fallback: SKUKEY 파싱
            double wMm = sm.wMm > 0 ? sm.wMm : 0;
            double lMm = sm.lMm > 0 ? sm.lMm : 0;
            if (wMm <= 0 || lMm <= 0) {
                int[] bd = parseBoardDims(sk);
                if (bd != null) { wMm = bd[0]; lMm = bd[1]; }
            }
            // 출고예정정보 WIDTH_MM, LENGTH 필드로 보완 (TMS_SHPDI 컬럼)
            if (wMm <= 0) { double v = dbl(it.get("WIDTH_MM")); if (v > 0) wMm = v; }
            if (lMm <= 0) { double v = dbl(it.get("LENGTH"));   if (v > 0) lMm = v; }
            if (wMm <= 0) wMm = 1000.0;
            if (lMm <= 0) lMm = 1000.0;

            double hCapMm = cp.maxBoardHeightM > 0 ? cp.maxBoardHeightM * 1000.0 : Double.MAX_VALUE;

            // ── 적재 단위 산출(프런트 _lvComputePlacement §판지 적재 단위 산출 과 동일) ──
            String uom       = str(it.get("UOMKEY"));
            double qtyR      = dbl(it.get("QTSHPO"));                 // 연수(R)
            double grswgt    = sm.grswgt > 0 ? sm.grswgt : dbl(it.get("GRSWGT"));
            double totalKg   = boardKg(it, skumaMap);
            double pltPerUnit = dbl(it.get("PLT_PER_UNIT"));          // 1PLT당 연수
            double sokPerR    = dbl(it.get("SOK_PER_R"));             // 1R당 속(SOK)
            String lastCh     = sk.isEmpty() ? "" : sk.substring(sk.length() - 1).toUpperCase();
            boolean isInner   = "A".equals(lastCh);                   // 속포장(분할 허용)

            // fallback 연수: R 이면 qty, 아니면 총kg/단중
            double reamsFb    = "R".equals(uom) ? Math.round(qtyR)
                                                : Math.round(totalKg / Math.max(grswgt > 0 ? grswgt : 1.0, 1.0));
            // PLT(단) 개수 = CEIL(연수 / PLT당개수), 미조회 시 fallback
            int    pltCnt     = pltPerUnit > 0 ? (int) Math.ceil(qtyR / pltPerUnit - 1e-6)
                                               : (int) Math.max(1, reamsFb);
            double danUnitR   = pltPerUnit > 0 ? pltPerUnit : Math.max(1, qtyR);  // 1단당 연수

            // ── 1단(1PLT) 높이(mm) 산출 — 프런트 _lvComputePlacement 와 동일 산식 ──
            //  [버그] 기존: calcBoardHeight(이미 'grswgt 1묶음 전체' 높이) × danUnitR(1단당 연수)
            //         로 높이를 이중으로 부풀려(예: 1묶음높이×4연) hDanMm 이 차량높이를 초과,
            //         tiers=floor(heightCap/hDanMm)=1 이 되어 Z축 적층이 전혀 안 되고 번들을
            //         바닥에 전부 펼침 → Y축 과점유로 작은차 길이초과 → 과대차량 선정(적재율↓).
            //  [수정] 프런트와 동일하게 1PLT(1단) 높이를 TMS_THICKNESS(µm) 기반으로 직접 산출.
            //    1단높이(cm) = (연수 × 500매 × 두께µm) / PLT개수 / 10,000
            //    두께 미조회 시 fallback: 1연두께(gsm 기반) × 1단당 연수.
            double thicknessUm = dbl(it.get("THICKNESS"));           // TMS_THICKNESS(µm)
            int[]  bdims       = parseSkyueyDims(sk);
            int    gsm         = (bdims != null && bdims.length > 0 && bdims[0] > 0) ? bdims[0] : 300;
            //    PLT당 개수를 알면 1단에 실제로 쌓이는 연수(가득 찬 PLT=PLT당 개수, 1PLT 미만=납품연수)로 계산한다.
            double tierR = pltPerUnit > 0 ? Math.min(qtyR, pltPerUnit) : danUnitR;
            double onePltCm;
            if (thicknessUm > 0 && pltCnt > 0) {
                onePltCm = (pltPerUnit > 0 ? tierR : qtyR / pltCnt) * 500.0 * thicknessUm / 10000.0;
            } else {
                double oneReamCm = Math.max(gsm / 1_200_000.0 * 500.0, 0.02) * 100.0;  // 1연 두께(cm)
                onePltCm = (pltPerUnit > 0 ? tierR : Math.max(1.0, danUnitR)) * oneReamCm;
            }
            double hDanMm     = Math.max(1.0, onePltCm * 10.0);      // 1단 높이(mm)
            hDanMm            = Math.min(hDanMm, hCapMm);            // 상한 clamp

            // 단(파렛트) / 속(SOK) 개수 분리
            int danCount, sokCount;
            double hSokMm = hDanMm;
            if (isInner && pltPerUnit > 0 && sokPerR > 0) {
                danCount      = (int) Math.floor(qtyR / pltPerUnit + 1e-6);         // 온전 파렛트
                double remR   = qtyR - danCount * pltPerUnit;                // 잔여 연수
                sokCount      = remR > 1e-6 ? Math.max(1, (int) Math.round(remR * sokPerR)) : 0;
                double rPerSok = 1.0 / sokPerR;                              // 1속당 연수
                hSokMm        = Math.min(Math.max(1.0, hDanMm * (rPerSok / Math.max(1e-6, tierR))), hCapMm);
            } else {
                // 벌크 / 메타 미비 → 전량 단(파렛트)
                danCount = Math.max(1, pltCnt);
                sokCount = 0;
            }

            // 단(파렛트/PLT) 블록 — isPlt=true (BOARD_MAX_STACK_TIER 'PLT 단수' 제약 적용 대상)
            if (danCount > 0) {
                out.totalBundles += danCount;
                out.totalVolMm3  += wMm * lMm * hDanMm * danCount;
                out.blocks.add(new BoardBlock(wMm, lMm, hDanMm, danCount, sk, true).of(it, rank, str(it.get("DPTNKY"))));
                // 합짐 기준면적 집계: 단(PLT) 블록들의 최대 바닥면적을 '판지 1단 규격 면적'으로 사용
                double danArea = wMm * lMm;
                if (danArea > maxDanAreaMm2) maxDanAreaMm2 = danArea;
            }
            // 속(SOK) 블록 — isPlt=false (속포장은 PLT 단수 제약 미적용, 높이 상한까지 적층)
            if (sokCount > 0) {
                out.totalBundles += sokCount;
                out.totalVolMm3  += wMm * lMm * hSokMm * sokCount;
                BoardBlock sokBlock = new BoardBlock(wMm, lMm, hSokMm, sokCount, sk, false).of(it, rank, str(it.get("DPTNKY")));

                // ── [판지 합짐 판정] (BOARD_INNER_STACK_YN=Y) ───────────────────────────
                //  대상: 재고유형=판지 & 속포장(SKUKEY 끝자리 A) & "납품처 속포장 납품수량 < PLT당 개수"
                //        (= 온전 파렛트를 못 채운 잔여 속 → danCount 기준 remR 로 이미 분리됨)
                //  검증: ① 면적 — 속포장 바닥면적 ≤ 판지 1단 바닥면적 × (BOARD_INNER_SIZE_RATIO%)
                //        ② 품목수 — 누적 합짐 품목수(품목코드 기준) ≤ BOARD_INNER_MAX_ITEMS
                //  통과 시: 합짐(판지 1단 위 + 파레트 끼움) 플래그. 실패 시: 별도(바닥) 적재(기존 동작).
                if (cp.boardInnerStack && isInner && pltPerUnit > 0) {
                    boolean belowPlt = qtyR < pltPerUnit;   // 납품수량 < PLT당 개수(잔여 속)
                    double sokArea   = wMm * lMm;
                    boolean areaOk   = cp.boardInnerSizeRatio <= 0
                        || (maxDanAreaMm2 > 0 && sokArea <= maxDanAreaMm2 * (cp.boardInnerSizeRatio / 100.0));
                    boolean itemsOk  = cp.boardInnerMaxItems <= 0
                        || (innerStackSkus.contains(sk) || innerStackSkus.size() < cp.boardInnerMaxItems);
                    if (belowPlt && areaOk && itemsOk) {
                        sokBlock.isInnerStack = true;
                        innerStackSkus.add(sk);
                        boardInnerNotes.add(String.format(
                            "[판지합짐] %s 속포장 %d속 합짐(판지1단 위, 파레트 %.2fm) — 면적%.0f/%.0fmm²",
                            sk, sokCount, cp.boardPalletDeductM, sokArea, maxDanAreaMm2));
                    } else if (belowPlt) {
                        String why = !areaOk ? "면적초과" : (!itemsOk ? "품목수초과" : "조건불충족");
                        boardInnerNotes.add(String.format(
                            "[판지합짐-제외] %s 속포장 %s → 별도(바닥) 적재", sk, why));
                    }
                }
                out.blocks.add(sokBlock);
            }
        }
        return out;
    }

    // ── [속단위끼리 합짐] BOARD_SOK_STACK_YN=Y — ★신규★ (판지⑤ 속포장) ─────────────
        //  목적: 현재 속(SOK, isPlt=false) 블록은 품목마다 '각각' 바닥 셀을 차지해 서로 다른 속
        //        품목끼리는 다단으로 안 쌓이고 바닥에 펼쳐져 상단 공간이 낭비된다(캡처 상황).
        //        → 바닥면적이 비슷한 서로 다른 속 품목들을 '하나의 합성 블록'으로 묶어 같은 바닥
        //          셀에 다단으로 쌓아올려(= 합짐) 상단 공간을 활용, 바닥 점유를 줄인다.
        //  제약: ① boardSokMaxItems  — 한 합짐 스택에 묶을 속 품목(품목코드) 최대 수 (0=제한없음)
        //        ② boardSokSizeRatio — 묶을 속들의 바닥면적 편차가 '최대 바닥면적 × 비율%' 이내 (0=면적무관)
        //  안전: BOARD_INNER_* 합짐(판지 1단 위) 대상(isInnerStack=true) 블록은 제외 → 중복합짐 방지.
        //        boardSokStack=N(기본) 이면 이 블록 전처리를 건너뛰어 기존 동작 그대로 유지.
    private List<BoardBlock> mergeSok(List<BoardBlock> blocks, ConstraintParams cp) {
        if (cp.boardSokStack) {
            List<BoardBlock> sokCands = new ArrayList<>();   // 합짐 후보(속 블록)
            List<BoardBlock> others   = new ArrayList<>();   // 그 외(단 블록 + 합짐 제외 속)
            double maxSokArea = 0.0;
            for (BoardBlock b : blocks) {
                boolean sokCand = !b.isPlt && !b.isInnerStack && b.count > 0;
                if (sokCand) { sokCands.add(b); maxSokArea = Math.max(maxSokArea, b.wMm * b.lMm); }
                else others.add(b);
            }
            // 서로 다른 품목(SKUKEY)이 2종 이상일 때만 합짐 의미가 있음
            java.util.Set<String> distinctSok = new java.util.LinkedHashSet<>();
            for (BoardBlock b : sokCands) distinctSok.add(b.skukey);
            if (distinctSok.size() >= 2) {
                // 바닥면적 큰 순으로 정렬(큰 블록을 스택 바닥으로)
                sokCands.sort(Comparator.comparingDouble((BoardBlock b) -> -b.wMm * b.lMm)
                    .thenComparing(b -> b.skukey).thenComparingDouble(b -> -b.hMm * b.count));
                List<BoardBlock> merged = new ArrayList<>();
                boolean[] used = new boolean[sokCands.size()];
                for (int i = 0; i < sokCands.size(); i++) {
                    if (used[i]) continue;
                    BoardBlock base = sokCands.get(i);
                    used[i] = true;
                    double baseArea = base.wMm * base.lMm;
                    // 합성 블록 멤버 — 먼저 base
                    List<BoardBlock> members = new ArrayList<>();
                    java.util.Set<String> memSkus = new java.util.LinkedHashSet<>();
                    members.add(base);
                    memSkus.add(base.skukey);
                    // 같은 스택에 합칠 다른 품목 속 찾기(면적편차·품목수 제약)
                    for (int j = i + 1; j < sokCands.size(); j++) {
                        if (used[j]) continue;
                        BoardBlock cand = sokCands.get(j);
                        if (memSkus.contains(cand.skukey)) continue;  // 같은 품목은 base에 이미 포함(품목수 1로 집계)
                        // 품목수 제약: 0=무제한
                        if (cp.boardSokMaxItems > 0 && memSkus.size() >= cp.boardSokMaxItems) break;
                        // 면적편차 제약: 0=무관 / >0 이면 두 품목 바닥면적이 '서로 비율% 이내로 비슷'해야 합짐.
                        //  [수정] 과거: |candArea-baseArea| ≤ maxSokArea×비율% (절대 면적차 기준 → 과도하게 엄격,
                        //        UI 힌트 '면적이 ratio% 이내로 비슷'과 불일치 → 현실 데이터에서 거의 합짐 안 됨).
                        //  → 면적비 기준으로 교정: min/max ≥ (1 - 비율%/100).
                        //    예) ratio=10 → 작은 면적이 큰 면적의 90% 이상이면 합짐(= 면적이 10% 이내로 비슷).
                        double candArea = cand.wMm * cand.lMm;
                        boolean areaOk;
                        if (cp.boardSokSizeRatio <= 0) {
                            areaOk = true;  // 0=면적 무관(아무 속끼리나 합짐)
                        } else {
                            double big   = Math.max(candArea, baseArea);
                            double small = Math.min(candArea, baseArea);
                            areaOk = big > 0 && (small / big) >= (1.0 - cp.boardSokSizeRatio / 100.0);
                        }
                        if (!areaOk) continue;
                        // 합짐 채택: 높이 누적, 바닥면적은 둘 중 큰 쪽 유지(이미 base가 최대이나 방어)
                        used[j] = true;
                        members.add(cand);
                        memSkus.add(cand.skukey);
                    }
                    if (members.size() >= 2) {
                        // 2종 이상 합짐 성립 → 합성 블록 1개(바닥면적=base 최대). 높이 상한을 넘는 양은 boardCells 가 옆 자리에 나눠 쌓는다.
                        BoardBlock comp = new BoardBlock(base.wMm, base.lMm, base.hMm, 1, base.skukey, false);
                        comp.members = members;
                        merged.add(comp);
                    } else {
                        // 합칠 상대 없음 → base 원복(기존처럼 개별 배치)
                        merged.add(base);
                    }
                }
                // blocks 재구성: 단 블록/제외 속(others) + 합짐·잔여 속(merged)
                blocks = new ArrayList<>();
                blocks.addAll(others);
                blocks.addAll(merged);
            }
        }
        return blocks;
    }

    /** 블록 → 바닥 자리. 높이 상한까지 쌓고, 단(PLT)은 BOARD_MAX_STACK_TIER, 벌크는 BOARD_BULK_PLT_ONLY 를 지킨다.
     *  속(SOK)은 PLT 단수 제약을 받지 않는다. */
    private List<BoardCell> boardCells(List<BoardBlock> blocks, ConstraintParams cp, double capMm) {
        List<BoardCell> cells = new ArrayList<>();
        for (BoardBlock blk : blocks) {
            if (blk.members != null) {                       // 속합짐: 품목 순서대로 쌓고 상한을 넘으면 옆 자리로
                BoardCell c = null;
                for (BoardBlock m : blk.members) {
                    int left = m.count;
                    while (left > 0) {
                        int n = c == null ? 0 : Math.min(left, (int) ((capMm - c.hMm + 0.5) / m.hMm));
                        if (n <= 0) {
                            c = new BoardCell(blk.wMm, blk.lMm);
                            c.merged = true;
                            cells.add(c);
                            n = Math.min(left, Math.max(1, (int) ((capMm + 0.5) / m.hMm)));
                        }
                        c.add(m, n);
                        left -= n;
                    }
                }
                continue;
            }
            int tiers = Math.max(1, (int) (capMm / Math.max(1.0, blk.hMm)));
            if (cp.boardMaxStack > 0 && blk.isPlt) tiers = Math.min(tiers, cp.boardMaxStack);
            if (cp.boardBulkPltOnly && blk.skukey != null && blk.skukey.toUpperCase().endsWith("B")) tiers = 1;
            for (int left = blk.count; left > 0; left -= tiers) {
                BoardCell c = new BoardCell(blk.wMm, blk.lMm);
                c.add(blk, Math.min(left, tiers));
                cells.add(c);
            }
        }
        return cells;
    }

    /** 판지 자리들을 줄 단위로 놓고 차지한 길이(mm)를 돌려준다. 회전 방식 3가지 중 가장 짧은 것을 쓴다.
     *  먼저 만든 줄에 폭이 남으면 그 줄에 넣는다. longFirst=true 면 긴 것부터 놓고(가장 촘촘), 줄은 적재 순서대로 세운다. */
    private static double placeCells(List<BoardCell> cells, double carWmm, boolean longFirst) {
        double best = Double.MAX_VALUE;
        int bestMode = 0;
        for (int m = 0; m < 4; m++) {                        // 0~2 비교 후 마지막에 가장 짧은 방식으로 좌표 확정
            int mode = m < 3 ? m : bestMode;
            for (BoardCell c : cells) {
                double a = Math.max(c.wMm, c.lMm), b = Math.min(c.wMm, c.lMm);
                boolean longAcross;                          // 긴 변을 차폭 방향으로 놓는가
                if (a > carWmm + 0.5) longAcross = false;
                else if (mode == 1)   longAcross = true;
                else if (mode == 2)   longAcross = false;
                else longAcross = carWmm - Math.floor(carWmm / a) * a <= carWmm - Math.floor(carWmm / b) * b;
                c.bw = longAcross ? a : b;
                c.bl = longAcross ? b : a;
            }
            List<BoardCell> l = new ArrayList<>(cells);
            l.sort(longFirst ? Comparator.comparingDouble((BoardCell c) -> -c.bl).thenComparingDouble(c -> -c.bw)
                             : Comparator.comparingInt((BoardCell c) -> c.rank));
            List<List<BoardCell>> rows = new ArrayList<>();
            List<double[]> size = new ArrayList<>();         // {사용 폭, 줄 길이}
            for (BoardCell c : l) {
                int r = 0;
                while (r < rows.size() && size.get(r)[0] + c.bw > carWmm + 0.5) r++;
                if (r == rows.size()) { rows.add(new ArrayList<>()); size.add(new double[]{ 0, 0 }); }
                c.x = size.get(r)[0];
                size.get(r)[0] += c.bw;
                size.get(r)[1] = Math.max(size.get(r)[1], c.bl);
                rows.get(r).add(c);
            }
            double len = size.stream().mapToDouble(r -> r[1]).sum();
            if (m < 3) { if (len < best - 0.01) { best = len; bestMode = m; } continue; }
            List<Integer> order = new ArrayList<>();
            for (int r = 0; r < rows.size(); r++) order.add(r);
            order.sort(Comparator.comparingInt((Integer r) -> rows.get(r).stream().mapToInt(c -> c.rank).min().orElse(0)));
            double y = 0;
            for (int r : order) {
                for (BoardCell c : rows.get(r)) c.y = y;
                y += size.get(r)[1];
            }
        }
        return cells.isEmpty() ? 0 : best;
    }

    /** 바닥 한 자리에 쌓은 판지. x·y 는 적재함 좌측 앞 기준(mm), bw·bl 은 놓은 방향의 폭·길이. */
    private static class BoardCell {
        final double wMm, lMm;
        final List<BoardStack> stack = new ArrayList<>();    // 아래부터
        double hMm, x, y, bw, bl;
        int rank = Integer.MAX_VALUE;
        boolean merged;                                      // 속합짐
        BoardCell(double w, double l) { wMm = w; lMm = l; }
        void add(BoardBlock b, int n) {
            stack.add(new BoardStack(b, n, hMm));
            hMm += b.hMm * n;
            rank = Math.min(rank, b.rank);
        }
    }
    private record BoardStack(BoardBlock blk, int n, double z) {}

    private static class BoardBlocks {
        final List<BoardBlock> blocks = new ArrayList<>();
        int totalBundles;
        double totalVolMm3;
    }

    /** 판지 번들 블록 보조 클래스 */
    private static class BoardBlock {
        double wMm, lMm, hMm;
        int    count;
        String skukey;
        boolean isPlt;   // true=단(파렛트/PLT) 블록, false=속(SOK) 블록
        boolean isInnerStack; // true=판지 위 합짐(속포장) 블록 — 1단 위 파레트 끼워 적재
        List<BoardBlock> members;     // 속합짐에 묶인 품목별 속 블록(null=합짐 아님)
        Map<String, Object> item;     // 원본 품목
        int    rank;                  // 적재 순서
        String ptnr = "";
        BoardBlock of(Map<String, Object> it, int r, String p) { item = it; rank = r; ptnr = p; return this; }
        BoardBlock(double w, double l, double h, int cnt, String sk) {
            this(w, l, h, cnt, sk, true);
        }
        BoardBlock(double w, double l, double h, int cnt, String sk, boolean plt) {
            wMm = w; lMm = l; hMm = h; count = cnt; skukey = sk; isPlt = plt;
        }
    }
}
