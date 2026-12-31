package com.company.module.vehicle.service;

import com.company.module.vehicle.dto.*;
import com.company.module.vehicle.entity.tms.DsVehicle;
import com.company.module.vehicle.entity.wms.Vhcma;
import com.company.module.vehicle.repository.tms.DsVehicleRepository;
import com.company.module.vehicle.repository.wms.VhcmaRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 차량유형 / 차량마스터 서비스
 * Flask: api_carclass / api_ds_vehicle / api_vehicle_* 대응
 *
 * ■ DataSource 라우팅
 *   - em    (wmsPU, Oracle KNRAWMS): CMCDM, CMCDV, WAHMA, VHCMA
 *   - tmsEm (tmsPU, MariaDB TMS):   TMS_DS_VEHICLE
 *
 *   ※ VhcmaRepository → WmsJpaConfig (wmsPU, Oracle KNRAWMS)
 *      DsVehicleRepository → TmsJpaConfig (tmsPU, MariaDB)
 */
@Slf4j
@Service
@Transactional(readOnly = true, transactionManager = "wmsTransactionManager")
public class VehicleService {

    private final DsVehicleRepository dsVehicleRepo;
    private final VhcmaRepository     vhcmaRepo;
    /** Oracle KNRAWMS 전용 JdbcTemplate — em 네이티브 쿼리가 KNRAWMS.VHCMA 를
        인식하지 못해 ORA-00942 가 나므로, VHCMA 직접 조회는 이 JdbcTemplate 사용
        (AutoDispatchService / DeliveryService 와 동일 패턴). */
    private final JdbcTemplate        wmsJdbc;

    /** Oracle WMS — KNRAWMS.CMCDM / CMCDV / WAHMA / VHCMA */
    @PersistenceContext(unitName = "wmsPU")
    private EntityManager em;

    /** MariaDB TMS — TMS_DS_VEHICLE (차종 직접 쿼리) */
    @PersistenceContext(unitName = "tmsPU")
    private EntityManager tmsEm;

    public VehicleService(
            DsVehicleRepository dsVehicleRepo,
            VhcmaRepository     vhcmaRepo,
            @Qualifier("wmsJdbcTemplate") JdbcTemplate wmsJdbc) {
        this.dsVehicleRepo = dsVehicleRepo;
        this.vhcmaRepo     = vhcmaRepo;
        this.wmsJdbc       = wmsJdbc;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // TMS_DS_VEHICLE 목록 (Flask api_ds_vehicle)
    // DsVehicleRepository → TmsJpaConfig → MariaDB 자동 라우팅
    // ──────────────────────────────────────────────────────────────────────────
    public List<DsVehicleResponse> getDsVehicleList() {
        List<DsVehicle> list = dsVehicleRepo.findAllByOrderBySortSeqAsc();
        List<DsVehicleResponse> result = new ArrayList<>();
        for (DsVehicle v : list) {
            double loadTon = v.getLoadTon() == null ? 0 : v.getLoadTon();
            Double loadKg  = loadTon > 0 ? Math.round(loadTon * 1000.0 * 10.0) / 10.0 : null;

            // WIDTH_M 숫자 파싱 (범위 표현 처리)
            String wRaw = v.getWidthM() == null ? "" : v.getWidthM();
            double widthNum = 2.4;
            try {
                widthNum = wRaw.contains("~")
                    ? Double.parseDouble(wRaw.split("~")[0].strip())
                    : Double.parseDouble(wRaw);
            } catch (Exception ignored) {}

            result.add(DsVehicleResponse.builder()
                .carclassCd(v.getCarclassCd())
                .cartype(v.getCartype())
                .lengthM(v.getLengthM())
                .widthM(v.getWidthM())
                .widthMNum(widthNum)
                .heightM(v.getHeightM())
                .loadTon(loadTon)
                .loadKg(loadKg)
                .sortSeq(v.getSortSeq())
                .palletHeightM(v.getPalletHeightM())
                .palletCnt(v.getPalletCnt())
                .longAxisYn(v.getLongAxisYn())
                .inch12Lt300(v.getInch12Lt300())
                .inch12Ge300(v.getInch12Ge300())
                .inch3Lt300(v.getInch3Lt300())
                .inch3Ge300(v.getInch3Ge300())
                .defaultVehCnt(v.getDefaultVehCnt())
                .upddat(v.getUpddat())
                .updusr(v.getUpdusr())
                .build());
        }
        return result;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Carclass 통합 조회 (Flask api_carclass)
    // CMCDV → Oracle em / DsVehicleRepository → MariaDB 자동
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getCarclass() {
        // TMS_CARCLASS10 공통코드 (Oracle KNRAWMS.CMCDV → em)
        @SuppressWarnings("unchecked")
        //   ※ CMCDVL LIKE 'Z%' : 차량유형(톤수) 코드만 조회.
        //     고정차량 사양(CMCDVL=차량번호, Z로 시작 안 함)은 차량유형관리 목록에서 제외 → 현재기능 유지.
        List<Object[]> ccRows = em.createNativeQuery("""
            SELECT CMCDVL, CDESC1, USARG1, USARG2, USARG3, USARG4, USARG5
            FROM KNRAWMS.CMCDV WHERE CMCDKY = 'TMS_CARCLASS10' AND CMCDVL LIKE 'Z%' ORDER BY CMCDVL
            """).getResultList();

        List<DsVehicle> vhcList = dsVehicleRepo.findAllByOrderBySortSeqAsc();
        Map<String, DsVehicle> vhcMap = new LinkedHashMap<>();
        for (DsVehicle v : vhcList) vhcMap.put(v.getCarclassCd(), v);

        // merged
        List<Map<String, Object>> merged = new ArrayList<>();
        List<Map<String, Object>> ccList = new ArrayList<>();

        for (Object[] r : ccRows) {
            String cmcdvl = str(r[0]);
            String cdesc1 = str(r[1]);
            DsVehicle vhc = vhcMap.get(cmcdvl);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("CMCDVL", cmcdvl);
            m.put("CDESC1", cdesc1);
            m.put("USARG1", str(r[2]));
            m.put("USARG2", str(r[3]));
            m.put("USARG3", str(r[4]));
            m.put("USARG4", str(r[5]));
            m.put("USARG5", str(r[6]));
            m.put("USARG6", vhc != null && vhc.getLengthM() != null ? vhc.getLengthM().toString() : "");
            m.put("USARG7", vhc != null && vhc.getWidthM() != null  ? vhc.getWidthM() : "");
            m.put("USARG8", vhc != null && vhc.getHeightM() != null ? vhc.getHeightM().toString() : "");
            m.put("CARCLASS_CD", vhc != null ? vhc.getCarclassCd() : null);
            m.put("CARTYPE",   vhc != null ? vhc.getCartype()   : null);
            m.put("LENGTH_M",  vhc != null ? vhc.getLengthM()   : null);
            m.put("WIDTH_M",   vhc != null ? vhc.getWidthM()    : null);
            m.put("HEIGHT_M",  vhc != null ? vhc.getHeightM()   : null);
            m.put("LOAD_TON",  vhc != null ? vhc.getLoadTon()   : null);
            m.put("SORT_SEQ",  vhc != null ? vhc.getSortSeq()   : null);
            m.put("UPDDAT",    vhc != null ? vhc.getUpddat()     : null);
            m.put("UPDUSR",    vhc != null ? vhc.getUpdusr()     : null);
            m.put("HAS_VHC",   vhc != null);
            merged.add(m);

            Map<String, Object> cc = new LinkedHashMap<>();
            cc.put("CMCDVL", cmcdvl); cc.put("CDESC1", cdesc1);
            cc.put("USARG1", str(r[2])); cc.put("USARG2", str(r[3]));
            cc.put("USARG3", str(r[4])); cc.put("USARG4", str(r[5]));
            cc.put("USARG5", str(r[6]));
            ccList.add(cc);
        }

        List<DsVehicleResponse> vhcResp = getDsVehicleList();
        return Map.of("carclasses", ccList, "vehicles", vhcResp, "merged", merged);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 제품군별 차량톤수 공통코드 (Flask api_carclass_by_product)
    // CMCDM, CMCDV → Oracle em / DsVehicleRepository → MariaDB 자동
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getCarclassByProduct(String productGroup) {
        // 제품군 → 차형(TMS_CARCLASS) 공통코드 키 매핑
        //   10(제지)       → TMS_CARCLASS10
        //   20(생활)       → TMS_CARCLASS20
        //   00(원부자재)   → TMS_CARCLASS20
        Map<String, String> cmcdkyMap = Map.of(
            "10", "TMS_CARCLASS10",
            "20", "TMS_CARCLASS20",
            "00", "TMS_CARCLASS20");
        String cmcdky = cmcdkyMap.getOrDefault(productGroup == null ? "" : productGroup.strip(), "TMS_CARCLASS10");

        // Oracle KNRAWMS.CMCDM → em
        @SuppressWarnings("unchecked")
        Object[] mRow = (Object[]) em.createNativeQuery(
            "SELECT USARL1, USARL2, USARL3, USARL4, USARL5 FROM KNRAWMS.CMCDM WHERE CMCDKY=?")
            .setParameter(1, cmcdky)
            .getResultStream().findFirst().orElse(null);

        List<Map<String, Object>> header = new ArrayList<>();
        if (mRow != null) {
            String[] lblKeys = {"USARL1","USARL2","USARL3","USARL4","USARL5"};
            String[] argKeys = {"USARG1","USARG2","USARG3","USARG4","USARG5"};
            for (int i = 0; i < lblKeys.length; i++) {
                String lbl = str(mRow[i]);
                if (!lbl.isEmpty()) header.add(Map.of("col", argKeys[i], "label", lbl));
            }
        }

        // Oracle KNRAWMS.CMCDV → em
        //   ※ CMCDVL LIKE 'Z%' : 차량유형(톤수) 코드만 조회(차량유형 선택 팝업 데이터 소스).
        //     고정차량 사양(CMCDVL=차량번호, Z로 시작 안 함)은 팝업 목록에서 제외 → 현재기능 유지.
        @SuppressWarnings("unchecked")
        List<Object[]> vRows = em.createNativeQuery(
            "SELECT CMCDVL, CDESC1, USARG1, USARG2, USARG3, USARG4, USARG5 FROM KNRAWMS.CMCDV WHERE CMCDKY=? AND CMCDVL LIKE 'Z%' ORDER BY CMCDVL")
            .setParameter(1, cmcdky)
            .getResultList();

        Map<String, DsVehicle> vhcMap = new LinkedHashMap<>();
        dsVehicleRepo.findAll().forEach(v -> vhcMap.put(v.getCarclassCd(), v));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object[] r : vRows) {
            String cmcdvl = str(r[0]);
            DsVehicle vhc = vhcMap.get(cmcdvl);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("CMCDVL", cmcdvl); d.put("CDESC1", str(r[1]));
            d.put("USARG1", str(r[2])); d.put("USARG2", str(r[3]));
            d.put("USARG3", str(r[4])); d.put("USARG4", str(r[5]));
            d.put("USARG5", str(r[6]));
            d.put("USARG6", vhc != null && vhc.getLengthM() != null ? vhc.getLengthM().toString() : "");
            d.put("USARG7", vhc != null && vhc.getWidthM() != null  ? vhc.getWidthM() : "");
            d.put("USARG8", vhc != null && vhc.getHeightM() != null ? vhc.getHeightM().toString() : "");
            rows.add(d);
        }
        return Map.of("cmcdky", cmcdky, "header", header, "rows", rows);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Carclass / TMS_DS_VEHICLE 저장 (Flask api_carclass_save)
    // CMCDV 업데이트 → Oracle em(wmsPU) / DsVehicle CUD → MariaDB Repository 자동
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "wmsTransactionManager")
    public void saveCarclass(VehicleSaveRequest req) {
        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));

        if ("carclass".equals(req.getTable())) {
            String key = req.getCmcdvl();
            if (key == null || key.isBlank()) throw new IllegalArgumentException("CMCDVL 필수");
            // Oracle KNRAWMS.CMCDV 업데이트 → em
            em.createNativeQuery("""
                UPDATE KNRAWMS.CMCDV SET CDESC1=?, USARG1=?, USARG2=?, USARG3=?, USARG4=?, USARG5=?,
                LMODAT=?, LMOTIM=?, LMOUSR=?
                WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL=?
                """)
              .setParameter(1, req.getCdesc1())
              .setParameter(2, req.getUsarg1())
              .setParameter(3, req.getUsarg2())
              .setParameter(4, req.getUsarg3())
              .setParameter(5, req.getUsarg4())
              .setParameter(6, req.getUsarg5())
              .setParameter(7, nowdt).setParameter(8, nowtm).setParameter(9, "WEB")
              .setParameter(10, key)
              .executeUpdate();

        } else if ("vehicle".equals(req.getTable())) {
            String carclassCd = req.getCarclassCd();
            if (carclassCd == null || carclassCd.isBlank()) {
                // CARTYPE으로 자동 보완 (MariaDB DsVehicleRepository → TmsJpaConfig 자동)
                Optional<DsVehicle> opt = dsVehicleRepo.findByCartype(req.getCartype());
                carclassCd = opt.map(DsVehicle::getCarclassCd).orElse(null);
            }
            if (carclassCd == null || carclassCd.isBlank())
                throw new IllegalArgumentException("CARCLASS_CD 필수");

            Optional<DsVehicle> existing = dsVehicleRepo.findById(carclassCd);
            if (existing.isPresent()) {
                // ── 부분 업데이트(Partial Update) ──────────────────────────
                // "가용차량대수(DEFAULT_VEH_CNT)"만 수정하는 단건 저장처럼
                // 일부 필드만 전송되는 경우, 미전송(null) 필드는 기존 값을 보존해야
                // 길이/폭/높이/톤수 등이 null로 덮어써지는 데이터 손상을 방지할 수 있다.
                DsVehicle cur = existing.get();
                cur.update(
                    coalesce(req.getCartype(),       cur.getCartype()),
                    coalesce(req.getLengthM(),        cur.getLengthM()),
                    coalesce(req.getWidthM(),         cur.getWidthM()),
                    coalesce(req.getHeightM(),        cur.getHeightM()),
                    coalesce(req.getLoadTon(),        cur.getLoadTon()),
                    coalesce(req.getSortSeq(),        cur.getSortSeq()),
                    coalesce(req.getPalletHeightM(),  cur.getPalletHeightM()),
                    coalesce(req.getPalletCnt(),      cur.getPalletCnt()),
                    coalesce(req.getLongAxisYn(),     cur.getLongAxisYn()),
                    coalesce(req.getInch12Lt300(),    cur.getInch12Lt300()),
                    coalesce(req.getInch12Ge300(),    cur.getInch12Ge300()),
                    coalesce(req.getInch3Lt300(),     cur.getInch3Lt300()),
                    coalesce(req.getInch3Ge300(),     cur.getInch3Ge300()),
                    coalesce(req.getDefaultVehCnt(),  cur.getDefaultVehCnt()),
                    nowdt, "WEB"
                );
            } else {
                int nextSeq = dsVehicleRepo.nextSortSeq();
                DsVehicle newV = DsVehicle.builder()
                    .carclassCd(carclassCd)
                    .cartype(req.getCartype())
                    .lengthM(req.getLengthM())
                    .widthM(req.getWidthM())
                    .heightM(req.getHeightM())
                    .loadTon(req.getLoadTon())
                    .sortSeq(req.getSortSeq() != null ? req.getSortSeq() : nextSeq)
                    .palletHeightM(req.getPalletHeightM() != null ? req.getPalletHeightM() : 0.0)
                    .palletCnt(req.getPalletCnt())
                    .longAxisYn(req.getLongAxisYn() != null ? req.getLongAxisYn() : "N")
                    .inch12Lt300(req.getInch12Lt300())
                    .inch12Ge300(req.getInch12Ge300())
                    .inch3Lt300(req.getInch3Lt300())
                    .inch3Ge300(req.getInch3Ge300())
                    .defaultVehCnt(req.getDefaultVehCnt())
                    .upddat(nowdt).updusr("WEB")
                    .build();
                dsVehicleRepo.save(newV);
            }

        } else if ("vehicle_delete".equals(req.getTable())) {
            String carclassCd = req.getCarclassCd();
            if (carclassCd == null || carclassCd.isBlank())
                throw new IllegalArgumentException("CARCLASS_CD 필수");
            dsVehicleRepo.deleteById(carclassCd);

        } else {
            throw new IllegalArgumentException("알 수 없는 table: " + req.getTable());
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 차량 상세 — 차량 사양 조회 (고정차량 우선)
    //   요구사항:
    //     1순위) CMCDV WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL=차량번호
    //            → ROW 존재 시 고정차량 사양 우선 노출
    //     2순위) CMCDV WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL=차량유형코드
    //            → 기본차량(차량유형) 사양 노출
    //   ※ 길이/너비/높이(USARG6~8)는 차량유형코드가 Z로 시작할 때에 한해 MariaDB TMS_DS_VEHICLE 로 보완.
    //     (고정차량 ROW는 Z코드가 아니므로 DsVehicle 매칭이 없어 CMCDV 값만 사용)
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getVehicleSpec(String vehicleNo, String carclassCd) {
        String vno = vehicleNo == null ? "" : vehicleNo.strip();
        String ccd = carclassCd == null ? "" : carclassCd.strip();

        // 사양 컬럼 라벨(USARG1~5) — CMCDM USARL1~5 (사양 명칭 표시용)
        List<Map<String, Object>> header = loadCarclassHeader("TMS_CARCLASS10");

        // 1순위: 차량번호로 고정차량 사양 조회 (CMCDKY='TMS_CARCLASS10', CMCDVL=차량번호)
        if (!vno.isEmpty()) {
            Map<String, Object> fixed = selectCarclassRow(vno);
            log.info("[getVehicleSpec] 1순위(고정차량) 조회: vno={}, 결과={}",
                    vno, fixed == null ? "NULL(미등록)" : "FIXED hit");
            if (fixed != null) {
                fixed.put("SPEC_SOURCE", "FIXED"); // 고정차량 사양
                return Map.of("ok", true, "spec", fixed, "header", header);
            }
        }

        // 2순위: 차량유형코드로 기본차량 사양 조회
        if (!ccd.isEmpty()) {
            Map<String, Object> base = selectCarclassRow(ccd);
            log.info("[getVehicleSpec] 2순위(기본차량) 조회: ccd={}, 결과={}",
                    ccd, base == null ? "NULL" : "BASE hit");
            if (base != null) {
                base.put("SPEC_SOURCE", "BASE"); // 기본차량(차량유형) 사양
                return Map.of("ok", true, "spec", base, "header", header);
            }
        }

        // 조회 결과 없음
        log.info("[getVehicleSpec] 사양 없음: vno={}, ccd={}", vno, ccd);
        return Map.of("ok", true, "spec", null, "header", header);
    }

    /** CMCDM USARL1~5 → 사양 컬럼 라벨 [{col:'USARG1', label:'...'}, ...].
     *  라벨이 비어 있으면 해당 컬럼은 생략(프론트가 실제 사양 명칭으로 fallback). */
    private List<Map<String, Object>> loadCarclassHeader(String cmcdky) {
        List<Map<String, Object>> header = new ArrayList<>();
        try {
            @SuppressWarnings("unchecked")
            Object[] mRow = (Object[]) em.createNativeQuery(
                "SELECT USARL1, USARL2, USARL3, USARL4, USARL5 FROM KNRAWMS.CMCDM WHERE CMCDKY=?")
                .setParameter(1, cmcdky)
                .getResultStream().findFirst().orElse(null);
            if (mRow != null) {
                String[] argKeys = {"USARG1","USARG2","USARG3","USARG4","USARG5"};
                for (int i = 0; i < argKeys.length; i++) {
                    String lbl = str(mRow[i]);
                    if (!lbl.isEmpty()) header.add(Map.of("col", argKeys[i], "label", lbl));
                }
            }
        } catch (Exception ignore) { /* 라벨 조회 실패 시 빈 헤더 */ }
        return header;
    }

    /** CMCDV TMS_CARCLASS10 단건 조회 (CMCDVL 기준). 없으면 null.
     *  길이/너비/높이(USARG6~8):
     *    - 고정차량 ROW(CMCDVL=차량번호)는 CMCDV 에 직접 저장되므로 그 값을 우선 사용.
     *    - 비어 있으면(Z코드 차량유형 등) MariaDB DsVehicle 로 보완. */
    /* 제품군(PRODUCT_GROUP)에 맞는 차량유형 코드그룹에서 사양 조회.
       - 생활('20') → TMS_CARCLASS20, 그 외(제지 등) → TMS_CARCLASS10.
       - 제품군 그룹에서 못 찾으면 기본(TMS_CARCLASS10)으로 한번 더 폴백. */
    private Map<String, Object> selectCarclassRowByGroup(String cmcdvl, String productGroup) {
        String pg  = productGroup == null ? "" : productGroup.strip();
        String grp = "20".equals(pg) ? "TMS_CARCLASS20" : "TMS_CARCLASS10";
        Map<String, Object> m = selectCarclassRow(cmcdvl, grp);
        if (m == null && !"TMS_CARCLASS10".equals(grp)) {
            m = selectCarclassRow(cmcdvl, "TMS_CARCLASS10");   // 기본 그룹 폴백
        }
        return m;
    }

    /* 기존 호출 호환: TMS_CARCLASS10 기준 조회 */
    private Map<String, Object> selectCarclassRow(String cmcdvl) {
        return selectCarclassRow(cmcdvl, "TMS_CARCLASS10");
    }

    private Map<String, Object> selectCarclassRow(String cmcdvl, String cmcdky) {
        // [중요] em(JPA) 네이티브 쿼리는 KNRAWMS.CMCDV 를 인식 못 해 ORA-00942 발생
        //   → wmsJdbc(Oracle 전용 JdbcTemplate)로 조회(다른 서비스와 동일 패턴).
        List<Map<String, Object>> rows = wmsJdbc.queryForList(
            "SELECT CMCDVL, CDESC1, USARG1, USARG2, USARG3, USARG4, USARG5, USARG6, USARG7, USARG8 " +
            "FROM KNRAWMS.CMCDV WHERE CMCDKY=? AND CMCDVL=?",
            cmcdky, cmcdvl);
        if (rows.isEmpty()) return null;
        Map<String, Object> r = rows.get(0);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("CMCDVL", str(r.get("CMCDVL")));
        m.put("CDESC1", str(r.get("CDESC1")));
        m.put("USARG1", str(r.get("USARG1")));
        m.put("USARG2", str(r.get("USARG2")));
        m.put("USARG3", str(r.get("USARG3")));
        m.put("USARG4", str(r.get("USARG4")));
        m.put("USARG5", str(r.get("USARG5")));

        // 길이/너비/높이(USARG6~8): CMCDV 직접값 우선 → 비면 DsVehicle(차종마스터) 로 보완.
        //   ※ 저장 시 미입력 수치는 '0' 으로 들어가므로, '0' 도 미입력으로 간주하여 보완.
        String len = normSpec(str(r.get("USARG6")));
        String wid = normSpec(str(r.get("USARG7")));
        String hgt = normSpec(str(r.get("USARG8")));
        String cv  = str(r.get("CMCDVL"));
        // [ORA-00942 방어 + 불필요 조회 제거]
        //   DsVehicle(TMS_DS_VEHICLE)의 PK 는 차종코드(CARCLASS_CD, 예: 'Z010').
        //   고정차량 전용사양 ROW 는 CMCDVL = '차량번호'(예: '서울84사3514') 이므로
        //   findById(차량번호) 는 절대 매칭되지 않는 무의미한 조회이고, 이 JPA 조회가
        //   ORA-00942 를 유발해 고정차량 목록/사양 조회 전체를 실패시켰다.
        //   → 'Z' 로 시작하는 차종코드일 때만(=톤수 유형 ROW) DsVehicle 보완을 시도하고,
        //     그 조회도 예외가 전체 흐름을 깨지 않도록 try-catch 로 격리한다.
        if ((len.isEmpty() || wid.isEmpty() || hgt.isEmpty())
                && cv.toUpperCase().startsWith("Z")) {
            try {
                DsVehicle vhc = dsVehicleRepo.findById(cv).orElse(null);
                if (vhc != null) {
                    if (len.isEmpty() && vhc.getLengthM() != null) len = vhc.getLengthM().toString();
                    if (wid.isEmpty() && vhc.getWidthM()  != null) wid = vhc.getWidthM();
                    if (hgt.isEmpty() && vhc.getHeightM() != null) hgt = vhc.getHeightM().toString();
                }
            } catch (Exception e) {
                log.warn("[selectCarclassRow] DsVehicle 보완 조회 실패(무시): cmcdvl={}, {}", cv, e.getMessage());
            }
        }
        m.put("USARG6", len);
        m.put("USARG7", wid);
        m.put("USARG8", hgt);
        // [진단] 반환되는 사양 원천값(raw) vs 정규화 후 값 비교용.
        log.info("[selectCarclassRow] cmcdky={}, cmcdvl={} → raw USARG6/7/8='{}'/'{}'/'{}', 반환 len/wid/hgt='{}'/'{}'/'{}', USARG2={}, USARG3={}, USARG4={}",
                cmcdky, cmcdvl, str(r.get("USARG6")), str(r.get("USARG7")), str(r.get("USARG8")),
                len, wid, hgt, m.get("USARG2"), m.get("USARG3"), m.get("USARG4"));
        return m;
    }

    /** 사양 수치 정규화: 빈값 또는 '0'(저장 시 미입력 기본값)은 미입력으로 간주 → '' 반환 */
    private String normSpec(String s) {
        if (s == null) return "";
        s = s.strip();
        if (s.isEmpty() || "0".equals(s) || "0.0".equals(s)) return "";
        return s;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 차량 상세 — 고정차량 사양 저장 (UPSERT)
    //   요구사항: 고정차량인 경우 사용자가 수정/저장
    //     → CMCDKY='TMS_CARCLASS10', CMCDVL=차량번호 값으로 저장
    //   ※ 사용자가 입력한 값만 저장(확인1). 정보가 없는 값은 강제로 채우지 않는다.
    //   ※ 기존 ROW 존재 시 UPDATE, 없으면 INSERT.
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "wmsTransactionManager")
    public Map<String, Object> saveVehicleSpec(VehicleSaveRequest req) {
        String key = req.getCmcdvl(); // = 차량번호
        if (key == null || key.isBlank())
            throw new IllegalArgumentException("CMCDVL(차량번호) 필수");

        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));

        // [중요] CMCDV 저장/조회는 wmsJdbc(Oracle 전용 JdbcTemplate) 사용.
        //   em(JPA wmsPU) 네이티브 쿼리는 KNRAWMS.CMCDV 를 인식하지 못해 ORA-00942/불안정.
        //   (AutoDispatchService / DispatchConfigApiService 등 다른 서비스와 동일 패턴)
        //
        // 기존 ROW 존재 여부
        Long cnt = wmsJdbc.queryForObject(
            "SELECT COUNT(*) FROM KNRAWMS.CMCDV WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL=?",
            Long.class, key);

        // [진단] 배포 후 원인 확정용 — 어떤 경로를 타는지/입력값 로그.
        log.info("[saveVehicleSpec] CMCDVL={}, 기존ROW건수={} → {} 경로. cdesc1={}, usarg3(KG)={}, usarg6/7/8={}/{}/{}",
                key, cnt, (cnt != null && cnt > 0) ? "UPDATE" : "INSERT",
                req.getCdesc1(), req.getUsarg3(), req.getUsarg6(), req.getUsarg7(), req.getUsarg8());

        // [ORA-01400 방어] CMCDV 의 USARG1~8/CDESC1 은 NOT NULL 제약.
        //   ※ Oracle 은 빈 문자열('')도 NULL 로 취급하므로 '' 로는 NOT NULL 을 통과할 수 없다.
        //     → 미입력 컬럼은 의미 있는 기본값(코드성 'N' / 수치성 '0')으로 채운다.
        //   USARG1 = 적용유무 코드('Y'/'N') → 신규 고정차량 전용사양은 기본 'N'
        //     (자동배차 USE_YN 필터는 'Y' 또는 빈값만 포함하므로, 고정차량 '차량번호' 코드가
        //      톤수유형 자동배차 후보에 섞여 들어가는 것을 막아 기존 로직 영향 없음)
        //   USARG5 = 보존 코드 → 기본 'N'. USARG2/3/4/6/7/8 수치성 → 비면 '0'.
        String vCdesc1 = defStr(req.getCdesc1(), "");
        String vUsarg1 = defStr(req.getUsarg1(), "N"); // 적용유무
        String vUsarg2 = defStr(req.getUsarg2(), "0"); // 파렛트수
        String vUsarg3 = defStr(req.getUsarg3(), "0"); // 적재중량(KG)
        String vUsarg4 = defStr(req.getUsarg4(), "N"); // 장축여부
        String vUsarg5 = defStr(req.getUsarg5(), "N"); // 보존
        String vUsarg6 = defStr(req.getUsarg6(), "0"); // 길이
        String vUsarg7 = defStr(req.getUsarg7(), "0"); // 너비
        String vUsarg8 = defStr(req.getUsarg8(), "0"); // 높이
        // CDESC1 도 NOT NULL 대비: 비면 차량번호로 대체
        if (vCdesc1.isEmpty()) vCdesc1 = key;

        String action;
        int affected;
        if (cnt != null && cnt > 0) {
            // UPDATE — 톤수별 차량사양(USARG1~8) 반영.
            //   USARG6/7/8 = 길이/너비/높이 (고정차량 사양 전용, CMCDV 직접 저장)
            affected = wmsJdbc.update("""
                UPDATE KNRAWMS.CMCDV SET CDESC1=?, USARG1=?, USARG2=?, USARG3=?, USARG4=?, USARG5=?,
                USARG6=?, USARG7=?, USARG8=?,
                LMODAT=?, LMOTIM=?, LMOUSR=?
                WHERE CMCDKY='TMS_CARCLASS10' AND CMCDVL=?
                """,
                vCdesc1, vUsarg1, vUsarg2, vUsarg3, vUsarg4, vUsarg5,
                vUsarg6, vUsarg7, vUsarg8,
                nowdt, nowtm, "WEB",
                key);
            action = "updated";
        } else {
            // INSERT — 사용자 입력값 + NOT NULL 기본값.
            affected = wmsJdbc.update("""
                INSERT INTO KNRAWMS.CMCDV
                    (CMCDKY, CMCDVL, CDESC1, USARG1, USARG2, USARG3, USARG4, USARG5,
                     USARG6, USARG7, USARG8,
                     CREDAT, CRETIM, CREUSR, LMODAT, LMOTIM, LMOUSR)
                VALUES
                    ('TMS_CARCLASS10', ?, ?, ?, ?, ?, ?, ?,
                     ?, ?, ?,
                     ?, ?, ?, ?, ?, ?)
                """,
                key, vCdesc1, vUsarg1, vUsarg2, vUsarg3, vUsarg4, vUsarg5,
                vUsarg6, vUsarg7, vUsarg8,
                nowdt, nowtm, "WEB", nowdt, nowtm, "WEB");
            action = "created";
        }
        // [진단] 실제 반영 건수 — 0 이면 커밋돼도 데이터가 안 들어간 것.
        log.info("[saveVehicleSpec] 완료 action={}, 반영건수={}, CMCDVL={}", action, affected, key);
        return Map.of("ok", true, "action", action, "cmcdvl", key, "affected", affected);
    }

    /** NULL/빈문자열이면 기본값, 아니면 trim 한 원래 값.
     *  (Oracle 은 '' 를 NULL 로 취급 → NOT NULL 컬럼 방어에 사용) */
    private String defStr(Object o, String def) {
        String s = (o == null) ? "" : o.toString().strip();
        return s.isEmpty() ? def : s;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 차량유형관리 — 고정차량(FIX_YN='Y') 사양 목록 (A안: 톤별 유형과 별도 섹션)
    //   VHCMA(고정차량) + CMCDV(CMCDVL=차량번호, 고정차량 전용 사양) 조인.
    //   ※ 조회 전용. 자동배차/엔진 로직 미변경(Z-filter 그대로 유지) → 현재기능 유지.
    //   반환: [{VEHICLE_NO, SHIP_POINT, PRODUCT_GROUP, VEHICLE_CLASS, CARRIER, DRIVER_NAME,
    //           CDESC1(차량유형명), USARG6/7/8(길이/너비/높이), LOAD_TON, LONG_AXIS_YN, PALLET_CNT,
    //           HAS_SPEC(사양 등록 여부)}]
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getFixedVehicleSpecs() {
        // 1) VHCMA 고정차량 목록 (FIX_YN='Y', 미삭제)
        //   [원인] em(JPA wmsPU) 네이티브 쿼리가 KNRAWMS.VHCMA 를 인식하지 못해
        //          ORA-00942(테이블/뷰 없음) 발생 → 고정차량 목록이 항상 비었음.
        //   [해결] AutoDispatchService / DeliveryService 와 동일하게 Oracle 전용
        //          JdbcTemplate(wmsJdbc) 로 조회. FIX_YN/DEL_YN 은 NVL+TRIM+UPPER 로
        //          공백/대소문자(' Y','y')까지 매칭(저장값 편차 방어).
        List<Map<String, Object>> vrows;
        try {
            vrows = wmsJdbc.queryForList(
                "SELECT VEHICLE_NO, SHIP_POINT, PRODUCT_GROUP, VEHICLE_CLASS, CARRIER, DRIVER_NAME " +
                "FROM KNRAWMS.VHCMA " +
                "WHERE TRIM(UPPER(NVL(FIX_YN,'N')))='Y' " +
                "  AND TRIM(UPPER(NVL(DEL_YN,'N'))) <> 'Y' " +
                "ORDER BY SHIP_POINT, VEHICLE_NO");
        } catch (Exception e) {
            log.warn("[getFixedVehicleSpecs] VHCMA 조회 실패: {}", e.getMessage());
            return Map.of("ok", false, "rows", new ArrayList<>(), "total", 0,
                          "error", String.valueOf(e.getMessage()));
        }

        // [진단] 운영 배포 후 원인 확정용 — 고정차량 건수 로그.
        //   0 건이면 저장 자체(FIX_YN 미반영) 문제, >0 이면 조회/매핑 정상.
        log.info("[getFixedVehicleSpecs] VHCMA FIX_YN='Y' 건수 = {}", vrows.size());

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> v : vrows) {
            String vehicleNo = str(v.get("VEHICLE_NO"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("VEHICLE_NO",    vehicleNo);
            m.put("SHIP_POINT",    str(v.get("SHIP_POINT")));
            m.put("PRODUCT_GROUP", str(v.get("PRODUCT_GROUP")));
            m.put("VEHICLE_CLASS", str(v.get("VEHICLE_CLASS")));
            m.put("CARRIER",       str(v.get("CARRIER")));
            m.put("DRIVER_NAME",   str(v.get("DRIVER_NAME")));

            // 2) 고정차량 전용 사양 조회 (CMCDV, CMCDVL=차량번호). 없으면 차량유형코드(2순위)로 폴백.
            //   [개선] 제품군(생활='20')은 TMS_CARCLASS20, 그 외(제지 등)는 TMS_CARCLASS10 에서 조회.
            //          (사양이 매칭 안 돼도 고정차량 자체는 목록에 표시 — hasSpec=false 로)
            String pg = str(v.get("PRODUCT_GROUP"));
            Map<String, Object> spec = selectCarclassRowByGroup(vehicleNo, pg);
            boolean hasSpec = spec != null;
            if (spec == null) {
                String ccd = str(v.get("VEHICLE_CLASS")); // 차량유형코드
                if (!ccd.isEmpty()) spec = selectCarclassRowByGroup(ccd, pg);
            }
            // 상차량(ton): USARG3(KG) → ton
            String tonStr = "";
            if (spec != null) {
                double kg = 0;
                try { kg = Double.parseDouble(str(spec.get("USARG3"))); } catch (Exception ignore) {}
                if (kg > 0) tonStr = String.valueOf(Math.round(kg / 1000.0 * 100.0) / 100.0);
            }
            m.put("CDESC1",      spec != null ? spec.get("CDESC1") : "");
            m.put("USARG6",      spec != null ? spec.get("USARG6") : ""); // 길이
            m.put("USARG7",      spec != null ? spec.get("USARG7") : ""); // 너비
            m.put("USARG8",      spec != null ? spec.get("USARG8") : ""); // 높이
            m.put("LOAD_TON",    tonStr);                                 // 상차량(ton)
            m.put("LONG_AXIS_YN", spec != null ? spec.get("USARG4") : ""); // 장축여부
            m.put("PALLET_CNT",  spec != null ? spec.get("USARG2") : ""); // 파렛트수
            m.put("HAS_SPEC",    hasSpec);                                // 고정차량 전용 사양 등록 여부
            rows.add(m);
        }
        return Map.of("ok", true, "rows", rows, "total", rows.size());
    }

    // ──────────────────────────────────────────────────────────────────────────
    // VHCMA 차량 목록 (Flask api_vehicle_list)
    // VhcmaRepository.searchPage() → WmsJpaConfig → Oracle KNRAWMS 자동
    // WAHMA(창고) → Oracle em
    // ──────────────────────────────────────────────────────────────────────────
    public Map<String, Object> getVhcmaList(VhcmaSearchRequest req) {
        int page = req.getPage() == null ? 1 : req.getPage();
        int size = req.getSize() == null ? 50 : req.getSize();
        Pageable pageable = PageRequest.of(page - 1, size);

        // VhcmaRepository → WmsJpaConfig → Oracle KNRAWMS (Oracle LIKE '%'||?||'%' 적용)
        Page<Object[]> pageResult = vhcmaRepo.searchPage(
            nullIfBlank(req.getShipPoint()), nullIfBlank(req.getProductGroup()),
            nullIfBlank(req.getDeliveryZone()), nullIfBlank(req.getCarrier()),
            nullIfBlank(req.getVehicleType()), nullIfBlank(req.getVehicleKind()),
            nullIfBlank(req.getVehicleClass()), nullIfBlank(req.getVehicleNo()),
            nullIfBlank(req.getUseYn()),
            pageable
        );

        // Object[](컬럼 순서 배열) → Map<컬럼명, 값> 변환
        //   프론트가 row.VEHICLE_NO 처럼 컬럼명으로 접근 → 배열 그대로 주면 전부 undefined 로 보임(조회 안 됨).
        String[] cols = com.company.module.vehicle.repository.wms.VhcmaRepositoryImpl.COLS;
        // COLS 항목이 'VHC_ID AS VEHICLE_ID' 처럼 별칭을 포함할 수 있으므로
        //   Map key 는 별칭(AS 뒤) 또는 원본 컬럼명으로 정규화한다.
        String[] keys = new String[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String c = cols[i].trim();
            int asPos = c.toUpperCase().lastIndexOf(" AS ");
            keys[i] = (asPos >= 0) ? c.substring(asPos + 4).trim() : c;
        }
        List<Map<String, Object>> rowMaps = new ArrayList<>();
        for (Object[] arr : pageResult.getContent()) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < keys.length && i < arr.length; i++) {
                Object v = arr[i];
                m.put(keys[i], v == null ? "" : (v instanceof Number ? v : v.toString().strip()));
            }
            rowMaps.add(m);
        }

        // 창고 목록 (Oracle KNRAWMS.WAHMA → em)
        //  ※ 실제 WAHMA 컬럼: 창고명 = NAME01 (WARENM 아님). ACTIVE 컬럼도 미존재 → 조건 제거.
        List<Map<String, Object>> spList = new ArrayList<>();
        try {
            @SuppressWarnings("unchecked")
            List<Object[]> shipPoints = em.createNativeQuery(
                "SELECT WAREKY, NAME01 FROM KNRAWMS.WAHMA ORDER BY WAREKY"
            ).getResultList();
            for (Object[] r : shipPoints) spList.add(Map.of("value", str(r[0]), "label", str(r[1])));
        } catch (Exception e) {
            log.warn("ship_points(WAHMA) 조회 실패: {}", e.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total",       pageResult.getTotalElements());
        result.put("page",        page);
        result.put("size",        size);
        result.put("pages",       pageResult.getTotalPages());
        result.put("rows",        rowMaps);
        result.put("ship_points", spList);
        result.put("prod_groups", vhcmaRepo.findDistinctProductGroups());
        result.put("zones",       vhcmaRepo.findDistinctDeliveryZones());
        result.put("carriers",    vhcmaRepo.findDistinctCarriers());
        result.put("vtypes",      vhcmaRepo.findDistinctVehicleTypes());
        result.put("vkinds",      vhcmaRepo.findDistinctVehicleKinds());
        result.put("vclasses",    vhcmaRepo.findDistinctVehicleClasses());
        return result;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // VHCMA 상세 (Flask api_vehicle_detail)
    // VhcmaRepository → WmsJpaConfig → Oracle KNRAWMS 자동
    // ──────────────────────────────────────────────────────────────────────────
    public Vhcma getVhcmaDetail(String vehicleNo, String ownrky) {
        return vhcmaRepo.findByVehicleNoAndOwnrky(vehicleNo, ownrky == null ? "KN" : ownrky)
            .orElseThrow(() -> new com.company.core.common.exception.EntityNotFoundException(
                com.company.core.common.exception.ErrorCode.VEHICLE_NOT_FOUND));
    }

    // ──────────────────────────────────────────────────────────────────────────
    // VHCMA 저장 (Flask api_vehicle_save)
    // vhcma → Oracle em (wmsPU) — VHCMA는 KNRAWMS Oracle 테이블
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "wmsTransactionManager")
    public String saveVhcma(VhcmaSaveRequest req) {
        String vno    = req.getVehicleNo() == null ? "" : req.getVehicleNo().strip();
        String ownrky = req.getOwnrky() == null ? "KN" : req.getOwnrky().strip();
        if (vno.isEmpty()) throw new IllegalArgumentException("차량번호(VEHICLE_NO)는 필수입니다");

        // 차량ID(VEHICLE_ID): VARCHAR2(10) 사용자 입력값(검색/키워드용). 빈값이면 NULL 저장.
        String vehicleId = req.getVehicleId() == null ? null : req.getVehicleId().strip();
        if (vehicleId != null && vehicleId.isEmpty()) vehicleId = null;

        // 운송사: 프론트가 정규화 코드(0000300342)로 전송 → 조회 검색과 동일하게 선행 '0000' 제거하여
        //   DB CARRIER(300342)와 일관된 값으로 저장.
        String carrier = req.getCarrier() == null ? null : req.getCarrier().strip();
        if (carrier != null && carrier.startsWith("0000")) carrier = carrier.substring(4);
        if (carrier != null && carrier.isEmpty()) carrier = null;
        req.setCarrier(carrier);

        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));

        if (vhcmaRepo.existsByVehicleNoAndOwnrky(vno, ownrky)) {
            // Oracle KNRAWMS.VHCMA UPDATE → em (wmsPU)
            // VHCMA 물리 미존재 컬럼(CARTYPE, CARCLASS_CD) 제거 → ORA-00904 해소.
            //   차종=VEHICLE_KIND, 차형(코드)=VEHICLE_CLASS 로 관리.
            em.createNativeQuery("""
                UPDATE KNRAWMS.VHCMA SET VEHICLE_ID=?,SHIP_POINT=?,PRODUCT_GROUP=?,DELIVERY_ZONE=?,CARRIER=?,
                VEHICLE_TYPE=?,VEHICLE_KIND=?,VEHICLE_CLASS=?,
                DRIVER_NAME=?,CONTACT_NO=?,PALLET_QTY=?,FLOOR_TYPE=?,USE_YN=?,OPERABLE_YN=?,
                FIX_YN=?,DLV_TIME_FROM=?,DLV_TIME_TO=?,VEHICLE_YEAR=?,
                DELIVERY_CUSTOMER_1=?,DELIVERY_CUSTOMER_2=?,DEL_YN=?,
                LMODAT=?,LMOTIM=?,LMOUSR=?
                WHERE VEHICLE_NO=? AND OWNRKY=?
                """)
              .setParameter(1,  vehicleId)
              .setParameter(2,  req.getShipPoint())
              .setParameter(3,  req.getProductGroup())
              .setParameter(4,  req.getDeliveryZone())
              .setParameter(5,  req.getCarrier())
              .setParameter(6,  req.getVehicleType())
              .setParameter(7,  req.getVehicleKind())
              .setParameter(8,  req.getVehicleClass())
              .setParameter(9,  req.getDriverName())
              .setParameter(10, req.getContactNo())
              .setParameter(11, req.getPalletQty())
              .setParameter(12, req.getFloorType())
              .setParameter(13, req.getUseYn())
              .setParameter(14, req.getOperableYn())
              .setParameter(15, req.getFixYn())
              .setParameter(16, req.getDlvTimeFrom())
              .setParameter(17, req.getDlvTimeTo())
              .setParameter(18, req.getVehicleYear())
              .setParameter(19, req.getDeliveryCustomer1())
              .setParameter(20, req.getDeliveryCustomer2())
              .setParameter(21, req.getDelYn())
              .setParameter(22, nowdt).setParameter(23, nowtm).setParameter(24, "WEB")
              .setParameter(25, vno).setParameter(26, ownrky)
              .executeUpdate();
            return "updated";
        } else {
            // Oracle KNRAWMS.VHCMA INSERT → em (wmsPU)
            // VHCMA 물리 미존재 컬럼(CARTYPE, CARCLASS_CD) 제거 → ORA-00904 해소.
            em.createNativeQuery("""
                INSERT INTO KNRAWMS.VHCMA
                (VEHICLE_ID,VEHICLE_NO,OWNRKY,SHIP_POINT,PRODUCT_GROUP,DELIVERY_ZONE,CARRIER,
                 VEHICLE_TYPE,VEHICLE_KIND,VEHICLE_CLASS,
                 DRIVER_NAME,CONTACT_NO,PALLET_QTY,FLOOR_TYPE,USE_YN,OPERABLE_YN,FIX_YN,
                 DLV_TIME_FROM,DLV_TIME_TO,VEHICLE_YEAR,
                 DELIVERY_CUSTOMER_1,DELIVERY_CUSTOMER_2,DEL_YN,
                 CREDAT,CRETIM,CREUSR,LMODAT,LMOTIM,LMOUSR)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """)
              .setParameter(1, vehicleId)
              .setParameter(2, vno).setParameter(3, ownrky)
              .setParameter(4,  req.getShipPoint())
              .setParameter(5,  req.getProductGroup())
              .setParameter(6,  req.getDeliveryZone())
              .setParameter(7,  req.getCarrier())
              .setParameter(8,  req.getVehicleType())
              .setParameter(9,  req.getVehicleKind())
              .setParameter(10, req.getVehicleClass())
              .setParameter(11, req.getDriverName())
              .setParameter(12, req.getContactNo())
              .setParameter(13, req.getPalletQty())
              .setParameter(14, req.getFloorType())
              .setParameter(15, req.getUseYn())
              .setParameter(16, req.getOperableYn())
              .setParameter(17, req.getFixYn())
              .setParameter(18, req.getDlvTimeFrom())
              .setParameter(19, req.getDlvTimeTo())
              .setParameter(20, req.getVehicleYear())
              .setParameter(21, req.getDeliveryCustomer1())
              .setParameter(22, req.getDeliveryCustomer2())
              .setParameter(23, req.getDelYn())
              .setParameter(24, nowdt).setParameter(25, nowtm).setParameter(26, "WEB")
              .setParameter(27, nowdt).setParameter(28, nowtm).setParameter(29, "WEB")
              .executeUpdate();
            return "created";
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // VHCMA 삭제 (Flask api_vehicle_delete) – 소프트 삭제 (DEL_YN='Y')
    // 물리 PK 는 (VEHICLE_NO, OWNRKY) 라서 두 값으로 한 건만 갱신한다. 대상이 없으면 오류로 알린다.
    // ──────────────────────────────────────────────────────────────────────────
    @Transactional(transactionManager = "wmsTransactionManager")
    public void deleteVhcma(String vehicleNo, String ownrky) {
        String nowdt = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String nowtm = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"));
        int n = em.createNativeQuery("""
                UPDATE KNRAWMS.VHCMA SET DEL_YN='Y',LMODAT=?,LMOTIM=?,LMOUSR=?
                WHERE TRIM(VEHICLE_NO)=? AND NVL(TRIM(OWNRKY),'-')=NVL(TRIM(?),'-')
                """)
            .setParameter(1, nowdt).setParameter(2, nowtm).setParameter(3, "WEB")
            .setParameter(4, str(vehicleNo)).setParameter(5, ownrky == null ? "KN" : ownrky)
            .executeUpdate();
        if (n == 0) throw new com.company.core.common.exception.EntityNotFoundException(
            com.company.core.common.exception.ErrorCode.VEHICLE_NOT_FOUND);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // util
    // ──────────────────────────────────────────────────────────────────────────
    private String str(Object o) { return o == null ? "" : o.toString().strip(); }
    private String nullIfBlank(String s) { return (s == null || s.isBlank()) ? null : s.strip(); }

    /** 부분 업데이트용: 신규값이 null이면 기존값을 유지한다. */
    private <T> T coalesce(T incoming, T current) { return incoming != null ? incoming : current; }
}
