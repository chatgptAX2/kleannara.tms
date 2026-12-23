package com.company.module.dispatch.controller;

import com.company.core.common.response.ApiResponse;
import com.company.module.dispatch.dto.*;
import com.company.module.dispatch.service.PsDispatchService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * PS 배차 REST Controller
 * Flask: /api/ps-dispatch/* 대응
 * URL prefix: /dispatch-api/ps-dispatch
 */
@RestController
@RequestMapping({"/dispatch-api/ps-dispatch", "/api/ps-dispatch"})
@RequiredArgsConstructor
public class PsDispatchController {

    private final PsDispatchService psDispatchService;

    /**
     * 배차용 납품문서 조회
     * Flask: GET /api/ps-dispatch/search
     * JS 파라미터: date_from / date_to (또는 dateFrom / dateTo)
     */
    @GetMapping("/search")
    public ResponseEntity<ApiResponse<List<PsDispatchDocResponse>>> search(
            @RequestParam(name = "dateFrom",  required = false) String dateFrom,
            @RequestParam(name = "date_from", required = false) String dateFromAlt,
            @RequestParam(name = "dateTo",    required = false) String dateTo,
            @RequestParam(name = "date_to",   required = false) String dateToAlt,
            @RequestParam(required = false) String dptnky,
            @RequestParam(required = false) String shpoky,
            @RequestParam(required = false) List<String> shpmty,
            @RequestParam(required = false) String wareky,
            @RequestParam(required = false) String skug05,
            @RequestParam(defaultValue = "all") String status) {

        PsDispatchSearchRequest req = new PsDispatchSearchRequest();
        req.setDateFrom(dateFrom != null ? dateFrom : dateFromAlt);
        req.setDateTo(dateTo   != null ? dateTo   : dateToAlt);
        req.setDptnky(dptnky);
        req.setShpoky(shpoky);
        req.setShpmty(shpmty);
        req.setWareky(wareky);
        req.setSkug05(skug05);
        req.setStatus(status);

        List<PsDispatchDocResponse> rows = psDispatchService.searchDocs(req);
        // [캐시금지] 납품문서 목록은 GET 요청이라 브라우저/프록시가 응답을 캐시할 수 있어
        //   사용자/시점마다 과거 결과가 보일 수 있다(선적목록이 사용자마다 다르게 조회되는 원인).
        //   조회 버튼을 누를 때마다 항상 최신 DB 상태를 받도록 HTTP 캐시를 원천 차단한다.
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(rows));
    }

    /**
     * [A안] SAP 납품분할 '반영 중' 건수 조회 (경량 SELECT 전용 API)
     *   배차저장 후 SAP 납품분할은 성공했으나 WMS 가 신규 분할문서를 TMS_SHPDI 에
     *   '비동기'로 반영하는 과도기 동안, 좌/우 문서수·차량대수가 조회 시점마다 달라 보인다.
     *   이 API 가 반환하는 '반영 중 건수'(>0)를 근거로 프런트가 "⏳ SAP 분할 반영 중" 배지를
     *   표시해 사용자가 수치 변동을 '오류'로 오해하지 않도록 한다. 0 이면 좌/우 수치 확정 상태.
     *   ※ searchDocs 응답 구조(List)는 그대로 두고 별도 경량 엔드포인트로 분리 → 기존 기능 무영향.
     */
    @GetMapping("/split-pending-count")
    public ResponseEntity<ApiResponse<Integer>> splitPendingCount(
            @RequestParam(name = "dateFrom",  required = false) String dateFrom,
            @RequestParam(name = "date_from", required = false) String dateFromAlt,
            @RequestParam(name = "dateTo",    required = false) String dateTo,
            @RequestParam(name = "date_to",   required = false) String dateToAlt) {

        int cnt = psDispatchService.countSplitPending(
                dateFrom != null ? dateFrom : dateFromAlt,
                dateTo   != null ? dateTo   : dateToAlt);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(cnt));
    }

    /**
     * 배차 저장 (자동/수기/드래그 공통)
     * Flask: POST /api/ps-dispatch/save
     */
    @PostMapping("/save")
    public ResponseEntity<ApiResponse<Object>> save(
            @Valid @RequestBody PsDispatchSaveRequest req) {

        // ── [PR② 배차저장 시 SAP 납품분할] 저장과 '동일 쓰기 트랜잭션' 내부에서 분할 대상 수집 ──
        //   과거엔 저장 후 별도 readOnly 트랜잭션으로 조회했으나, 커밋 타이밍/격리로 0건이 되어
        //   SAP 분할이 통째로 누락됐다(운영 로그 '분할대상 0건' 확인). → saveDispatch 가 분할
        //   발생 시점에 sapSplitTargets 에 직접 담아 반환하도록 교정(트랜잭션 경계 문제 원천 제거).
        //   프론트가 이 목록을 SVBELN(원본 납품문서) 단위로 /api/ps-dispatch/split 순차 호출한다.
        java.util.List<java.util.Map<String, Object>> sapSplitTargets = new java.util.ArrayList<>();
        List<String> saved = psDispatchService.saveDispatch(req, sapSplitTargets);

        // ★ 커밋 후 검증 — SAP선적탭 미조회 근본원인 진단/방어
        //   saveDispatch(tms 트랜잭션) 리턴 시점에는 이미 커밋 완료.
        //   별도 wms 읽기경로(REQUIRES_NEW)로 TMS_SHPDI.STDLNR 반영을 재조회하여
        //   "tms 에는 썼는데 wms(SAP탭 읽기경로)에는 0건"인지 즉시 특정한다.
        int wmsVisible = 0;
        try {
            wmsVisible = psDispatchService.verifyStdlnrViaWms(saved);
        } catch (Exception e) {
            // 검증 실패는 저장 자체를 실패로 만들지 않는다(로그만 남김)
        }

        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("saved", saved.size());
        payload.put("dispatch_nos", saved);
        payload.put("wms_visible_stdlnr", wmsVisible);
        payload.put("sap_split_targets", sapSplitTargets);   // [PR②] SAP 납품분할 대상(SVBELN 단위 그룹핑은 프론트)
        return ResponseEntity.ok(ApiResponse.created(payload));
    }

    /**
     * [PR-G TEMP공유] 자동배차 결과 '임시저장'(배차저장 전, 다른 사용자와 공유).
     *   STATUS='TEMP' 헤더/디테일만 저장(STDLNR 미채번). 반환: 발급된 dispatch_nos.
     */
    @PostMapping("/save-temp")
    public ResponseEntity<ApiResponse<Object>> saveTemp(
            @RequestBody PsDispatchSaveRequest req) {
        List<String> saved = psDispatchService.saveTempDispatch(req);
        return ResponseEntity.ok(ApiResponse.created(
            java.util.Map.of("saved", saved.size(), "dispatch_nos", saved)
        ));
    }

    /**
     * [PR-G TEMP공유] TEMP 배차 삭제(자동배차 취소). body: { dispatch_nos: [...] }
     */
    @PostMapping("/delete-temp")
    public ResponseEntity<java.util.Map<String, Object>> deleteTemp(
            @RequestBody java.util.Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> nos = (List<String>) body.getOrDefault("dispatch_nos", java.util.Collections.emptyList());
        int deleted = psDispatchService.deleteTempDispatch(nos);
        return ResponseEntity.ok(java.util.Map.of("ok", true, "deleted", deleted));
    }

    /**
     * [PR-G TEMP공유] TEMP(배차저장 전) 배차 목록 조회 — 날짜범위 기준, 공유 열람.
     *   반환: loadForEdit 와 동일 포맷 { ok, vehicles, search_rows, temp:true }.
     */
    @GetMapping("/list-temp")
    public ResponseEntity<java.util.Map<String, Object>> listTemp(
            @RequestParam(name = "date_from", required = false) String dateFrom,
            @RequestParam(name = "dateFrom",  required = false) String dateFromAlt,
            @RequestParam(name = "date_to",   required = false) String dateTo,
            @RequestParam(name = "dateTo",    required = false) String dateToAlt) {
        String df = (dateFrom != null && !dateFrom.isBlank()) ? dateFrom : dateFromAlt;
        String dt = (dateTo   != null && !dateTo.isBlank())   ? dateTo   : dateToAlt;
        return ResponseEntity.ok(psDispatchService.listTempDispatch(df, dt));
    }

    /**
     * 저장된 배차 목록 조회
     * Flask: GET /api/ps-dispatch/list
     */
    @GetMapping("/list")
    public ResponseEntity<ApiResponse<List<PsDispatchListResponse>>> list(
            @RequestParam(name = "dateFrom",    required = false) String dateFrom,
            @RequestParam(name = "date_from",   required = false) String dateFromAlt,
            @RequestParam(name = "dateTo",      required = false) String dateTo,
            @RequestParam(name = "date_to",     required = false) String dateToAlt,
            @RequestParam(required = false) String dptnky,
            @RequestParam(required = false) String status,
            @RequestParam(name = "dispatchNo",  required = false) String dispatchNo,
            @RequestParam(name = "dispatch_no", required = false) String dispatchNoAlt) {

        PsDispatchListRequest req = new PsDispatchListRequest();
        req.setDateFrom(dateFrom != null ? dateFrom : dateFromAlt);
        req.setDateTo(dateTo     != null ? dateTo   : dateToAlt);
        req.setDptnky(dptnky);
        req.setStatus(status);
        req.setDispatchNo(dispatchNo != null ? dispatchNo : dispatchNoAlt);

        List<PsDispatchListResponse> rows = psDispatchService.getList(req);
        return ResponseEntity.ok(ApiResponse.success(rows));
    }

    /**
     * 배차 확정 (DRAFT → CONFIRMED)
     * Flask: POST /api/ps-dispatch/confirm
     */
    @PostMapping("/confirm")
    public ResponseEntity<ApiResponse<Object>> confirm(
            @Valid @RequestBody PsDispatchConfirmRequest req) {

        int cnt = psDispatchService.confirmDispatch(req);
        return ResponseEntity.ok(ApiResponse.success(
            java.util.Map.of("confirmed", cnt)
        ));
    }

    /**
     * 배차 삭제 (선택 배차 물리 삭제 + TMS_SHPDI/TMS_SHPDH 원복)
     * Flask: POST /api/ps-dispatch/delete
     *   입력 : { dispatch_nos: ["260728001T", ...] }
     *   출력 : { ok, deleted }  (프론트 psdDeleteDispatch / psopDeleteDispatch 대응)
     *
     * ※ 프론트가 {ok, deleted} 를 최상위에서 소비하므로 ApiResponse 로 감싸지 않고
     *    Map 그대로 반환한다. (load-for-edit 와 동일 패턴)
     */
    @PostMapping("/delete")
    public ResponseEntity<java.util.Map<String, Object>> delete(
            @RequestBody java.util.Map<String, Object> body) {

        @SuppressWarnings("unchecked")
        List<String> nos = body.get("dispatch_nos") instanceof List
            ? (List<String>) body.get("dispatch_nos")
            : java.util.Collections.emptyList();

        try {
            int deleted = psDispatchService.deleteDispatch(nos);
            return ResponseEntity.ok(java.util.Map.of(
                "ok", true,
                "deleted", deleted
            ));
        } catch (Exception e) {
            return ResponseEntity.ok(java.util.Map.of(
                "ok", false,
                "error", e.getMessage() == null ? "배차 삭제 실패" : e.getMessage()
            ));
        }
    }

    /**
     * 저장배차 불러오기 (편집용)
     * Flask: POST /api/ps-dispatch/load-for-edit
     *   입력 : { dispatch_nos: ["260728001T", ...] }
     *   출력 : { ok, count, vehicles:[...], search_rows:[...] }  (프론트 psopMergeRestoredVehicles 대응)
     *
     * ※ 프론트가 {ok, vehicles, search_rows} 를 직접 소비하므로 ApiResponse 로 감싸지 않고
     *    Map 그대로 반환한다.
     */
    @PostMapping("/load-for-edit")
    public ResponseEntity<java.util.Map<String, Object>> loadForEdit(
            @RequestBody java.util.Map<String, Object> body) {

        @SuppressWarnings("unchecked")
        List<String> nos = body.get("dispatch_nos") instanceof List
            ? (List<String>) body.get("dispatch_nos")
            : java.util.Collections.emptyList();

        return ResponseEntity.ok(psDispatchService.loadForEdit(nos));
    }
}
