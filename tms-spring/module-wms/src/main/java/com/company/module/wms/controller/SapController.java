package com.company.module.wms.controller;

import com.company.module.wms.service.SapRfcService;
import com.company.module.wms.service.SapService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * SAP 연동 Controller
 * Flask: /api/ps-sap/* → /api/ps-sap/*
 * /api/delivery/shppoint (납품처 출고예정)
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class SapController {

    private final SapService    sapService;
    private final SapRfcService sapRfcService;

    // ── SAP 연결 테스트 ────────────────────────────────────────────
    @GetMapping("/ps-sap/ping")
    public ResponseEntity<Map<String, Object>> ping() {
        return ResponseEntity.ok(sapRfcService.ping());
    }

    // ── 납품처 출고예정 포인트 조회 ────────────────────────────────
    @GetMapping("/delivery/shppoint")
    public ResponseEntity<Map<String, Object>> shppoint(
            @RequestParam(required = false) String wareky,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo) {
        return ResponseEntity.ok(sapService.shppoint(wareky, dateFrom, dateTo));
    }

    // ── SAP 선적 목록 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/list")
    public ResponseEntity<Map<String, Object>> sapList(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.sapList(body));
    }

    // ── SAP 선적 진단 (배차저장 선적번호 미조회 원인 확인) ──────────
    //   브라우저에서: GET /api/ps-sap/diag?stdlnr=260810007T
    //   TMS_SHPDI 실제 저장 여부 / TMS_SHPDH 조인 생존 여부 / RQSHPD 값을 JSON 으로 반환
    @GetMapping("/ps-sap/diag")
    public ResponseEntity<Map<String, Object>> sapDiag(@RequestParam String stdlnr) {
        return ResponseEntity.ok(sapRfcService.sapDiag(stdlnr));
    }

    // ── 분할이 필요한 공유 납품문서 (배차탭 선적목록 표시용) ────────
    //   {stdlnrs:[...]} → {ok, docs:{가선적번호:["납품문서 ↔ 상대 차량"]}}
    @PostMapping("/ps-sap/shared-docs")
    public ResponseEntity<Map<String, Object>> sharedDocs(@RequestBody Map<String, java.util.List<String>> body) {
        return ResponseEntity.ok(Map.of("ok", true,
            "docs", sapRfcService.sharedDocs(body.getOrDefault("stdlnrs", java.util.List.of()))));
    }

    // ── 적재뷰 타이틀 (차량번호·SAP 선적번호) ───────────────────────
    @GetMapping("/ps-sap/load-title")
    public ResponseEntity<Map<String, Object>> loadViewTitle(@RequestParam String stdlnr) {
        return ResponseEntity.ok(sapRfcService.loadViewTitle(stdlnr));
    }

    // ── SAP 선적 아이템 ────────────────────────────────────────────
    @PostMapping("/ps-sap/items")
    public ResponseEntity<Map<String, Object>> sapItems(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.sapItems(body));
    }

    // ── SAP 서류 목록 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/docs")
    public ResponseEntity<Map<String, Object>> sapDocs(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.sapDocs(body));
    }

    // ── SAP 차량 검색 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/vehicle-search")
    public ResponseEntity<Map<String, Object>> vehicleSearch(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.vehicleSearch(body));
    }

    // ── SAP 차량 배정 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/assign-vehicle")
    public ResponseEntity<Map<String, Object>> assignVehicle(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.assignVehicle(body));
    }

    // ── SAP 선적 생성 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/shipment-create")
    public ResponseEntity<Map<String, Object>> shipmentCreate(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.shipmentCreate(body));
    }

    // ── SAP 선적 삭제 ──────────────────────────────────────────────
    @PostMapping("/ps-sap/shipment-delete")
    public ResponseEntity<Map<String, Object>> shipmentDelete(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.shipmentDelete(body));
    }

    // ── 배차 삭제 (선택 가선적번호의 가배차 이력 삭제 → 재배차 복원) ──
    @PostMapping("/ps-sap/delete")
    public ResponseEntity<Map<String, Object>> sapDelete(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.sapDelete(body));
    }

    // ── ps-dispatch 추가 API (기존 Spring Boot 모듈 미구현 부분) ──
    // NOTE: GET /ps-dispatch/search 는 PsDispatchController 에서 처리 (중복 제거)

    @PostMapping("/ps-dispatch/auto")
    public ResponseEntity<Map<String, Object>> psAuto(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psAuto(body));
    }

    // ── 저장 전(수동·편집) 배차의 원지 적재 배치 — 적재뷰 미리보기용 ──
    @PostMapping("/ps-dispatch/load-layout")
    public ResponseEntity<Map<String, Object>> psLoadLayout(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psLoadLayout(body));
    }

    // NOTE: POST /ps-dispatch/load-for-edit 는 PsDispatchController 에서 처리
    //       (실제 운영 스키마 DISPATCH_NO 기반, dispatch_nos 입력 / vehicles·search_rows 반환)

    // NOTE: POST /ps-dispatch/delete 는 PsDispatchController 에서 처리 (중복 매핑 제거)
    //   [버그수정] 여기(SapController)의 psDelete 는 disp_h_id(단건, 구 스키마) 기반의
    //   구버전 임시 구현으로, PsDispatchController.delete(dispatch_nos 기반, 현 운영 스키마)와
    //   동일 경로(/api/ps-dispatch/delete)에 매핑되어 'Ambiguous handler methods' 오류를 유발했다.
    //   → SapController 의 psDelete 매핑을 제거하고 PsDispatchController 단일 구현으로 통일한다.

    @PostMapping("/ps-dispatch/split")
    public ResponseEntity<Map<String, Object>> psSplit(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psSplit(body));
    }

    /**
     * [WMS I/F 1회 호출] 모든 SAP 납품분할(ps-dispatch/split 을 skip_wms=true 로 호출) 완료 후,
     * 누적된 분할결과로 WMS 공통처리 API(TMS_IFC3012)를 '원본 납품문서 단위 1회' 모아서 호출한다.
     * 요청: { "splits": [ {SVBELN, ORG_SHPOKY, SPOSNR, SKUKEY, SPLIT_QTY}, ... ] }
     */
    @PostMapping("/ps-dispatch/split-flush-wms")
    public ResponseEntity<Map<String, Object>> psSplitFlushWms(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psSplitFlushWms(body));
    }

    @PostMapping("/ps-dispatch/update-item")
    public ResponseEntity<Map<String, Object>> psUpdateItem(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psUpdateItem(body));
    }

    @PostMapping("/ps-dispatch/create-manual")
    public ResponseEntity<Map<String, Object>> psCreateManual(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(sapService.psCreateManual(body));
    }
}
