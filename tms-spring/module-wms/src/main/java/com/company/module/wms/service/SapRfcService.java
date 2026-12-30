package com.company.module.wms.service;

import com.company.module.wms.config.SapJcoConfig;
import com.company.module.wms.config.SapJcoProperties;
import com.sap.conn.jco.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * SAP JCo 직접 연결 서비스
 *
 * ■ 연결 방식
 *   JCo 직접 연결 (sapjco3.jar + libsapjco3.so)
 *   JCoDestinationManager.getDestination(DEST_NAME) → JCoFunction 실행
 *
 * ■ 호출 RFC
 *   Z_TMS_SHIPMENT_CRDL — SAP 선적 생성/삭제
 *     IMPORT: I_GUBUN (C=생성/D=삭제), I_TKNUM (삭제 시 선적번호)
 *     TABLE:  T_VBELN (납품문서 목록, 생성 시)
 *     EXPORT: E_TKNUM (생성된 선적번호), E_RETURN (결과 메시지)
 *
 * ■ Mock 모드
 *   sap.jco.mock=true 시 JCo 연결 없이 더미 응답 반환
 *
 * ■ 서버 환경 필수 조건
 *   - /data/tms/app/libs/sapjco3.jar
 *   - /data/tms/app/libs/libsapjco3.so
 *   - systemd ExecStart 에 -Djava.library.path=/data/tms/app/libs 추가
 */
@Slf4j
@Service
public class SapRfcService {

    private static final String RFC_SHIPMENT = "Z_TMS_SHIPMENT_CRDL";
    /** 납품분할 RFC — TABLES T_DATA(STRUCTURE ZSDS112) 단일 인터페이스.
     *  INPUT : SVBELN(분할대상 납품문서), SPOSNR(납품품목번호), SKUKEY(자재코드), SPLIT_QTY(분할수량)
     *  RETURN: SVBELN_O(SAP 채번 분할 납품문서), MSGTY('S'/'E'), MSG(메시지) */
    private static final String RFC_DELIVERY_SPLIT = "Z_TMS_DELIVERY_SPLIT";

    private static final DateTimeFormatter YMDFORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter HMSFORMAT = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter LOG_TS   = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /**
     * RFC / WMS API 호출·에러 로그를 기록할 파일.
     * -Dtms.stdout.log=/path/STDOUT.LOG 로 지정 가능. 미지정 시 작업 디렉터리 기준.
     */
    private static final String STDOUT_LOG_PATH =
        System.getProperty("tms.stdout.log",
            System.getenv().getOrDefault("TMS_STDOUT_LOG", "STDOUT.LOG"));

    /**
     * WMS 공통처리 API URL (선적생성/삭제 후 WMS 동기화).
     *
     * ※ 개발환경: 도메인(https://wmsdev.kleannara.com, 443)은 WAS 서버(10.2.14.x)에서
     *   방화벽 차단되어 connect timeout 발생함(2026-07 확인).
     *   실제 도달 가능한 주소인 http://10.2.14.190:8182 (= wmsdev 도메인 실서버, HTTP/8182)
     *   를 기본값으로 사용한다.
     *   → 추후 방화벽에서 443 이 개방되면 -Dtms.wms.ifc.url.dev=... 로 도메인으로 되돌릴 수 있음.
     *
     * 오버라이드:
     *   -Dtms.wms.ifc.url.prod=<url>  / 환경변수 TMS_WMS_IFC_URL_PROD
     *   -Dtms.wms.ifc.url.dev=<url>   / 환경변수 TMS_WMS_IFC_URL_DEV
     */
    private static final String WMS_IFC_URL_PROD =
        System.getProperty("tms.wms.ifc.url.prod",
            System.getenv().getOrDefault("TMS_WMS_IFC_URL_PROD",
                "https://wms.kleannara.com/common/tmsApi/json/WMS_IFC301.data"));
    /** WMS 공통처리 API — 개발 (도메인 443 방화벽 차단 → 도달 가능한 IP:8182 사용) */
    private static final String WMS_IFC_URL_DEV  =
        System.getProperty("tms.wms.ifc.url.dev",
            System.getenv().getOrDefault("TMS_WMS_IFC_URL_DEV",
                "http://10.2.14.190:8182/common/tmsApi/json/WMS_IFC301.data"));

    /**
     * 납품분할 전용 WMS 공통처리 API URL (TMS_IFC3012).
     *
     * ※ 납품분할(PS배차 최적화)은 선적생성/삭제(WMS_IFC301)와 다른 인터페이스인
     *   TMS_IFC3012 를 호출한다. (2026-09 운영 확인)
     *   SAP RFC(Z_TMS_DELIVERY_SPLIT) 정상 처리 후 이 API 로 WMS 에 분할 결과를 반영한다.
     *   WMS 개발서버: http://10.2.14.190:8182 (HTTP, 포트 8182)
     *
     * 오버라이드:
     *   -Dtms.wms.split.ifc.url=<url> / 환경변수 TMS_WMS_SPLIT_IFC_URL
     */
    private static final String WMS_SPLIT_IFC_URL =
        System.getProperty("tms.wms.split.ifc.url",
            System.getenv().getOrDefault("TMS_WMS_SPLIT_IFC_URL",
                "http://10.2.14.190:8182/common/tmsApi/json/TMS_IFC3012.data"));

    /**
     * WMS_IFC301 호출용 HTTP 클라이언트 (JDK 내장).
     * ※ WMS 서버(https, 사내 IP/자체서명 인증서)와 통신하므로
     *   Flask 의 requests(verify=False) 와 동일하게 인증서 검증을 생략한 SSLContext 를 사용한다.
     *   (사내 폐쇄망 전용 인터페이스 — 외부 노출 없음)
     */
    private static final HttpClient HTTP = buildInsecureHttpClient();

    /**
     * WMS 공통처리 API(WMS_IFC301 / TMS_IFC3012) 응답대기(read/response) 타임아웃.
     *   연결(connect)은 HttpClient.connectTimeout=90초, 응답대기는 이 값(90초)을 적용한다.
     *   [요청] WMS API TIMEOUT 을 모두 90초로 변경. (read: 20초 → 90초)
     *     사유: SAP RFC 납품분할(TMS_IFC3012)은 WMS 에서 SAP RFC 정상 처리됐으나
     *           응답 반환까지 20초를 초과해 TMS 측 read timeout(HttpTimeoutException)이
     *           발생함 → 응답대기 한도를 90초로 상향.
     *   초과 시 HttpTimeout → '연결은 됐으나 WMS 서버 응답이 지연/무응답(read timeout)' 진단 반환.
     */
    private static final Duration WMS_API_READ_TIMEOUT = Duration.ofSeconds(90);

    /** 자체서명 인증서 허용(verify=False 상당) HTTP 클라이언트 생성 */
    private static HttpClient buildInsecureHttpClient() {
        try {
            javax.net.ssl.TrustManager[] trustAll = new javax.net.ssl.TrustManager[] {
                new javax.net.ssl.X509TrustManager() {
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
                    public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                    public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                }
            };
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new java.security.SecureRandom());
            // 호스트네임 검증도 완화 (사내 IP 접속 대응)
            System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");
            return HttpClient.newBuilder()
                // [요청] WMS API TIMEOUT 을 모두 90초로 변경. (connect: 5초 → 90초)
                .connectTimeout(Duration.ofSeconds(90))
                // 리다이렉트(3xx) 를 클라이언트가 자동 추종하면 POST → GET 으로 바뀌어
                // WMS 측에 'GET not supported' 오류가 발생하므로 자동 추종 금지.
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(sc)
                .build();
        } catch (Exception e) {
            // SSLContext 구성 실패 시 기본 클라이언트로 폴백
            return HttpClient.newBuilder()
                // [요청] WMS API TIMEOUT 을 모두 90초로 변경. (connect: 5초 → 90초)
                .connectTimeout(Duration.ofSeconds(90))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        }
    }

    // Mock 선적번호 채번용 카운터
    private static final AtomicLong MOCK_SEQ = new AtomicLong(
        System.currentTimeMillis() % 10_000_000L
    );

    /** Oracle WMS — KNRAWMS 테이블 (TMS_SHPDI/TMS_SHPDH 등, 선적 생성/삭제에 미사용) */
    private final JdbcTemplate       wmsJdbc;
    /** MariaDB TMS — TMS_PS_DISPATCH_H/D, VHCMA (배차 조회/확정) */
    private final JdbcTemplate       tmsJdbc;
    private final SapJcoProperties   jcoProps;
    /** 적재뷰(3D) 제약조건 기반 배치 산출 재사용 — SAP선적탭/배차탭 3D 통일용 */
    private final AutoDispatchService autoDispatchService;

    public SapRfcService(
            @Qualifier("wmsJdbcTemplate") JdbcTemplate wmsJdbc,
            @Qualifier("tmsJdbcTemplate") JdbcTemplate tmsJdbc,
            SapJcoProperties jcoProps,
            AutoDispatchService autoDispatchService) {
        this.wmsJdbc  = wmsJdbc;
        this.tmsJdbc  = tmsJdbc;
        this.jcoProps = jcoProps;
        this.autoDispatchService = autoDispatchService;
    }

    // ════════════════════════════════════════════════════════════════
    //  선적 생성 (GUBUN='C')
    // ════════════════════════════════════════════════════════════════

    /**
     * SAP 선적생성 (I_GUBUN='C').
     * Flask api_ps_sap_shipment_create 이식.
     *
     * body : { stknums: [STDLNR(=DISPATCH_NO), ...] }  ← 가선적번호 목록(1건 이상)
     *   가선적번호(STDLNR) 단위로:
     *     1) TMS_SHPDI 에서 SAP납품문서(SVBELN) 목록 조회 → T_VBELN
     *     2) RFC Z_TMS_SHIPMENT_CRDL(I_GUBUN='C') 호출
     *     3) RFC 성공 시 WMS_IFC301 공통처리 API 호출
     *     4) TMS_PS_DISPATCH_H.STKNUM = E_TKNUM (SAP선적번호) 기록
     *
     * 반환 : { ok, results:[{stdlnr, ok, tknum, mock, message, svbeln_cnt, wms_result, db_update_err, env}], env }
     */
    @Transactional
    public Map<String, Object> shipmentCreate(Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Object> stknumsRaw = (List<Object>) body.get("stknums");
        if (stknumsRaw == null || stknumsRaw.isEmpty()) return err("stknums 필수");

        // [B안] 중복 SVBELN(원지 롤 분할로 공유된 납품문서)을 선적생성 직전에
        //   SAP 납품분할(Z_TMS_DELIVERY_SPLIT)로 자동 분리할지 여부.
        //   - 기본값 true: 공유 납품문서를 가선적별로 분리하여 '가선적 N개 = 선적 N개' 보장.
        //   - false 로 명시하면 기존 동작(A안: 중복 시 즉시 차단 + 원인 안내)만 수행.
        //   운영 담당자가 통제할 수 있도록 요청 파라미터로 노출(auto_split).
        boolean autoSplit = !Boolean.FALSE.equals(parseBool(body.get("auto_split"), true));

        String env   = detectEnv();
        String today = LocalDate.now().format(YMDFORMAT);
        List<Map<String, Object>> results = new ArrayList<>();

        // ════════════════════════════════════════════════════════════════
        //  [사전 진단] 중복 SVBELN(납품문서) 교차 감지
        // ----------------------------------------------------------------
        //  SAP 선적(shipment)은 "납품문서(SVBELN)" 단위로 생성되며, 하나의 납품문서는
        //  SAP 에서 선적을 1개만 가질 수 있다. 그런데 원지 롤 분할(splitTmsShpdiRow)은
        //  신규 분할 행의 SVBELN 을 원본 그대로 복제하므로, 서로 다른 가선적번호(STDLNR)가
        //  동일 SVBELN 을 공유하게 된다. 이 경우 먼저 처리된 STDLNR 이 선적을 선점하면
        //  뒤따르는 STDLNR 은 SAP 가 "선적문서가 생성된 납품문서가 존재합니다"로 거부한다.
        //  → 처리 루프에 앞서 입력된 모든 STDLNR 의 SVBELN 매핑을 한 번에 조회하고,
        //    "동일 SVBELN 이 2개 이상의 STDLNR 에 걸친" 충돌 상황을 사전에 식별해 둔다.
        //    (실제 교차처리는 운영에서만 검증 가능하므로, 여기서는 사전 진단/명확한
        //     원인 메시지 제공에 집중한다. SAP 납품분할 선행은 별도 조치로 안내.)
        List<String> inputStdlnrs = new ArrayList<>();
        for (Object o : stknumsRaw) {
            String s = str(o);
            if (!s.isEmpty() && !inputStdlnrs.contains(s)) inputStdlnrs.add(s);
        }
        // svbeln -> (해당 SVBELN 을 사용하는 STDLNR 집합)
        Map<String, java.util.LinkedHashSet<String>> svbelnToStdlnrs = new LinkedHashMap<>();
        if (!inputStdlnrs.isEmpty()) {
            try {
                String inClause = inputStdlnrs.stream()
                    .map(x -> "?").collect(Collectors.joining(","));
                // [2단계] 선적생성 루프와 같은 기준(resolveShipDocs)으로 납품문서를 모은다.
                //   이미 SAP 분할된 구원본 조각을 공유로 오인해 재분할하는 것을 막는다.
                for (String sd : inputStdlnrs) {
                    for (String sv : resolveShipDocs(sd).all()) {
                        svbelnToStdlnrs.computeIfAbsent(sv, k -> new java.util.LinkedHashSet<>()).add(sd);
                    }
                }
                // 교차(충돌) 로그
                for (Map.Entry<String, java.util.LinkedHashSet<String>> e : svbelnToStdlnrs.entrySet()) {
                    if (e.getValue().size() > 1) {
                        stdoutLog("[shipment-create][사전진단] 납품문서 중복: SVBELN=" + e.getKey()
                                + " 가 다수 가선적번호에 걸침 → " + e.getValue()
                                + " (원지 롤 분할로 SVBELN 공유 추정. SAP 납품분할 선행 필요)");

                        // ── [B안 설계 근거 수집] 중복 SVBELN 의 품목(SHPOIT=SPOSNR)별·가선적별
                        //    수량(QTSHPO) 분배 상세를 로깅한다. 운영에서 Z_TMS_DELIVERY_SPLIT 의
                        //    입력(SVBELN/SPOSNR/SKUKEY/SPLIT_QTY)을 정확히 구성하기 위한 근거.
                        //    ※ 조회/로깅 전용 — DB 변경 없음. SAP RFC 호출 없음.
                        try {
                            List<Map<String, Object>> items = wmsJdbc.queryForList(
                                "SELECT SI.STDLNR, SI.SHPOIT, SI.SKUKEY, SI.QTSHPO, SI.UOMKEY " +
                                "FROM KNRAWMS.TMS_SHPDI SI " +
                                "WHERE SI.SVBELN=? AND SI.STDLNR IN (" + inClause + ") " +
                                "ORDER BY SI.SHPOIT, SI.STDLNR",
                                buildArgs(e.getKey(), inputStdlnrs)
                            );
                            StringBuilder sb = new StringBuilder();
                            sb.append("[shipment-create][사전진단-상세] SVBELN=").append(e.getKey())
                              .append(" 품목/가선적별 수량 분배 (Z_TMS_DELIVERY_SPLIT 입력 설계 근거):")
                              .append(System.lineSeparator());
                            for (Map<String, Object> it : items) {
                                sb.append("    - SPOSNR(SHPOIT)=").append(str(it.get("SHPOIT")))
                                  .append(", SKUKEY=").append(str(it.get("SKUKEY")))
                                  .append(", STDLNR=").append(str(it.get("STDLNR")))
                                  .append(", QTSHPO=").append(str(it.get("QTSHPO")))
                                  .append(" ").append(str(it.get("UOMKEY")))
                                  .append(System.lineSeparator());
                            }
                            stdoutLog(sb.toString());
                        } catch (Exception detEx) {
                            stdoutLog("[shipment-create][사전진단-상세-SKIP] SVBELN=" + e.getKey()
                                    + " 품목분배 조회 실패: " + detEx.getMessage());
                        }
                    }
                }
            } catch (Exception preEx) {
                // 사전 진단 실패는 치명적이지 않음 — 기존 루프 로직으로 진행
                stdoutLog("[shipment-create][사전진단-SKIP] 중복 SVBELN 조회 실패: " + preEx.getMessage());
            }
        }
        // ════════════════════════════════════════════════════════════════
        //  [A안] 사전 납품분할 (선적생성 루프 이전에 일괄 선행)
        // ----------------------------------------------------------------
        //  [개발의도] "납품분할 처리 우선 후 선적 생성".
        //  [SAP 전제조건] Z_TMS_DELIVERY_SPLIT 는 '선적이 아직 생성되지 않은 납품문서'만
        //    분할 가능. 선적이 걸린 뒤 분할하면 SAP 가 '수량변경 실패'로 거부한다.
        //  [기존 문제] 선적생성 루프 안에서 '충돌이 난 뒤에야 사후 분할' 하는 구조라,
        //    먼저 온 가선적이 공유 SVBELN 으로 선적을 선점해버린 뒤에 다음 가선적이
        //    분할을 시도 → 이미 선적이 걸려 '수량변경 실패' 발생(가선적 3개 중 2개만 선적).
        //  [해결] 선적을 1건도 만들기 전에, 하나의 SVBELN 을 2개 이상 가선적이 공유하는
        //    경우(= svbelnToStdlnrs size>1) 첫 가선적은 원본 유지, 2번째부터 사전 분할하여
        //    각 가선적이 고유 SVBELN 을 갖게 한다. 분할로 TMS_SHPDI.SVBELN 이 갱신되므로
        //    아래 선적생성 루프의 'SELECT DISTINCT SVBELN' 이 자동으로 새 SVBELN 을 읽는다.
        //  ※ SPLIT_QTY = 분리해 나갈 수량(해당 가선적의 QTSHPO). 2번째~N번째 가선적을
        //    각각 분리하면 원본(첫 가선적)에는 나머지 수량이 남아 합계가 원본 총량과 일치.
        // ════════════════════════════════════════════════════════════════
        // SVBELN -> 사전분할 결과(가선적별 신규 SVBELN) 보관 (results 요약용)
        List<Map<String, Object>> preSplitSummary = new ArrayList<>();
        // [중복 분할 방지 가드] 이번 호출 안에서 '이미 사전분할을 시도한 (STDLNR|원본SVBELN)'
        //   조합을 추적한다. 하나의 가선적(STDLNR)이 여러 공유그룹에 얽혀도 '같은 원본 SVBELN'
        //   을 2번 분할 요청하면 두 번째는 원본 수량이 소진돼 'E: 분할수량이 실제 납품수량보다
        //   많습니다' 를 유발한다. 동일 (STDLNR,SVBELN) 재분할을 스킵해 이중 분할을 막는다.
        java.util.Set<String> preSplitDone = new java.util.HashSet<>();
        // 분할에 실패한 공유 문서(SVBELN → 사유). 이 문서로 선적하면 다른 차량 품목까지 실린다.
        Map<String, String> preSplitFailed = new LinkedHashMap<>();
        if (autoSplit && !svbelnToStdlnrs.isEmpty()) {
            for (Map.Entry<String, java.util.LinkedHashSet<String>> e : svbelnToStdlnrs.entrySet()) {
                String sharedSv = e.getKey();
                // 입력된 가선적 순서(stknumsRaw)를 기준으로 공유 STDLNR 을 정렬 →
                //   '첫 번째' 가선적은 원본 SVBELN 유지, 2번째부터 분할(결정적 처리 순서).
                List<String> ownerStdlnrs = new ArrayList<>();
                for (Object so : stknumsRaw) {
                    String sd = str(so);
                    if (!sd.isEmpty() && e.getValue().contains(sd) && !ownerStdlnrs.contains(sd)) {
                        ownerStdlnrs.add(sd);
                    }
                }
                // 한 대만 선택했어도 다른 차량·미배차 품목이 같은 문서에 있으면 분할해야 한다.
                if (ownerStdlnrs.size() <= 1 && !heldOutside(sharedSv, ownerStdlnrs)) continue;

                // 한 가선적은 원본번호(잔량)를 유지하고 나머지만 분할한다. 선택하지 않은 가선적·미배차 행이
                // 같은 문서를 쓰면 원본은 그쪽에 남아야 하므로 선택한 가선적을 모두 분할한다.
                String keeper = chooseDocKeeper(sharedSv, ownerStdlnrs);
                stdoutLog("[shipment-create][사전분할] 공유 SVBELN=" + sharedSv + " 보유 가선적=" + ownerStdlnrs
                        + " → 원본유지=" + (keeper == null ? "(선택 외 보유분)" : keeper));

                for (String splitStdlnr : ownerStdlnrs) {
                    if (splitStdlnr.equals(keeper)) continue;
                    // [가드] 동일 (STDLNR,원본SVBELN) 재분할 스킵 — 이중 분할로 인한 수량초과 방지
                    String dedupKey = splitStdlnr + "|" + sharedSv;
                    if (!preSplitDone.add(dedupKey)) {
                        stdoutLog("[shipment-create][사전분할-스킵] 이미 분할 시도한 조합 "
                                + "stdlnr=" + splitStdlnr + " SVBELN=" + sharedSv + " → 재분할 생략");
                        continue;
                    }
                    Map<String, Object> sp = splitSharedSvbelnForStdlnr(splitStdlnr, sharedSv);
                    Map<String, Object> summ = new LinkedHashMap<>();
                    summ.put("stdlnr", splitStdlnr);
                    summ.put("org_svbeln", sharedSv);
                    summ.put("ok", sp.get("ok"));
                    summ.put("partial", sp.get("partial"));   // 일부 품목만 성공(성공분 반영됨)
                    summ.put("new_svbeln", sp.get("newSvbeln"));
                    summ.put("msg", sp.get("msg"));
                    summ.put("mock", sp.get("mock"));
                    preSplitSummary.add(summ);
                    if (!Boolean.TRUE.equals(sp.get("ok"))) preSplitFailed.put(sharedSv, splitStdlnr + ": " + str(sp.get("msg")));

                    if (Boolean.TRUE.equals(sp.get("ok"))) {
                        stdoutLog("[shipment-create][사전분할-성공] stdlnr=" + splitStdlnr
                                + " " + sharedSv + " → " + str(sp.get("newSvbeln")));
                    } else if (Boolean.TRUE.equals(sp.get("partial"))) {
                        // 부분성공: 성공 품목은 SAP·TMS 반영 완료, 실패 품목만 재시도 필요
                        stdoutLog("[shipment-create][사전분할-부분성공] stdlnr=" + splitStdlnr
                                + " SVBELN=" + sharedSv + " msg=" + str(sp.get("msg")));
                    } else {
                        stdoutLog("[shipment-create][사전분할-실패] stdlnr=" + splitStdlnr
                                + " SVBELN=" + sharedSv + " msg=" + str(sp.get("msg")));
                    }
                }
            }
        }

        // 이번 호출 안에서 이미 선적이 "선점(생성 성공)"된 SVBELN 추적
        //  value = 선점한 STDLNR (진단 메시지에 어느 가선적번호가 먼저 가져갔는지 표시)
        //  ※ [A안] 사전분할이 정상 수행되면 공유가 해소되어 이 선점/사후분할 경로는
        //    거의 타지 않지만, 사전분할 실패/부분성공·동시성 대비 안전장치로 유지한다.
        Map<String, String> claimedSvbeln = new LinkedHashMap<>();

        for (Object o : stknumsRaw) {
            String stdlnr = str(o);
            if (stdlnr.isEmpty()) continue;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("stdlnr", stdlnr);
            row.put("env", env);

            try {
                // 1) 해당 가선적번호의 SAP납품문서(SVBELN) 목록 조회 (Oracle KNRAWMS → wmsJdbc)
                //   STDLNR 직접 채번행 + SAP 분할 매핑으로 승계되는 신규행(STDLNR 공백).
                //   사전분할로 SVBELN 이 바뀌었을 수 있으므로 여기서 다시 조회한다.
                ShipDocs docs = resolveShipDocs(stdlnr);
                List<String> vbelnList = docs.all();
                if (!docs.inherited.isEmpty() || !docs.superseded.isEmpty() || !docs.missing.isEmpty()) {
                    stdoutLog("[shipment-create][승계] stdlnr=" + stdlnr + " 직접=" + docs.direct
                            + " 승계=" + docs.inherited + " 구원본제외=" + docs.superseded
                            + " 미반영=" + docs.missing);
                    row.put("inherited_svbelns", docs.inherited);
                }

                // 배차에 실린 문서가 하나라도 없으면 일부만 선적되므로 RFC 호출 전에 중단한다.
                if (!docs.missing.isEmpty()) {
                    row.put("ok", false);
                    row.put("svbeln_cnt", vbelnList.size());
                    row.put("message", "배차된 납품문서 " + String.join(", ", docs.missing)
                        + " 가 WMS 에 아직 반영되지 않았거나 삭제·취소된 상태여서 선적생성을 중단했습니다. "
                        + "WMS 상태를 확인한 뒤 다시 시도하세요.");
                    results.add(row);
                    continue;
                }

                if (vbelnList.isEmpty()) {
                    stdoutLog("[shipment-create][SKIP] stdlnr=" + stdlnr + " SVBELN 없음");
                    row.put("ok", false);
                    row.put("message", "SAP납품문서(SVBELN)가 없습니다.");
                    results.add(row);
                    continue;
                }

                String unsplit = vbelnList.stream().filter(preSplitFailed::containsKey)
                    .map(sv -> sv + " (" + preSplitFailed.get(sv) + ")").collect(Collectors.joining(", "));
                if (!unsplit.isEmpty()) {
                    stdoutLog("[shipment-create][사전분할-차단] stdlnr=" + stdlnr + " " + unsplit);
                    row.put("ok", false);
                    row.put("svbeln_cnt", vbelnList.size());
                    row.put("message", "여러 차량이 함께 쓰는 납품문서의 SAP 분할에 실패하여 선적생성을 중단했습니다: " + unsplit);
                    results.add(row);
                    continue;
                }

                // 1-1) [중복 감지] 이 가선적번호의 SVBELN 중, 다른 가선적번호가 이미
                //      이번 호출에서 선적을 선점한 것이 있는지 확인한다.
                List<String> conflictSvbelns = new ArrayList<>();
                List<String> conflictMsgs = new ArrayList<>();
                for (String sv : vbelnList) {
                    String claimedBy = claimedSvbeln.get(sv);
                    if (claimedBy != null && !claimedBy.equals(stdlnr)) {
                        conflictSvbelns.add(sv);
                        conflictMsgs.add("납품문서 " + sv + " → 가선적번호 " + claimedBy + " 가 선점");
                    }
                }

                if (!conflictMsgs.isEmpty()) {
                    String detail = String.join(" / ", conflictMsgs);

                    // ── [B안] auto_split=true 이면: 차단 대신 SAP 납품분할(Z_TMS_DELIVERY_SPLIT)을
                    //    선행하여 이 가선적의 공유 납품문서를 새 SVBELN 으로 분리한 뒤 선적생성을 계속한다.
                    if (autoSplit) {
                        stdoutLog("[shipment-create][자동납품분할] stdlnr=" + stdlnr
                                + " 공유납품문서=" + conflictSvbelns + " → 납품분할 선행 시도");
                        List<Map<String, Object>> splitDetails = new ArrayList<>();
                        boolean splitAllOk = true;
                        for (String sv : conflictSvbelns) {
                            Map<String, Object> sp = splitSharedSvbelnForStdlnr(stdlnr, sv);
                            splitDetails.add(sp);
                            if (Boolean.TRUE.equals(sp.get("ok"))) {
                                String newSv = str(sp.get("newSvbeln"));
                                // 선적생성에 사용할 납품문서목록을 분리된 신규 SVBELN 으로 교체
                                vbelnList.remove(sv);
                                if (!newSv.isEmpty() && !vbelnList.contains(newSv)) vbelnList.add(newSv);
                            } else {
                                splitAllOk = false;
                            }
                        }
                        row.put("auto_split", true);
                        row.put("auto_split_detail", splitDetails);

                        if (!splitAllOk) {
                            // 분할 실패 → 안전하게 이 가선적은 실패 처리(선적생성 미시도)
                            String spMsg = splitDetails.stream()
                                .map(d -> str(d.get("msg"))).filter(s -> !s.isEmpty())
                                .collect(Collectors.joining(" / "));
                            stdoutLog("[shipment-create][자동납품분할-실패] stdlnr=" + stdlnr + " " + spMsg);
                            row.put("ok", false);
                            row.put("svbeln_cnt", vbelnList.size());
                            row.put("dup_svbeln", true);
                            row.put("message",
                                "공유 납품문서의 SAP 납품분할에 실패하여 선적생성을 중단했습니다. ("
                                + spMsg + ") 운영 담당자 확인이 필요합니다.");
                            results.add(row);
                            continue;
                        }
                        stdoutLog("[shipment-create][자동납품분할-성공] stdlnr=" + stdlnr
                                + " 분리 후 납품문서목록=" + vbelnList);
                        // 분할 성공 → 아래 2) 선적생성 로직을 그대로 계속 진행
                    } else {
                        // ── [A안] auto_split=false: 기존 동작 — 즉시 차단 + 원인 안내 ──
                        stdoutLog("[shipment-create][중복차단] stdlnr=" + stdlnr + " " + detail);
                        row.put("ok", false);
                        row.put("svbeln_cnt", vbelnList.size());
                        row.put("dup_svbeln", true);
                        row.put("message",
                            "동일 납품문서가 다른 가선적번호에 이미 배정되어 선적생성이 불가합니다. "
                            + "(" + detail + ") "
                            + "원지 롤 분할로 하나의 납품문서가 여러 차량에 공유된 상태입니다. "
                            + "SAP 납품분할을 먼저 수행하여 가선적번호별로 납품문서를 분리한 뒤 선적생성하세요.");
                        results.add(row);
                        continue;
                    }
                }

                // 2) RFC 호출 (I_GUBUN='C', T_VBELN=납품문서목록)
                stdoutLog("[shipment-create][RFC-REQ] stdlnr=" + stdlnr
                        + " gubun=C vbeln=" + vbelnList);
                Map<String, Object> rfc = callSapRfcShipment("C", vbelnList, "");
                boolean rfcOk  = Boolean.TRUE.equals(rfc.get("ok"));
                String  tknum  = str(rfc.get("E_TKNUM"));
                boolean isMock = Boolean.TRUE.equals(rfc.get("mock"));
                String  msg    = rfcMessage(rfc);
                stdoutLog("[shipment-create][RFC-RES] stdlnr=" + stdlnr
                        + " ok=" + rfcOk + " tknum=" + tknum + " mock=" + isMock + " msg=" + msg);

                row.put("ok", rfcOk);
                row.put("tknum", tknum);
                row.put("mock", isMock);
                row.put("svbeln_cnt", vbelnList.size());

                // 2-1) 선적 생성에 성공한 SVBELN 은 이번 호출 안에서 "선점" 으로 기록한다.
                //      이후 동일 SVBELN 을 공유하는 다른 가선적번호는 1-1 사전 방어에서
                //      명확한 원인 메시지로 즉시 차단된다. (SAP 모호 메시지 방지)
                if (rfcOk) {
                    for (String sv : vbelnList) {
                        claimedSvbeln.putIfAbsent(sv, stdlnr);
                    }
                }

                // 3) RFC 성공 시 WMS_IFC301 호출 + SAP 선적번호(TMS_SHPDI.STKNUM) 기록
                // ※ SAP 선적번호는 TMS_SHPDI.STKNUM 에 저장한다. (운영 TMS_PS_DISPATCH_H 에는
                //   STKNUM 컬럼이 없어 조회/저장 모두 TMS_SHPDI.STKNUM 을 사용)
                if (rfcOk) {
                    if (!tknum.isEmpty()) {
                        Map<String, Object> wms = callWmsIfc301(stdlnr, tknum, "C", env);
                        row.put("wms_result", wms);
                        try {
                            // SAP 선적번호(tknum=E_TKNUM)를 TMS_SHPDI.STKNUM 에 기록.
                            //   [자료형] STDLNR 은 VARCHAR2(30) — 공백 패딩되지 않으므로
                            //   컬럼을 raw 그대로 두고 파라미터(strip)와 등가 비교한다. (인덱스 사용)
                            int updated = wmsJdbc.update(
                                "UPDATE KNRAWMS.TMS_SHPDI SET STKNUM=?, LMODAT=?, LMOUSR='WEB' " +
                                "WHERE STDLNR=?",
                                tknum, today, stdlnr
                            );
                            // 승계행은 STDLNR 이 공백이라 위 UPDATE 에 안 걸린다 → SVBELN 으로 STKNUM 만 기록.
                            if (!docs.inherited.isEmpty()) {
                                List<Object> inhArgs = new ArrayList<>(List.of(tknum, today));
                                inhArgs.addAll(docs.inherited);
                                int inhUpdated = wmsJdbc.update(
                                    "UPDATE KNRAWMS.TMS_SHPDI SET STKNUM=?, LMODAT=?, LMOUSR='WEB' " +
                                    "WHERE SVBELN IN (" + placeholders(docs.inherited.size()) + ") " +
                                    "AND TRIM(STDLNR) IS NULL AND STATIT NOT IN ('FCO','FCN')",
                                    inhArgs.toArray());
                                updated += inhUpdated;
                                stdoutLog("[shipment-create][DB] stdlnr=" + stdlnr + " 승계행 STKNUM 갱신="
                                        + inhUpdated + "건 " + docs.inherited);
                            }
                            row.put("stknum_updated", updated);
                            stdoutLog("[shipment-create][DB] stdlnr=" + stdlnr
                                    + " tknum=" + tknum + " STKNUM 갱신=" + updated + "건");
                            log.info("[shipment-create] TMS_SHPDI.STKNUM 갱신 stdlnr={} tknum={} → {}건",
                                stdlnr, tknum, updated);
                        } catch (Exception dbEx) {
                            row.put("db_update_err", dbEx.getMessage());
                            stdoutLog("[shipment-create][DB-ERR] stdlnr=" + stdlnr
                                    + " tknum=" + tknum + " error=" + dbEx.getMessage());
                            log.error("[shipment-create] TMS_SHPDI STKNUM 업데이트 실패: {} / stdlnr={} tknum={}",
                                dbEx.getMessage(), stdlnr, tknum);
                        }
                    } else {
                        msg = (msg + " [경고: SAP TKNUM 미반환]").trim();
                    }
                }
                row.put("message", msg);
            } catch (Exception ex) {
                stdoutLog("[shipment-create][EXC] stdlnr=" + stdlnr + " error=" + ex.getMessage());
                log.error("선적생성 처리 오류: stdlnr={}, msg={}", stdlnr, ex.getMessage(), ex);
                row.put("ok", false);
                row.put("message", ex.getMessage());
            }
            results.add(row);
        }

        boolean allOk = !results.isEmpty() && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")));

        // ── 중복 SVBELN 교차(충돌) 요약: 다수 가선적번호가 공유한 납품문서 목록 ──
        //    프론트가 "왜 일부만 성공했는지" 를 한눈에 안내할 수 있도록 함께 반환한다.
        List<Map<String, Object>> dupGroups = new ArrayList<>();
        for (Map.Entry<String, java.util.LinkedHashSet<String>> e : svbelnToStdlnrs.entrySet()) {
            if (e.getValue().size() > 1) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("svbeln", e.getKey());
                g.put("stdlnrs", new ArrayList<>(e.getValue()));
                dupGroups.add(g);
            }
        }

        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", allOk);
        ret.put("results", results);
        ret.put("env", env);
        // [A안] 선적생성 전에 수행한 사전 납품분할 요약 (성공/실패 가선적별)
        if (!preSplitSummary.isEmpty()) {
            ret.put("pre_split", preSplitSummary);
            boolean preSplitAllOk = preSplitSummary.stream()
                .allMatch(s -> Boolean.TRUE.equals(s.get("ok")));
            if (!preSplitAllOk) {
                ret.put("pre_split_notice",
                    "일부 공유 납품문서의 사전 납품분할에 실패했습니다. 해당 가선적은 "
                    + "선적생성이 거부될 수 있으니 SAP 납품분할 상태를 확인하세요.");
            }
        }
        if (!dupGroups.isEmpty()) {
            ret.put("dup_svbeln_groups", dupGroups);
            ret.put("dup_svbeln_notice",
                "일부 가선적번호가 동일 SAP 납품문서를 공유하여(원지 롤 분할 등) 선적생성이 거부되었습니다. "
                + "SAP 납품분할을 먼저 수행해 가선적번호별로 납품문서를 분리한 뒤 다시 선적생성하세요.");
        }
        return ret;
    }

    // ════════════════════════════════════════════════════════════════
    //  선적 삭제 (GUBUN='D')
    // ════════════════════════════════════════════════════════════════

    /**
     * SAP 선적삭제 (I_GUBUN='D').
     * Flask api_ps_sap_shipment_delete 이식.
     *
     * body : { items: [{ stdlnr, tknum }, ...] }
     *   - stdlnr : 가선적번호 (DISPATCH_NO)
     *   - tknum  : SAP 선적번호 (= 선적목록의 "SAP 선적번호" 컬럼값, TMS_PS_DISPATCH_H.STKNUM)
     *   가선적번호 단위로:
     *     1) RFC Z_TMS_SHIPMENT_CRDL(I_GUBUN='D', I_TKNUM=선적번호) 호출
     *     2) RFC 성공 시 WMS_IFC301 공통처리 API 호출
     *     3) TMS_PS_DISPATCH_H.STKNUM = NULL 초기화
     *
     * 반환 : { ok, results:[{stdlnr, tknum, ok, mock, message, wms_result, db_update_err, env}], env }
     */
    @Transactional
    public Map<String, Object> shipmentDelete(Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        if (items == null || items.isEmpty()) return err("items 필수 [{stdlnr, tknum}, ...]");

        String env   = detectEnv();
        String today = LocalDate.now().format(YMDFORMAT);
        List<Map<String, Object>> results = new ArrayList<>();

        for (Map<String, Object> item : items) {
            String stdlnr = str(item.get("stdlnr"));
            String tknum  = str(item.get("tknum"));

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("stdlnr", stdlnr);
            row.put("tknum", tknum);
            row.put("env", env);

            if (tknum.isEmpty()) {
                row.put("ok", false);
                row.put("message", "SAP 선적번호(TKNUM)가 없습니다. 선적생성 후 삭제하세요.");
                results.add(row);
                continue;
            }

            try {
                // 1) RFC 호출 (I_GUBUN='D', I_TKNUM=선적번호)
                stdoutLog("[shipment-delete][RFC-REQ] stdlnr=" + stdlnr + " gubun=D tknum=" + tknum);
                Map<String, Object> rfc = callSapRfcShipment("D", Collections.emptyList(), tknum);
                boolean rfcOk  = Boolean.TRUE.equals(rfc.get("ok"));
                boolean isMock = Boolean.TRUE.equals(rfc.get("mock"));
                String  msg    = rfcMessage(rfc);
                stdoutLog("[shipment-delete][RFC-RES] stdlnr=" + stdlnr
                        + " ok=" + rfcOk + " mock=" + isMock + " msg=" + msg);

                row.put("ok", rfcOk);
                row.put("mock", isMock);
                row.put("message", msg);

                // 2) RFC 성공 시 WMS_IFC301 호출 + SAP 선적번호(TMS_SHPDI.STKNUM) 초기화
                // ※ SAP 선적번호는 TMS_SHPDI.STKNUM 에 저장/초기화한다. (운영 TMS_PS_DISPATCH_H 에
                //   STKNUM 컬럼이 없어 조회/저장 모두 TMS_SHPDI.STKNUM 을 사용)
                if (rfcOk) {
                    Map<String, Object> wms = callWmsIfc301(stdlnr, tknum, "D", env);
                    row.put("wms_result", wms);
                    try {
                        // [자료형] STDLNR VARCHAR2(30) — 패딩 없음. raw 컬럼 등가 비교(인덱스 사용).
                        int cleared = wmsJdbc.update(
                            "UPDATE KNRAWMS.TMS_SHPDI SET STKNUM=' ', LMODAT=?, LMOUSR='WEB' " +
                            "WHERE STDLNR=?",
                            today, stdlnr
                        );
                        // 승계행(STDLNR 공백)에 기록했던 STKNUM 도 초기화. 삭제한 선적번호와 같은 행만 대상.
                        List<String> inherited = findInheritedSvbelns(stdlnr);
                        if (!inherited.isEmpty()) {
                            List<Object> inhArgs = new ArrayList<>(List.of(today, tknum));
                            inhArgs.addAll(inherited);
                            cleared += wmsJdbc.update(
                                "UPDATE KNRAWMS.TMS_SHPDI SET STKNUM=' ', LMODAT=?, LMOUSR='WEB' " +
                                "WHERE TRIM(STKNUM)=? AND SVBELN IN (" + placeholders(inherited.size()) + ") " +
                                "AND TRIM(STDLNR) IS NULL",
                                inhArgs.toArray());
                        }
                        row.put("stknum_cleared", cleared);
                        stdoutLog("[shipment-delete][DB] stdlnr=" + stdlnr + " STKNUM 초기화=" + cleared + "건");
                    } catch (Exception dbEx) {
                        row.put("db_update_err", dbEx.getMessage());
                        stdoutLog("[shipment-delete][DB-ERR] stdlnr=" + stdlnr
                                + " tknum=" + tknum + " error=" + dbEx.getMessage());
                        log.error("[shipment-delete] TMS_SHPDI STKNUM 초기화 실패: {} / stdlnr={} tknum={}",
                            dbEx.getMessage(), stdlnr, tknum);
                    }
                }
            } catch (Exception ex) {
                stdoutLog("[shipment-delete][EXC] stdlnr=" + stdlnr + " tknum=" + tknum
                        + " error=" + ex.getMessage());
                log.error("선적삭제 처리 오류: stdlnr={}, tknum={}, msg={}", stdlnr, tknum, ex.getMessage(), ex);
                row.put("ok", false);
                row.put("message", ex.getMessage());
            }
            results.add(row);
        }

        boolean allOk = !results.isEmpty() && results.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")));
        return Map.of("ok", allOk, "results", results, "env", env);
    }

    // ════════════════════════════════════════════════════════════════
    //  선적 대상 납품문서 판정 (sapList 의 '유효 STDLNR' 과 같은 승계 규칙)
    // ════════════════════════════════════════════════════════════════

    /**
     * 분할 신규문서(NEW_SVBELN) → 가선적번호 승계 매핑.
     * 배차삭제 후 가선적번호가 재사용되어도 옛 매핑은 남으므로, 지금 그 배차상세(D)에 실제로
     * 담긴 문서만 유효하다. 취소·임시 배차는 제외한다.
     */
    private static final String SPLIT_MAP_SQL =
        "SELECT TRIM(sp.NEW_SVBELN) AS NSVBELN, MAX(TRIM(sp.STDLNR)) AS MAP_STDLNR " +
        "  FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
        " WHERE TRIM(sp.NEW_SVBELN) <> TRIM(sp.ORG_SVBELN) " +
        "   AND EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D md " +
        "                 JOIN KNRAWMS.TMS_PS_DISPATCH_H mh ON mh.DISPATCH_NO = md.DISPATCH_NO " +
        "                WHERE md.DISPATCH_NO = TRIM(sp.STDLNR) " +
        "                  AND TRIM(md.SVBELN) = TRIM(sp.NEW_SVBELN) " +
        "                  AND COALESCE(mh.STATUS,' ') NOT IN ('CANCELLED','TEMP')) " +
        " GROUP BY TRIM(sp.NEW_SVBELN)";

    /**
     * 유효한 배차행(SI) 조건: 취소행과, SAP 신규문서로 대체된 구원본 조각을 제외한다.
     * 구원본은 배차상세의 같은 조각이 신규번호를 들고 있고 분할 매핑에도 (원본→신규)로 있을 때만 제외한다.
     */
    private static final String LIVE_ROW_SQL =
        "SI.STATIT NOT IN ('FCO','FCN') AND NOT EXISTS (" +
        "SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_D od " +
        "  JOIN KNRAWMS.TMS_PS_DISPATCH_SPLIT os " +
        "    ON TRIM(os.NEW_SVBELN) = TRIM(od.SVBELN) AND TRIM(os.STDLNR) = TRIM(od.DISPATCH_NO) " +
        " WHERE od.DISPATCH_NO = SI.STDLNR AND od.IS_SPLIT = 1 " +
        "   AND TRIM(TO_CHAR(od.SHPOKY)) = TRIM(TO_CHAR(SI.SHPOKY)) " +
        "   AND TRIM(TO_CHAR(od.SHPOIT)) = TRIM(TO_CHAR(SI.SHPOIT)) " +
        "   AND TRIM(os.ORG_SVBELN) = TRIM(SI.SVBELN) " +
        "   AND TRIM(os.NEW_SVBELN) <> TRIM(os.ORG_SVBELN))";

    /** 납품문서를 실제로 점유한 품목행(SI) 조건. 취소·구원본·팔레트(STATIT 공백)·수량 0·생활용품은 제외한다. */
    private static final String HOLDER_ROW_SQL =
        LIVE_ROW_SQL + " AND TRIM(SI.STATIT) IS NOT NULL AND SI.QTSHPO > 0 " +
        "  AND COALESCE(TRIM(SI.SKUG05),' ') <> '20'";

    /** 한 가선적번호에 속한 유효 배차행(SI) WHERE 조건. 바인드 값은 args 에 순서대로 추가한다. */
    private String dispatchRowsWhere(String stdlnr, List<Object> args) {
        args.add(stdlnr);
        List<String> inherited = findInheritedSvbelns(stdlnr);
        if (inherited.isEmpty()) return LIVE_ROW_SQL + " AND SI.STDLNR = ? ";
        args.addAll(inherited);
        return LIVE_ROW_SQL + " AND (SI.STDLNR = ? OR (TRIM(SI.STDLNR) IS NULL AND SI.SVBELN IN ("
            + placeholders(inherited.size()) + "))) ";
    }

    /** 한 가선적번호의 선적 대상 납품문서 */
    private static final class ShipDocs {
        /** TMS_SHPDI.STDLNR 이 직접 채번된 문서 */
        final List<String> direct = new ArrayList<>();
        /** STDLNR 은 공백이나 분할 매핑으로 이 가선적에 승계되는 문서 */
        final List<String> inherited = new ArrayList<>();
        /** 신규문서로 대체된 구원본 또는 취소행이라 제외한 문서 */
        final List<String> superseded = new ArrayList<>();
        /** 배차상세에는 있으나 유효한 TMS_SHPDI 행이 없는 문서 */
        final List<String> missing = new ArrayList<>();

        List<String> all() {
            java.util.TreeSet<String> set = new java.util.TreeSet<>(direct);
            set.addAll(inherited);
            return new ArrayList<>(set);
        }
    }

    /**
     * 가선적번호의 선적 대상 납품문서를 판정한다. (SELECT 전용)
     *
     * <p>구원본 판정은 {@link #LIVE_ROW_SQL} 을 따른다. splitSharedSvbelnForStdlnr 는 TMS_SHPDI 만
     * 갱신하고 D 는 두므로, 번호가 다르다는 것만으로 판정하면 정상 문서가 빠진다.</p>
     */
    private ShipDocs resolveShipDocs(String stdlnr) {
        ShipDocs docs = new ShipDocs();

        // STATIT='NEW' 는 강제하지 않는다(배차저장은 STDLNR 만 갱신하므로 누락 발생).
        List<Map<String, Object>> rows = wmsJdbc.queryForList(
            "SELECT DISTINCT TRIM(SI.SVBELN) AS SVBELN, " +
            "  CASE WHEN " + LIVE_ROW_SQL + " THEN 0 ELSE 1 END AS SUPERSEDED " +
            "FROM KNRAWMS.TMS_SHPDI SI WHERE SI.STDLNR=? AND SI.SVBELN <> ' '",
            stdlnr);
        for (Map<String, Object> r : rows) {
            String sv = str(r.get("SVBELN"));
            if (sv.isEmpty()) continue;
            (toLongOr0(r.get("SUPERSEDED")) == 1L ? docs.superseded : docs.direct).add(sv);
        }

        // 취소된 배차의 매핑/상세는 남아 있어도 선적 대상이 아니다.
        List<String> status = wmsJdbc.queryForList(
            "SELECT STATUS FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO=?", String.class, stdlnr);
        if (status.stream().anyMatch(st -> "CANCELLED".equals(str(st)))) return docs;

        List<String> mapped = findInheritedSvbelns(stdlnr);
        if (!mapped.isEmpty()) {
            for (String sv : wmsJdbc.queryForList(
                    "SELECT DISTINCT TRIM(SVBELN) FROM KNRAWMS.TMS_SHPDI " +
                    "WHERE SVBELN IN (" + placeholders(mapped.size()) + ") " +
                    "AND TRIM(STDLNR) IS NULL AND STATIT NOT IN ('FCO','FCN')",
                    String.class, mapped.toArray())) {
                docs.inherited.add(str(sv));
            }
        }

        // 배차상세에 담긴 문서가 선적 대상에 없으면 누락. 단, 같은 조각이 TMS_SHPDI 에 살아 있으면
        // 선적 직전 자동분할로 번호만 바뀐 것이다(D 는 원본번호 유지). 매핑된 신규문서는 구원본 조각이
        // 남아 있어도 신규행 자체가 있어야 하므로 이 예외를 적용하지 않는다.
        List<String> found = docs.all();
        for (Map<String, Object> r : wmsJdbc.queryForList(
                "SELECT DISTINCT TRIM(d.SVBELN) AS SVBELN, " +
                "  CASE WHEN EXISTS (SELECT 1 FROM KNRAWMS.TMS_SHPDI si " +
                "     WHERE si.STDLNR = d.DISPATCH_NO AND si.STATIT NOT IN ('FCO','FCN') " +
                "       AND TRIM(TO_CHAR(si.SHPOKY)) = TRIM(TO_CHAR(d.SHPOKY)) " +
                "       AND TRIM(TO_CHAR(si.SHPOIT)) = TRIM(TO_CHAR(d.SHPOIT))) THEN 1 ELSE 0 END AS ALIVE " +
                "FROM KNRAWMS.TMS_PS_DISPATCH_D d WHERE d.DISPATCH_NO=? AND TRIM(d.SVBELN) IS NOT NULL",
                stdlnr)) {
            String sv = str(r.get("SVBELN"));
            if (found.contains(sv) || docs.missing.contains(sv)) continue;
            if (mapped.contains(sv) || toLongOr0(r.get("ALIVE")) == 0L) docs.missing.add(sv);
        }
        return docs;
    }

    /** 납품문서를 나눠 가진 유효 품목행(STDLNR, POSNR). 취소·구원본·팔레트(STATIT 공백)·수량 0·생활용품은 제외한다. */
    private List<Map<String, Object>> docHolderRows(String svbeln) {
        return wmsJdbc.queryForList(
            "SELECT SI.STDLNR, COALESCE(TRIM(SI.SPOSNR), TRIM(SI.SHPOIT)) AS POSNR FROM KNRAWMS.TMS_SHPDI SI " +
            "WHERE SI.SVBELN=? AND " + HOLDER_ROW_SQL, svbeln);
    }

    /**
     * 다른 차량(또는 미배차 품목)과 납품문서를 나눠 가진 채 아직 분할되지 않은 문서를 가선적번호별로 찾는다. (SELECT 전용)
     * 판정 기준은 선적생성 직전 분할과 같다.
     *
     * @return 가선적번호 → ["납품문서 ↔ 상대 차량, ..."]. 공유 문서가 없는 차량은 담지 않는다.
     */
    public Map<String, List<String>> sharedDocs(List<String> stdlnrs) {
        List<String> nos = stdlnrs.stream().map(this::str).filter(s -> !s.isEmpty()).distinct().collect(Collectors.toList());
        Map<String, java.util.Set<String>> holders = new java.util.TreeMap<>();
        for (int from = 0; from < nos.size(); from += 900) {
            List<String> part = nos.subList(from, Math.min(from + 900, nos.size()));
            for (Map<String, Object> r : wmsJdbc.queryForList(
                    "SELECT DISTINCT TRIM(SI.SVBELN) AS SVBELN, COALESCE(TRIM(SI.STDLNR), MP.MAP_STDLNR) AS STDLNR " +
                    "FROM KNRAWMS.TMS_SHPDI SI LEFT JOIN (" + SPLIT_MAP_SQL + ") MP ON MP.NSVBELN = TRIM(SI.SVBELN) " +
                    "WHERE SI.SVBELN IN (SELECT X.SVBELN FROM KNRAWMS.TMS_SHPDI X " +
                    "                     WHERE X.STDLNR IN (" + placeholders(part.size()) + ") AND TRIM(X.SVBELN) IS NOT NULL) " +
                    "  AND " + HOLDER_ROW_SQL, part.toArray()))
                holders.computeIfAbsent(str(r.get("SVBELN")), k -> new java.util.TreeSet<>()).add(str(r.get("STDLNR")));
        }
        Map<String, List<String>> out = new HashMap<>();
        holders.forEach((svbeln, owners) -> {
            if (owners.size() < 2) return;
            for (String no : owners) {
                if (!nos.contains(no)) continue;
                out.computeIfAbsent(no, k -> new ArrayList<>()).add(svbeln + " ↔ " + owners.stream()
                    .filter(o -> !o.equals(no)).map(o -> o.isEmpty() ? "미배차 품목" : o).collect(Collectors.joining(", ")));
            }
        });
        return out;
    }

    /** 배차확정 목록의 각 차량에 분할이 필요한 공유 납품문서를 SHARED_DOCS 로 담는다. */
    private void attachSharedDocs(List<Map<String, Object>> rows) {
        Map<String, List<String>> shared = Collections.emptyMap();
        try {
            shared = sharedDocs(rows.stream().map(r -> str(r.get("STDLNR"))).collect(Collectors.toList()));
        } catch (Exception e) {
            log.warn("[SAP-list] 공유 납품문서 조회 실패(목록은 정상 반환): {}", e.getMessage());
        }
        for (Map<String, Object> r : rows)
            r.put("SHARED_DOCS", shared.getOrDefault(str(r.get("STDLNR")), Collections.emptyList()));
    }

    /** owners 가 아닌 가선적 또는 미배차 품목이 이 납품문서에 남아 있는지 */
    private boolean heldOutside(String svbeln, List<String> owners) {
        for (Map<String, Object> r : docHolderRows(svbeln)) {
            String no = str(r.get("STDLNR"));
            if (owners.contains(no)) continue;
            // STDLNR 이 비어 있어도 분할 매핑으로 owners 에 승계되는 신규문서는 미배차가 아니다.
            if (no.isEmpty() && owners.stream().anyMatch(o -> findInheritedSvbelns(o).contains(svbeln))) continue;
            return true;
        }
        return false;
    }

    /**
     * 공유 납품문서의 원본번호를 유지할 가선적. 품목이 가장 많이 걸친 가선적이 유지해야 수량이 0이 되는
     * 품목이 가장 적다. owners 밖에도 이 문서의 품목이 있으면 null(원본은 그쪽에 남는다).
     */
    private String chooseDocKeeper(String svbeln, List<String> owners) {
        if (heldOutside(svbeln, owners)) return null;
        Map<String, java.util.Set<String>> items = new HashMap<>();
        for (Map<String, Object> r : docHolderRows(svbeln))
            items.computeIfAbsent(str(r.get("STDLNR")), k -> new java.util.HashSet<>()).add(str(r.get("POSNR")));
        String keeper = owners.get(0);
        for (String no : owners)
            if (items.getOrDefault(no, Collections.emptySet()).size()
                    > items.getOrDefault(keeper, Collections.emptySet()).size()) keeper = no;
        return keeper;
    }

    /** 분할 매핑상 이 가선적번호로 승계되는 신규 납품문서번호. sapList 와 같이 문서당 MAX(STDLNR) 1건. */
    private List<String> findInheritedSvbelns(String stdlnr) {
        return wmsJdbc.queryForList(
            "SELECT NSVBELN FROM (" + SPLIT_MAP_SQL + ") WHERE MAP_STDLNR = ?", String.class, stdlnr);
    }

    private static String placeholders(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    /** RFC 결과 Map 에서 E_RETURN.MESSAGE 추출 */
    @SuppressWarnings("unchecked")
    private String rfcMessage(Map<String, Object> rfc) {
        Object er = rfc.get("E_RETURN");
        if (er instanceof Map) {
            Object m = ((Map<String, Object>) er).get("MESSAGE");
            if (m != null) return m.toString();
        }
        return "";
    }

    // ════════════════════════════════════════════════════════════════
    //  배차삭제 — 선택 가선적번호(STDLNR)의 가배차 이력 삭제 (재배차 대상 복원)
    // ════════════════════════════════════════════════════════════════

    /**
     * 배차삭제: 선택한 가선적번호(STDLNR=DISPATCH_NO)의 가배차 이력을 삭제하여
     *           미배차(재배차 대상) 상태로 복원한다.
     * Flask api_ps_sap_delete 이식 (실운영 스키마 DISPATCH_NO / STKNUM 기준).
     *
     * body : { stknums: [STDLNR, ...] }
     *   ① TMS_SHPDI.STDLNR = ' '            (가선적번호 초기화 — NOT NULL 제약이므로 공백)
     *   ② TMS_SHPDH.VEHINO = ' ', CARTON=' ' (배차 차량유형 초기화 — NOT NULL 제약이므로 공백)
     *   ③ TMS_PS_DISPATCH_H.STATUS = 'CANCELLED'
     * 반환 : { ok, affected, stknums, restore_vehicles:[...] }  (배차탭 복원용)
     */
    @Transactional
    public Map<String, Object> sapDelete(Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<Object> stknumsRaw = (List<Object>) body.get("stknums");
        if (stknumsRaw == null || stknumsRaw.isEmpty()) return err("stknums 필수");

        List<String> stknums = stknumsRaw.stream()
            .map(this::str).filter(s -> !s.isEmpty()).collect(Collectors.toList());
        if (stknums.isEmpty()) return err("stknums 필수");

        try {
            String inPh = String.join(",", Collections.nCopies(stknums.size(), "?"));
            Object[] args = stknums.toArray();
            String today = LocalDate.now().format(YMDFORMAT);

            // ① 삭제 전 TMS_PS_DISPATCH_H + D 에서 복원용 데이터 조회 (PS_DISPATCH_* → tmsJdbc)
            List<Map<String, Object>> dispRows = tmsJdbc.queryForList(
                "SELECT h.DISPATCH_NO, h.CARTYPE, h.RQSHPD, h.DPTNKY, h.DPTNM, " +
                "       h.TOTAL_KG, h.TOTAL_CNT " +
                "FROM KNRAWMS.TMS_PS_DISPATCH_H h WHERE h.DISPATCH_NO IN (" + inPh + ")", args
            );
            List<Map<String, Object>> dispDetail = tmsJdbc.queryForList(
                "SELECT d.DISPATCH_NO, d.SHPOKY, d.SHPOIT, d.SKUKEY, d.DESC01, " +
                "       d.QTSHPO, d.UOMKEY, d.DPTNKY, d.DPTNM, d.GRSWGT, d.KG_WEIGHT " +
                "FROM KNRAWMS.TMS_PS_DISPATCH_D d WHERE d.DISPATCH_NO IN (" + inPh + ") " +
                "ORDER BY d.DISPATCH_NO, d.SEQ", args
            );

            Map<String, List<Map<String, Object>>> itemsMap = new LinkedHashMap<>();
            for (Map<String, Object> r : dispDetail) {
                itemsMap.computeIfAbsent(str(r.get("DISPATCH_NO")), k -> new ArrayList<>()).add(r);
            }

            List<Map<String, Object>> restoreVehicles = new ArrayList<>();
            for (Map<String, Object> r : dispRows) {
                String dn = str(r.get("DISPATCH_NO"));
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("DISPATCH_NO", dn);
                v.put("cartype",   str(r.get("CARTYPE")));
                v.put("rqshpd",    str(r.get("RQSHPD")));
                v.put("dptnky",    str(r.get("DPTNKY")));
                v.put("dptnm",     str(r.get("DPTNM")));
                v.put("total_kg",  r.get("TOTAL_KG"));
                v.put("total_cnt", r.get("TOTAL_CNT"));
                v.put("items",     itemsMap.getOrDefault(dn, Collections.emptyList()));
                restoreVehicles.add(v);
            }

            // ② 삭제 대상 SHPOKY 수집 (TMS_SHPDH.VEHINO 초기화용, Oracle KNRAWMS → wmsJdbc)
            //   [A] 전역 60초 타임아웃을 우회해 개별 180초로 실행(ORA-01013 방지).
            //   [B] LMODAT 은 아래 ③④ 에서 SQL 함수(TO_CHAR(SYSDATE)) 로 세팅 → 바인드 인자 축소.
            List<String> shpokyList = wmsQueryStrListLongTimeout(
                "SELECT DISTINCT SHPOKY FROM KNRAWMS.TMS_SHPDI WHERE STDLNR IN (" + inPh + ")",
                args
            ).stream().filter(s -> !s.isEmpty()).collect(Collectors.toList());

            // ③ TMS_SHPDI.STDLNR → ' ' (기본값 공백 복원)
            //   [A] 개별 180초 타임아웃.  [B] LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD') 로 통일
            //        (정상 언배차 로직 PsDispatchService 와 동일 패턴 — DB 시각 기준, 결과 동일).
            // [버그수정] 연동구분(DESC02='OFFLINE'/'ONLINE', 미연동 배지 근거)도 함께 공백으로
            //   초기화한다. 그렇지 않으면 SAP선적탭 배차삭제로 미배차가 되어도 납품문서 목록에
            //   '미연동' 배지가 그대로 남는다. (DESC02 NOT NULL DEFAULT ' ')
            int affected = wmsUpdateLongTimeout(
                "UPDATE KNRAWMS.TMS_SHPDI SET STDLNR=' ', DESC02=' ', LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR='WEB' " +
                "WHERE STDLNR IN (" + inPh + ")",
                args
            );

            // ④ TMS_SHPDH.VEHINO / CARTON → ' ' (배차 차량유형 초기화)
            // ※ TMS_SHPDH 의 VEHINO/CARTON/CARNO/DRIVER/DRIVERCEL 컬럼은 Oracle 에서 NOT NULL 제약이라
            //   NULL 을 세팅하면 ORA-01407 이 발생한다. 배차저장(PsDispatchService) 과 동일하게
            //   NULL 대신 공백 1칸(' ')으로 복원한다. (TMS_SHPDI.STDLNR=' ' 복원과 동일 패턴)
            //   [A] 개별 180초 타임아웃.  [B] LMODAT SQL 함수화.
            if (!shpokyList.isEmpty()) {
                String inPh2 = String.join(",", Collections.nCopies(shpokyList.size(), "?"));
                wmsUpdateLongTimeout(
                    "UPDATE KNRAWMS.TMS_SHPDH SET VEHINO=' ', CARTON=' ', LMODAT=TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR='WEB' " +
                    "WHERE SHPOKY IN (" + inPh2 + ")",
                    shpokyList.toArray()
                );
            }

            // ⑤ TMS_PS_DISPATCH_H.STATUS → 'CANCELLED' (TMS_PS_DISPATCH_H → tmsJdbc)
            //  ※ 버그수정: TMS_PS_DISPATCH_H 에는 UPDDAT 컬럼이 없음(bad SQL grammar).
            //    최종수정일 컬럼은 LMODAT (INSERT 시에도 DISPATCH_NO,…,CREDAT,CRETIM,LMODAT 사용).
            tmsJdbc.update(
                "UPDATE KNRAWMS.TMS_PS_DISPATCH_H SET STATUS='CANCELLED', LMODAT=? " +
                "WHERE DISPATCH_NO IN (" + inPh + ")",
                concat(new Object[]{today}, args)
            );

            stdoutLog("[ps-sap-delete] 배차삭제 완료 stknums=" + stknums + " affected=" + affected);
            log.info("배차삭제 완료: stknums={}, affected={}", stknums, affected);

            return Map.of(
                "ok", true,
                "affected", affected,
                "stknums", stknums,
                "restore_vehicles", restoreVehicles
            );
        } catch (Exception e) {
            stdoutLog("[ps-sap-delete][ERR] stknums=" + stknums + " error=" + e.getMessage());
            return errMap(e);
        }
    }

    /** Object[] 앞에 헤드 인자를 이어붙인다 (SET ?, ... WHERE IN (?) 바인드 구성용) */
    private Object[] concat(Object[] head, Object[] tail) {
        Object[] out = new Object[head.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(tail, 0, out, head.length, tail.length);
        return out;
    }

    // ── 긴 타임아웃 전용 WMS 실행 헬퍼 (ORA-01013 대응) ──────────────────────
    //  wmsJdbcTemplate 전역 queryTimeout(60초)은 SAP선적탭 조회 보호용이다.
    //  배차삭제(sapDelete)의 TMS_SHPDI/TMS_SHPDH 갱신은 대상 구간이 넓을 때 60초를 초과해
    //  ORA-01013(작업 취소)이 발생하므로, 이 작업에 한해 PreparedStatement 에
    //  개별 queryTimeout 을 크게(기본 180초) 지정해 실행한다. (기능·결과는 동일)
    private static final int WMS_DELETE_TIMEOUT_SEC = 180;

    /** 개별 타임아웃을 지정해 WMS UPDATE 실행 (반환: 영향 행수) */
    private int wmsUpdateLongTimeout(String sql, Object[] args) {
        Integer n = wmsJdbc.execute((java.sql.Connection con) -> {
            try (PreparedStatement ps = con.prepareStatement(sql)) {
                ps.setQueryTimeout(WMS_DELETE_TIMEOUT_SEC);   // 전역 60초 → 180초로 개별 상향
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                return ps.executeUpdate();
            }
        });
        return n == null ? 0 : n;
    }

    /** 개별 타임아웃을 지정해 WMS 단일컬럼 문자열 목록 조회 */
    private List<String> wmsQueryStrListLongTimeout(String sql, Object[] args) {
        List<String> out = wmsJdbc.execute((java.sql.Connection con) -> {
            List<String> list = new ArrayList<>();
            try (PreparedStatement ps = con.prepareStatement(sql)) {
                ps.setQueryTimeout(WMS_DELETE_TIMEOUT_SEC);
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String v = rs.getString(1);
                        list.add(v == null ? "" : v.trim());
                    }
                }
            }
            return list;
        });
        return out == null ? Collections.emptyList() : out;
    }

    // ════════════════════════════════════════════════════════════════
    //  Z_TMS_SHIPMENT_CRDL JCo 직접 호출
    // ════════════════════════════════════════════════════════════════

    /**
     * SAP RFC Z_TMS_SHIPMENT_CRDL 직접 호출 (JCo)
     *
     * @param gubun     'C' = 선적 생성 / 'D' = 선적 삭제
     * @param vbelnList 선적 생성 시 납품문서 번호 목록
     * @param tknum     선적 삭제 시 SAP 선적번호
     */
    public Map<String, Object> callSapRfcShipment(String gubun,
                                                   List<String> vbelnList,
                                                   String tknum) {
        // Mock 모드
        if (jcoProps.isMock()) {
            stdoutLog("[Z_TMS_SHIPMENT_CRDL][MOCK] gubun=" + gubun + " tknum=" + tknum
                    + " vbeln=" + vbelnList);
            return sapRfcMock(gubun, tknum, "mock=true");
        }

        stdoutLog("[Z_TMS_SHIPMENT_CRDL][REQ] gubun=" + gubun + " tknum=" + tknum
                + " vbeln=" + vbelnList);
        try {
            // 1) Destination 획득 (커넥션 풀에서 연결 대여)
            JCoDestination dest = JCoDestinationManager.getDestination(SapJcoConfig.DEST_NAME);

            // 2) RFC Function 객체 생성
            JCoFunction function = dest.getRepository().getFunction(RFC_SHIPMENT);
            if (function == null) {
                return err("RFC 함수를 찾을 수 없음: " + RFC_SHIPMENT);
            }

            // 3) IMPORT 파라미터 설정
            //    실제 RFC 인터페이스(Z_TMS_SHIPMENT_CRDL ABAP 소스 기준):
            //      IMPORTING  I_GUBUN(ZGUBUN3 OPTIONAL) 'C'=생성/'D'=삭제
            //                 I_TKNUM(TKNUM   OPTIONAL) 선적번호(삭제 시 사용)
            //                 I_VBELN(VBELN_VL OPTIONAL) 단건 납품문서(생성/삭제 로직에서 미사용)
            //      TABLES     T_VBELN(STRUCTURE ZSDS109) 납품번호 목록(생성 시 사용)
            //    → 생성(C): T_VBELN 만 사용, I_TKNUM/I_VBELN 은 미사용
            //      삭제(D): I_TKNUM 만 사용, T_VBELN/I_VBELN 은 미사용
            String iTknum = (tknum != null ? tknum : "");
            JCoParameterList imports = function.getImportParameterList();
            imports.setValue("I_GUBUN", gubun);
            imports.setValue("I_TKNUM", iTknum);
            // I_VBELN 은 실제 RFC 로직에서 사용되지 않는 OPTIONAL 파라미터 → 세팅하지 않음
            // (과거 코드가 공백을 넣던 부분 제거: 스펙상 불필요. 함수에 필드가 있어도 무해)

            // 4) TABLE T_VBELN 설정 (선적 생성 시만)
            //    실제 소스: LOOP AT T_VBELN → LT_DELIV-VBELN = T_VBELN-VBELN (LIKP-VBELN=VBELN_VL, CHAR10)
            //    VBELN_VL 은 앞자리 0 채움(우측정렬) → 문자 10자리 왼쪽 '0' 패딩
            List<String> tVbelnRows = new ArrayList<>();   // 로깅용 실제 전송 VBELN 값
            if ("C".equals(gubun) && vbelnList != null && !vbelnList.isEmpty()) {
                JCoTable tVbeln = function.getTableParameterList().getTable("T_VBELN");
                for (String vbeln : vbelnList) {
                    tVbeln.appendRow();
                    String vPadded = padVbeln10(vbeln);
                    tVbeln.setValue("VBELN", vPadded);
                    tVbelnRows.add(vPadded);
                }
            }

            // ── SAP RFC 요청 상세 로그 (가독성 좋게 STDOUT.LOG 기록) ──
            logRfcRequest(gubun, iTknum, tVbelnRows);

            // 5) RFC 실행
            function.execute(dest);

            // 6) EXPORT 파라미터 수신
            JCoParameterList exports = function.getExportParameterList();
            String eTknum = exports.getString("E_TKNUM");

            // E_RETURN 구조체 파싱
            JCoStructure eReturn  = exports.getStructure("E_RETURN");
            String retType  = eReturn.getString("TYPE");
            String retCode  = eReturn.getString("CODE");
            String retMsg   = buildReturnMessage(eReturn);

            boolean ok = "S".equals(retType) || "I".equals(retType);
            log.info("SAP RFC {} 결과: type={}, code={}, tknum={}, msg={}",
                     gubun, retType, retCode, eTknum, retMsg);

            // ── SAP RFC 응답 상세 로그 (E_RETURN 전체 필드 + E_TKNUM) ──
            logRfcResponse(gubun, ok, eTknum, eReturn);

            Map<String, Object> eReturnMap = new LinkedHashMap<>();
            eReturnMap.put("TYPE",    retType);
            eReturnMap.put("CODE",    retCode);
            eReturnMap.put("MESSAGE", retMsg);

            return Map.of(
                "ok",       ok,
                "E_RETURN", eReturnMap,
                "E_TKNUM",  eTknum != null ? eTknum : "",
                "mock",     false
            );

        } catch (JCoException e) {
            // ── RFC 예외 처리 (Flask _call_sap_rfc_shipment 동작 이식) ──
            //  네트워크/연결/로그온 오류  → mock fallback (기능이 끊기지 않도록)
            //  ABAP 예외 등 RFC 자체 오류 → 하드 에러 반환
            String key = e.getKey() != null ? e.getKey() : "";
            String msg = e.getMessage() != null ? e.getMessage() : "";
            log.error("SAP JCo RFC 호출 실패: gubun={}, key={}, msg={}", gubun, key, msg, e);
            stdoutLog("[Z_TMS_SHIPMENT_CRDL][ERR] gubun=" + gubun + " key=" + key + " msg=" + msg);

            if (isConnError(key + " " + msg)) {
                stdoutLog("[Z_TMS_SHIPMENT_CRDL][MOCK-FALLBACK] gubun=" + gubun
                        + " 사유(연결오류)=" + key);
                return sapRfcMock(gubun, tknum, "conn_error: "
                        + (msg.length() > 120 ? msg.substring(0, 120) : msg));
            }
            return Map.of(
                "ok",       false,
                "E_RETURN", Map.of("TYPE", "E", "CODE", key, "MESSAGE", msg),
                "E_TKNUM",  "",
                "mock",     false
            );
        } catch (Throwable t) {
            // JCo 네이티브 라이브러리(libsapjco3.so) 미로딩 시 발생하는
            //  NoClassDefFoundError / UnsatisfiedLinkError / ExceptionInInitializerError 등.
            //  (catch(Exception) 으로는 Error 계층을 잡지 못하므로 Throwable 로 확장)
            //  → 연결 불가와 동일하게 mock fallback 하여 기능 흐름을 유지한다.
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            log.error("SAP JCo RFC 호출 실패(런타임/네이티브): gubun={}, msg={}", gubun, msg, t);
            stdoutLog("[Z_TMS_SHIPMENT_CRDL][ERR-NATIVE] gubun=" + gubun + " msg=" + msg);
            stdoutLog("[Z_TMS_SHIPMENT_CRDL][MOCK-FALLBACK] gubun=" + gubun
                    + " 사유(JCo 라이브러리 미로딩)");
            return sapRfcMock(gubun, tknum, "jco_unavailable: "
                    + (msg.length() > 120 ? msg.substring(0, 120) : msg));
        }
    }

    /** RFC 오류 문자열이 네트워크/연결/로그온 계열인지 판정 (Flask is_conn_err 이식) */
    private boolean isConnError(String errText) {
        if (errText == null) return false;
        String s = errText.toLowerCase();
        String[] keys = { "connection", "timeout", "unreachable", "refused",
                          "network", "logon", "communication", "host",
                          "jco_communication_failure", "jco_system_failure",
                          "partner", "connect to" };
        for (String k : keys) if (s.contains(k)) return true;
        return false;
    }

    // ════════════════════════════════════════════════════════════════
    //  SAP 연결 테스트 (ping)
    // ════════════════════════════════════════════════════════════════

    /**
     * SAP 연결 상태 확인
     * GET /api/ps-sap/ping 에서 호출
     */
    public Map<String, Object> ping() {
        if (jcoProps.isMock()) {
            return Map.of("ok", true, "mock", true,
                          "message", "[MOCK] SAP 연결 테스트 생략");
        }
        try {
            JCoDestination dest = JCoDestinationManager.getDestination(SapJcoConfig.DEST_NAME);
            dest.ping();
            log.info("[SAP JCo] ping 성공: ashost={}", jcoProps.getAshost());
            return Map.of("ok", true, "mock", false,
                          "message", "SAP 연결 정상",
                          "ashost",  jcoProps.getAshost(),
                          "sysnum",  jcoProps.getSysnum(),
                          "client",  jcoProps.getClient());
        } catch (JCoException e) {
            log.error("[SAP JCo] ping 실패: {}", e.getMessage(), e);
            return Map.of("ok", false, "mock", false,
                          "error",   e.getMessage(),
                          "key",     e.getKey());
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  조회 API (DB 기반 — JCo 미사용)
    // ════════════════════════════════════════════════════════════════

    /**
     * 배차확정(SAP전송) 탭 — 가선적번호(STDLNR) 목록.
     *
     * ■ 조회 기준 (Flask api_ps_sap_list 이식)
     *   TMS_SHPDI(SI).STDLNR 채번(공백 아님)  → 가선적번호가 채번된 모든 배차 (STATIT 무관)
     *   ※ STATUS(DRAFT/CONFIRMED/SAP_CREATED) 로 필터하지 않는다.
     *     배차삭제·SAP 선적생성 대상에는 DRAFT 배차도 포함되어야 하기 때문.
     *     (SAP 선적 생성 여부는 PH.STKNUM(SAP_STKNUM) 값 유무로 화면에서 구분)
     *
     * ■ 반환 필드 (프론트 _sapRenderLeft 기대 스키마)
     *   STDLNR, SAP_STKNUM, SVBELN_CNT, SHPOKY_CNT, ITEM_CNT, TOTAL_KG,
     *   RQSHPD_FROM, RQSHPD_TO, CARNO, VEHINO, DRIVER, DRIVERCEL, TDLNR, LMODAT,
     *   DPTNKY, DPTNKYNM, CARTYPE(명칭), CARCLASS_CD(코드)
     *
     * ■ DataSource: TMS_SHPDI/TMS_SHPDH/SKUMA/BZPTN/CMCDV/TMS_PS_DISPATCH_H → Oracle KNRAWMS (wmsJdbc)
     */
    public Map<String, Object> sapList(Map<String, Object> body) {
        try {
            // 프론트는 rqshpd_from/rqshpd_to/stknum/dptnky 로 전송 (dateFrom/dateTo 아님)
            String rqFrom  = firstNonEmpty(str(body.get("rqshpd_from")), str(body.get("dateFrom"))).replace("-", "");
            String rqTo    = firstNonEmpty(str(body.get("rqshpd_to")),   str(body.get("dateTo"))).replace("-", "");
            String stknum  = str(body.get("stknum"));
            String dptnky  = str(body.get("dptnky"));

            // ── 차량유형 코드↔명칭 맵 (CMCDV: CMCDKY='TMS_CARCLASS10') ──
            Map<String, String> code2name = new HashMap<>(); // Z010 → 1톤
            Map<String, String> name2code = new HashMap<>(); // 1톤 → Z010
            for (Map<String, Object> cc : wmsJdbc.queryForList(
                    "SELECT CMCDVL, CDESC1 FROM KNRAWMS.CMCDV WHERE CMCDKY='TMS_CARCLASS10'")) {
                String code = str(cc.get("CMCDVL"));
                String name = str(cc.get("CDESC1"));
                if (!code.isEmpty()) code2name.put(code, name);
                if (!name.isEmpty()) name2code.put(name, code);
            }

            // ── 동적 WHERE ──
            // 배차확정(SAP선적) 대상 기준: 가선적번호(STDLNR) 채번 여부 (STATIT 무관).
            //   ※ 배차저장(saveDispatch)은 STATIT 조건 없이 TMS_SHPDI.STDLNR 만 갱신한다.
            //     따라서 여기서 STATIT='NEW' 를 강제하면 STATIT 이 'NEW' 가 아닌 문서로
            //     저장된 배차는 SAP선적탭에 조회되지 않는 누락이 발생 → STATIT 조건 제거.
            // [버그수정] 기존 WHERE 의 'SI.STDLNR IS NOT NULL AND SI.STDLNR <> '' '' 는
            //   STDLNR 에 값이 있어도(예: 260910002T) 행이 걸러지는 현상이 확인됐다
            //   (배차탭 loadDispatchedKeys 와 동일한 Oracle 바인드/조건 결합 이슈).
            //   → WHERE 에서 STDLNR 조건을 제거하고, GROUP BY 집계 후 HAVING 으로
            //     STDLNR 이 실제 채번된(공백 아님) 그룹만 남긴다. (아래 HAVING 절 참고)
            List<String> where = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            // ── 날짜 필터 (요청: 납품요청일 RQSHPD 기준으로 조회) ──
            //   기존에는 성능(ORA-01013) 회피를 위해 STDLNR(가선적번호) 앞6자리(채번일)로
            //   범위 비교했으나, 요청에 따라 실제 납품요청일(TMS_SHPDH.RQSHPD) 기준으로 변경.
            //     rqshpd_from → TMS_SHPDH.RQSHPD >= ?
            //     rqshpd_to   → TMS_SHPDH.RQSHPD <= ?
            //   (RQSHPD 는 'YYYYMMDD' 8자리 문자열, 하이픈 제거된 값으로 비교)
            //   [자료형] TMS_SHPDH.RQSHPD 는 VARCHAR2(10) — 최대 10자리라 '시간 14자리'는
            //     물리적으로 저장 불가. 다른 모든 쿼리(PsDispatch/Dashboard/Shipment)가
            //     함수 없이 'RQSHPD >= ? / <= ?' 로 정상 동작하므로 여기도 동일하게 통일한다.
            //     컬럼에 함수를 씌우지 않아 인덱스 사용이 가능하다.
            if (!rqFrom.isEmpty()) {
                where.add("SH.RQSHPD >= ?");
                args.add(rqFrom);
            }
            if (!rqTo.isEmpty()) {
                where.add("SH.RQSHPD <= ?");
                args.add(rqTo);
            }
            // ── SAP선적번호/가선적번호 검색 ──
            //   요청: stknum 파라미터로 SAP선적번호(STKNUM) 또는 가선적번호(STDLNR) 정확 일치 검색.
            //     (SI.STKNUM = ? OR SI.STDLNR = ?)
            if (!stknum.isEmpty()) {
                where.add("(SI.STKNUM = ? OR COALESCE(NULLIF(TRIM(COALESCE(SI.STDLNR,'')),''), SM.MAP_STDLNR) = ?)");
                args.add(stknum);
                args.add(stknum);
            }
            if (!dptnky.isEmpty()) {
                where.add("(SH.DPTNKY LIKE ? OR CT.NAME01 LIKE ?)");
                args.add("%" + dptnky + "%"); args.add("%" + dptnky + "%");
            }
            // WHERE 가 비어있을 수 있으므로(모든 필터 미지정) 안전하게 조립.
            //   STDLNR 채번 그룹만 남기는 조건은 HAVING 으로 처리(아래).
            String whereSql = where.isEmpty() ? "1=1" : String.join(" AND ", where);

            // ── [방향 A+ — 승계 STDLNR(EFF_STDLNR), 데이터 UNCHANGED] ───────────────────
            //   [배경] SAP 납품분할 후 WMS 가 신규 분할문서(NEW_SVBELN)를 TMS_SHPDI 에 비동기
            //     INSERT 하는데 그 신규행은 STDLNR(가선적번호) 공백 → 'GROUP BY SI.STDLNR +
            //     HAVING 채번됨' 에서 탈락해 배차확정(SAP선적)탭에서 그 차량이 누락된다
            //     (재현: 배차 59 → SAP 57). 신규행의 STDLNR 을 '물리 UPDATE' 하는 접근(PR#759)은
            //     WMS 비동기 처리가 상태를 계속 바꿔 경합/누적/재조회변동으로 실패했다(revert).
            //   [방향 A+] 데이터를 바꾸지 않고, 조회 시점에 '유효 STDLNR(EFF_STDLNR)'을 계산한다.
            //     · i.STDLNR 이 값이 있으면 그대로.
            //     · 공백이면 TMS_PS_DISPATCH_SPLIT 매핑에서 'NEW_SVBELN=이 행 SVBELN' 인
            //       PENDING/DONE 쌍의 STDLNR 을 승계(= 그 분할문서가 속한 가선적번호).
            //   [안전/정확성] searchDocs(L226~) 의 '검증된 승계식' 과 동일 패턴을 재사용한다.
            //     · NEW≠ORG(자기참조 제외) 매핑만. SVBELN 단독 매칭(1 SVBELN=1 분할문서로 유니크,
            //       매핑도 NEW_SVBELN 당 1건 → SPOSNR 매칭 불필요: searchDocs PR#755 와 동일 교훈).
            //     · 매핑 STDLNR 은 Oracle 빈문자열=NULL 함정 피해 'IS NOT NULL+LENGTH>0' 로 판정.
            //   ※ UPDATE 가 없으므로 동시 사용자/조회시점 차이에도 항상 일관되고 부작용이 없다.
            // ── [성능 재설계 — SPLIT_MAP 선집계 CTE] ─────────────────────────────────
            //   [배경] 방향 A+ 의 'EFF_STDLNR 서브쿼리를 행 단위로 평가'하는 구조(PR#761/#762)는
            //     운영 데이터량에서 ORA-01013(쿼리타임아웃 60s 초과, 강제취소)이 발생했다.
            //     원인: TMS_SHPDI 상세행마다 TMS_PS_DISPATCH_SPLIT 를 스캔하는 스칼라 서브쿼리가
            //     반복(상세행 × 서브쿼리)되고, PH 조인 ON 절·SVBELN_LIST 에서도 동일 서브쿼리가
            //     중복 평가되어 비용이 폭증했다.
            //   [재설계] NEW_SVBELN → STDLNR 매핑을 'SPLIT_MAP' CTE 로 단 1회 집계(GROUP BY)하고,
            //     상세행에는 서브쿼리 대신 'LEFT JOIN SPLIT_MAP' 으로 붙인다(해시조인 1회).
            //     · EFF_STDLNR = COALESCE(NULLIF(TRIM(SI.STDLNR),''), SM.MAP_STDLNR) → 서브쿼리 없음.
            //     · 결과/의미는 기존과 동일(방향 A+ 데이터 UNCHANGED): SI.STDLNR 있으면 그대로,
            //       공백이면 매핑 승계. 매핑은 NEW_SVBELN 당 MAX(STDLNR) 1건(기존 서브쿼리와 동일 규칙).
            //     · NEW≠ORG(자기참조 제외), STDLNR 채번된 행만. Oracle 빈문자열=NULL 안전 판정.
            //   [ORA-22818 안전] EFF_STDLNR 은 인라인 뷰 V 의 '컬럼'이므로 바깥 GROUP BY/HAVING/
            //     ORDER BY 에서 서브쿼리 없이 사용된다.
            //   매핑 유효 조건은 SPLIT_MAP_SQL 참고(재사용된 가선적번호의 옛 매핑 제외).
            final String SPLIT_MAP_CTE = "SPLIT_MAP AS (" + SPLIT_MAP_SQL + ")";

            // EFF_STDLNR: 서브쿼리 제거, SPLIT_MAP 조인 컬럼(SM.MAP_STDLNR)으로 승계.
            final String EFF_STDLNR =
                "COALESCE(NULLIF(TRIM(COALESCE(SI.STDLNR,'')),''), SM.MAP_STDLNR)";

            // ── 인라인 뷰 V: 상세행 + EFF_STDLNR(컬럼). SPLIT_MAP/PH/VH/CT/M 조인을 모두 포함.
            //   · whereSql(SI/SH/CT 별칭 참조)은 그대로 V 안으로 이동.
            //   · 집계에 필요한 원본 컬럼(SI/SH/M/PH/VH/CT)을 모두 노출.
            String innerSql =
                "SELECT " +
                "  " + EFF_STDLNR + " AS EFF_STDLNR, " +
                "  SI.STKNUM AS SI_STKNUM, SI.SVBELN AS SI_SVBELN, SI.SHPOKY AS SI_SHPOKY, " +
                "  SI.QTSHPO AS SI_QTSHPO, SI.UOMKEY AS SI_UOMKEY, " +
                "  M.NETWGT AS M_NETWGT, " +
                "  SH.RQSHPD AS SH_RQSHPD, SH.CARTON AS SH_CARTON, SH.VEHINO AS SH_VEHINO, " +
                "  SH.TDLNR AS SH_TDLNR, " +
                // 기사명·연락처는 차량번호와 같이 배차 단위 값만 쓴다(납품문서 단위 SH 값은 다른 차량에 번진다).
                //   차량선택으로 저장한 값이 없으면 배정 차량의 차량마스터 값을 표시한다.
                (hasDriverColumns()
                    ? "  COALESCE(TRIM(PH.DRIVER_NM), TRIM(VH.DRIVER_NAME)) AS EFF_DRIVER, " +
                      "  COALESCE(TRIM(PH.DRIVER_TEL), TRIM(VH.CONTACT_NO)) AS EFF_DRIVERCEL, "
                    : "  TRIM(VH.DRIVER_NAME) AS EFF_DRIVER, TRIM(VH.CONTACT_NO) AS EFF_DRIVERCEL, ") +
                "  SH.LMODAT AS SH_LMODAT, SH.DPTNKY AS SH_DPTNKY, " +
                "  PH.NOTE AS PH_NOTE, PH.FIX_YN AS PH_FIX_YN, PH.TOTAL_KG AS PH_TOTAL_KG, " +
                "  PH.CARTYPE AS PH_CARTYPE, PH.STATUS AS PH_STATUS, " +
                "  VH.FIX_YN AS VH_FIX_YN, " +
                "  CT.NAME01 AS CT_NAME01 " +
                "FROM KNRAWMS.TMS_SHPDI SI " +
                "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
                //   ★[성능] SPLIT 매핑을 서브쿼리 대신 LEFT JOIN(해시조인 1회)으로 붙인다.
                //     SI.SVBELN 이 신규 분할문서(NEW_SVBELN)면 SM.MAP_STDLNR 에 승계 STDLNR 이 들어온다.
                "LEFT JOIN SPLIT_MAP SM ON SM.NSVBELN = TRIM(SI.SVBELN) " +
                "LEFT JOIN KNRAWMS.SKUMA M  ON M.SKUKEY  = SI.SKUKEY " +
                "LEFT JOIN KNRAWMS.BZPTN CT ON CT.PTNRKY = SH.DPTNKY AND CT.PTNRTY = 'CT' " +
                //   ★[방향 A+] PH(배차 헤더) 조인도 '유효 STDLNR(EFF_STDLNR)' 로. 신규행은 SI.STDLNR
                //     공백이라 원래 PH 와 안 붙어 차량번호/고정/적재중량이 비었는데, 승계 STDLNR 로
                //     붙여 채운다. EFF_STDLNR 은 이제 서브쿼리가 아닌 조인 컬럼식이라 가볍다.
                "LEFT JOIN KNRAWMS.TMS_PS_DISPATCH_H PH ON PH.DISPATCH_NO = " + EFF_STDLNR + " " +
                // ★[PR-B 고정차량] 배차단위 차량번호(PH.NOTE)로만 VHCMA 조인 → 고정차량여부(FIX_YN).
                //   [PR-B22] SH.CARNO 폴백 제거 — SHPOKY 단위 폴백이 bleed(중복 표시)를 유발해 롤백.
                //   PH.NOTE 가 공백이면 조인 대상 없음 → FIX_YN 공백(무영향).
                //   차량마스터 PK 는 (VEHICLE_NO, OWNRKY)라 같은 번호가 둘일 수 있다. 1행만 붙여야 품목 건수·수량이
                //   부풀지 않는다. NOTE 가 공백이면 TRIM 결과가 NULL 이라 붙지 않는다.
                "LEFT JOIN (SELECT TRIM(VEHICLE_NO) AS VEHICLE_NO, FIX_YN, DRIVER_NAME, CONTACT_NO, " +
                "             ROW_NUMBER() OVER (PARTITION BY TRIM(VEHICLE_NO) " +
                "               ORDER BY CASE WHEN USE_YN = 'N' THEN 1 ELSE 0 END, OWNRKY) AS RN " +
                "             FROM KNRAWMS.VHCMA) VH ON VH.VEHICLE_NO = TRIM(PH.NOTE) AND VH.RN = 1 " +
                "WHERE " + LIVE_ROW_SQL + " AND " + whereSql;

            String sql =
                "WITH " + SPLIT_MAP_CTE + " " +
                "SELECT " +
                "  V.EFF_STDLNR AS STDLNR, " +
                // SAP 선적번호: RFC 선적생성 후 TMS_SHPDI.STKNUM 에 저장된 E_TKNUM.
                // ※ 운영 DB 의 TMS_PS_DISPATCH_H 에는 STKNUM 컬럼이 없어 PH.STKNUM 참조 시
                //   ORA-00904(bad SQL grammar) 가 발생한다. 확실히 존재하는 TMS_SHPDI.STKNUM 을
                //   SAP 선적번호 저장소로 사용한다. (선적생성/삭제도 동일하게 TMS_SHPDI.STKNUM 갱신)
                //   TMS_SHPDI 는 STDLNR 당 여러 행 → MAX 집계 (GROUP BY EFF_STDLNR 유지)
                "  NULLIF(TRIM(COALESCE(MAX(V.SI_STKNUM), '')), '') AS SAP_STKNUM, " +
                "  COUNT(DISTINCT V.SI_SVBELN) AS SVBELN_CNT, " +
                "  COUNT(DISTINCT V.SI_SHPOKY) AS SHPOKY_CNT, " +
                "  COUNT(*) AS ITEM_CNT, " +
                // 납품수량: 선적(STDLNR) 내 전체 아이템 출고수량 합계
                "  ROUND(SUM(COALESCE(V.SI_QTSHPO,0)),3) AS QTSHPO_SUM, " +
                // 단위: 선적 내 단위가 단일이면 그 값, 복수면 '(혼합)' 표기
                "  CASE WHEN COUNT(DISTINCT NULLIF(TRIM(V.SI_UOMKEY),'')) > 1 " +
                "       THEN '(혼합)' " +
                "       ELSE MAX(NULLIF(TRIM(V.SI_UOMKEY),'')) END AS UOMKEY, " +
                "  COALESCE(MAX(V.PH_TOTAL_KG), ROUND(SUM(V.SI_QTSHPO * COALESCE(V.M_NETWGT,0)),1)) AS TOTAL_KG, " +
                "  MIN(V.SH_RQSHPD) AS RQSHPD_FROM, " +
                "  MAX(V.SH_RQSHPD) AS RQSHPD_TO, " +
                "  MAX(NULLIF(TRIM(V.SH_CARTON),'')) AS CARTON, " +
                // ★[PR-B 고정차량] 차량번호는 '배차(STDLNR) 단위'인 TMS_PS_DISPATCH_H.NOTE 만 사용한다.
                //   PH 는 STDLNR 단위(DISPATCH_NO) 1행이라 MAX(PH.NOTE)=그 배차의 고유 차량번호 →
                //   같은 납품처가 여러 배차(예:1.4톤+18톤)로 나뉘어도 번지지(bleed) 않는다.
                //   [PR-B22] SH.CARNO 폴백 완전 제거 — SH.CARNO 는 SHPOKY 단위라 폴백 시 1.4톤 배차에
                //   18톤 차량번호가 번져(bleed) 중복 표시되는 부작용이 재발했다(PR#524/#525 폴백 롤백).
                //   레거시(NOTE 공백) 배차는 재배차 시 PH.NOTE 가 채워지며 정상화된다.
                "  MAX(NULLIF(TRIM(V.PH_NOTE),'')) AS CARNO, " +
                // ★[PR-D 고정차량 영구저장] 고정여부는 '저장값(PH.FIX_YN)' 우선 사용.
                //   · 배차저장 시 TMS_PS_DISPATCH_H.FIX_YN 에 기록된 Y/N 이 1차 소스(수기 고정차량도 유지).
                //   · 저장값이 Y/N 이 아닌(레거시) 경우만 기존 VHCMA 조인값(VH.FIX_YN)으로 폴백.
                "  CASE WHEN MAX(CASE WHEN TRIM(COALESCE(V.PH_FIX_YN,'')) IN ('Y','N') THEN 1 ELSE 0 END) = 1 " +
                "       THEN MAX(CASE WHEN TRIM(COALESCE(V.PH_FIX_YN,'')) = 'Y' THEN 'Y' ELSE 'N' END) " +
                "       ELSE MAX(NULLIF(TRIM(V.VH_FIX_YN),'')) END AS FIX_YN, " +
                "  MAX(NULLIF(TRIM(V.SH_VEHINO),'')) AS VEHINO, " +
                "  MAX(V.EFF_DRIVER) AS DRIVER, " +
                "  MAX(V.EFF_DRIVERCEL) AS DRIVERCEL, " +
                "  MAX(NULLIF(TRIM(V.SH_TDLNR),'')) AS TDLNR, " +
                "  MAX(V.SH_LMODAT) AS LMODAT, " +
                "  MAX(V.PH_CARTYPE) AS PH_CARTYPE, " +
                "  MAX(V.PH_STATUS)  AS PH_STATUS, " +
                "  CASE WHEN COUNT(DISTINCT V.SH_DPTNKY) > 1 " +
                "       THEN '(' || COUNT(DISTINCT V.SH_DPTNKY) || '개 납품처)' " +
                "       ELSE MAX(V.SH_DPTNKY) END AS DPTNKY, " +
                "  CASE WHEN COUNT(DISTINCT V.SH_DPTNKY) > 1 " +
                "       THEN '(' || COUNT(DISTINCT V.SH_DPTNKY) || '개 납품처)' " +
                "       ELSE MAX(COALESCE(V.CT_NAME01, V.SH_DPTNKY)) END AS DPTNKYNM " +
                "FROM (" + innerSql + ") V " +
                //   ★[방향 A+] '유효 STDLNR(EFF_STDLNR)' 로 묶는다. 신규 분할문서(SI.STDLNR 공백)는
                //     매핑으로 승계된 가선적번호 그룹에 합류 → 배차확정(SAP선적)탭에서 더 이상 누락되지 않음.
                //   [ORA-22818 안전] V.EFF_STDLNR 은 '컬럼명'(서브쿼리 아님) → GROUP BY/HAVING/ORDER BY 합법.
                "GROUP BY V.EFF_STDLNR " +
                // 유효 STDLNR 이 실제 채번된(공백/NULL 아님) 그룹만.
                //   [Oracle 빈문자열=NULL 안전] 'IS NOT NULL AND LENGTH(TRIM())>0' 로 '값 있음' 판정.
                "HAVING V.EFF_STDLNR IS NOT NULL AND LENGTH(TRIM(V.EFF_STDLNR)) > 0 " +
                "ORDER BY MIN(V.SH_RQSHPD) DESC, V.EFF_STDLNR";

            log.info("[SAP-list] 조회 파라미터 rqFrom={} rqTo={} stknum={} dptnky={}",
                     rqFrom, rqTo, stknum, dptnky);
            log.info("[SAP-list] ==== SQL ====\n{}\nargs={}", sql, args);

            List<Map<String, Object>> rows = wmsJdbc.queryForList(sql, args.toArray());

            // 합계 버튼의 고유 납품문서 수 집계용 목록. 목록 행과 같은 조건에서 뽑아 건수가 어긋나지 않게 한다.
            Map<String, java.util.TreeSet<String>> docsByStdlnr = new HashMap<>();
            for (Map<String, Object> r : wmsJdbc.queryForList(
                    "WITH " + SPLIT_MAP_CTE + " SELECT DISTINCT V.EFF_STDLNR, TRIM(V.SI_SVBELN) AS SVBELN " +
                    "FROM (" + innerSql + ") V WHERE V.EFF_STDLNR IS NOT NULL", args.toArray())) {
                String sv = str(r.get("SVBELN"));
                if (!sv.isEmpty()) docsByStdlnr
                    .computeIfAbsent(str(r.get("EFF_STDLNR")), k -> new java.util.TreeSet<>()).add(sv);
            }
            long itemSum = 0;
            for (Map<String, Object> r : rows) {
                r.put("SVBELN_LIST", String.join(",",
                    docsByStdlnr.getOrDefault(str(r.get("STDLNR")), new java.util.TreeSet<>())));
                itemSum += toLongOr0(r.get("ITEM_CNT"));
            }
            log.info("[SAP-list] 조회 결과: 차량 {}건, 납품문서 행 {}건", rows.size(), itemSum);
            attachMissingItems(rows, rqFrom, rqTo);
            attachSharedDocs(rows);

            // ── 차량유형 코드/명칭 정규화 (Flask 로직 이식) ──
            for (Map<String, Object> d : rows) {
                String cartype = "", carclassCd = "";

                String phCartype = str(d.get("PH_CARTYPE"));
                if (!phCartype.isEmpty()) {
                    cartype = phCartype;
                    carclassCd = name2code.getOrDefault(phCartype, "");
                }
                if (cartype.isEmpty()) {
                    String carton = str(d.get("CARTON"));
                    if (!carton.isEmpty()) {
                        if (code2name.containsKey(carton))      { carclassCd = carton; cartype = code2name.get(carton); }
                        else if (name2code.containsKey(carton)) { cartype = carton; carclassCd = name2code.get(carton); }
                        else                                    { cartype = carton; carclassCd = ""; }
                    }
                }
                if (cartype.isEmpty()) {
                    String vehino = str(d.get("VEHINO"));
                    if (!vehino.isEmpty()) {
                        if (code2name.containsKey(vehino))      { carclassCd = vehino; cartype = code2name.get(vehino); }
                        else if (name2code.containsKey(vehino)) { cartype = vehino; carclassCd = name2code.get(vehino); }
                        else                                    { cartype = vehino; carclassCd = ""; }
                    }
                }
                d.put("CARTYPE", cartype);
                d.put("CARCLASS_CD", carclassCd);
            }

            return Map.of("ok", true, "rows", rows, "total", rows.size());
        } catch (Exception e) { return errMap(e); }
    }

    /** 배차상세(D)에는 있으나 목록에서 빠진 품목을 사유와 함께 각 차량의 MISSING_ITEMS 에 담는다. (SELECT 전용) */
    private void attachMissingItems(List<Map<String, Object>> rows, String rqFrom, String rqTo) {
        try {
            Map<String, List<String>> missing = new HashMap<>();
            List<String> nos = rows.stream().map(r -> str(r.get("STDLNR"))).collect(Collectors.toList());
            for (int from = 0; from < nos.size(); from += 900) {
                List<String> part = nos.subList(from, Math.min(from + 900, nos.size()));
                for (Map<String, Object> d : wmsJdbc.queryForList(
                        "SELECT d.DISPATCH_NO, d.SVBELN, d.QTSHPO, d.SHPOKY, d.SHPOIT, " +
                        "  SI.SHPOKY AS X_SHPOKY, SI.STATIT, SI.STDLNR, xh.RQSHPD, " +
                        "  CASE WHEN " + LIVE_ROW_SQL + " THEN 1 ELSE 0 END AS LIVE, " +
                        "  CASE WHEN EXISTS (SELECT 1 FROM KNRAWMS.TMS_PS_DISPATCH_SPLIT sp " +
                        "                      JOIN KNRAWMS.TMS_SHPDI ni ON ni.SVBELN = TRIM(sp.NEW_SVBELN) " +
                        "                     WHERE TRIM(sp.STDLNR) = d.DISPATCH_NO AND TRIM(sp.NEW_SVBELN) = TRIM(d.SVBELN) " +
                        "                       AND TRIM(ni.STDLNR) IS NULL AND ni.STATIT NOT IN ('FCO','FCN')) " +
                        "       THEN 1 ELSE 0 END AS INHERITED " +
                        "FROM KNRAWMS.TMS_PS_DISPATCH_D d " +
                        "LEFT JOIN KNRAWMS.TMS_SHPDI SI ON SI.SHPOKY = TRIM(TO_CHAR(d.SHPOKY)) AND SI.SHPOIT = TRIM(TO_CHAR(d.SHPOIT)) " +
                        "LEFT JOIN KNRAWMS.TMS_SHPDH xh ON xh.SHPOKY = SI.SHPOKY " +
                        "WHERE d.DISPATCH_NO IN (" + placeholders(part.size()) + ")", part.toArray())) {
                    if (toLongOr0(d.get("INHERITED")) == 1L) continue;
                    String no = str(d.get("DISPATCH_NO")), st = str(d.get("STATIT")),
                           std = str(d.get("STDLNR")), rq = str(d.get("RQSHPD")), why;
                    if (str(d.get("X_SHPOKY")).isEmpty())            why = "TMS_SHPDI 에서 삭제됨";
                    else if (st.equals("FCO") || st.equals("FCN"))    why = "WMS 취소(" + st + ")";
                    else if (std.isEmpty())                           why = "가선적번호 해제됨";
                    else if (!std.equals(no))                         why = "다른 가선적 " + std + " 로 변경됨";
                    else if (toLongOr0(d.get("LIVE")) == 0L)          why = "SAP 신규문서가 WMS 에 반영되지 않음";
                    else if ((!rqFrom.isEmpty() && rq.compareTo(rqFrom) < 0)
                          || (!rqTo.isEmpty() && rq.compareTo(rqTo) > 0)) why = "납품요청일이 " + rq + " 로 변경됨";
                    else continue;
                    missing.computeIfAbsent(no, k -> new ArrayList<>()).add(str(d.get("SVBELN")) + " ("
                        + str(d.get("SHPOKY")) + "/" + str(d.get("SHPOIT")) + ", 수량 "
                        + toQty(d.get("QTSHPO")).toPlainString() + "): " + why);
                }
            }
            for (Map<String, Object> r : rows)
                r.put("MISSING_ITEMS", missing.getOrDefault(str(r.get("STDLNR")), Collections.emptyList()));
            if (!missing.isEmpty()) log.warn("[SAP-list] 배차상세 대비 누락: {}", new java.util.TreeMap<>(missing));
        } catch (Exception e) {
            log.warn("[SAP-list] 배차상세 대조 실패(목록은 정상 반환): {}", e.getMessage());
        }
    }

    /**
     * 배차저장 선적번호가 SAP선적탭에 조회되지 않는 원인 진단용.
     * 특정 가선적번호(STDLNR)로 TMS_SHPDI/TMS_SHPDH 실제 저장 상태를 그대로 반환한다.
     * 브라우저에서 GET /api/ps-sap/diag?stdlnr=260810007T 로 즉시 확인 가능.
     */
    public Map<String, Object> sapDiag(String stdlnr) {
        Map<String, Object> out = new LinkedHashMap<>();
        String key = stdlnr == null ? "" : stdlnr.trim();
        out.put("input_stdlnr", key);
        try {
            // 1) TMS_SHPDI 에 해당 STDLNR 이 실제로 존재하는가 (배차저장 커밋 여부 직접 확인)
            List<Map<String, Object>> siRows = wmsJdbc.queryForList(
                "SELECT SHPOKY, SHPOIT, STDLNR, STKNUM, STATIT, SVBELN, SKUKEY " +
                "FROM KNRAWMS.TMS_SHPDI WHERE STDLNR = ?", key);
            out.put("shpdi_count", siRows.size());
            out.put("shpdi_rows", siRows.size() > 50 ? siRows.subList(0, 50) : siRows);

            // 2) 각 SHPOKY 에 대응하는 TMS_SHPDH(헤더)가 존재하는가 + RQSHPD 값 확인
            //    (SAP선적탭은 TMS_SHPDI JOIN TMS_SHPDH INNER 조인 → 헤더 없으면 탈락)
            if (!siRows.isEmpty()) {
                Set<String> shpokys = new LinkedHashSet<>();
                for (Map<String, Object> r : siRows) shpokys.add(str(r.get("SHPOKY")));
                String ph = shpokys.stream().map(x -> "?").collect(Collectors.joining(","));
                List<Map<String, Object>> shRows = wmsJdbc.queryForList(
                    "SELECT SHPOKY, RQSHPD, DPTNKY, VEHINO, CARTON FROM KNRAWMS.TMS_SHPDH " +
                    "WHERE SHPOKY IN (" + ph + ")", shpokys.toArray());
                out.put("shpdh_count", shRows.size());
                out.put("shpdh_rows", shRows);
                out.put("shpoky_in_shpdi", shpokys.size());

                // 3) TMS_SHPDI JOIN TMS_SHPDH 후 이 STDLNR 이 살아남는가 (SAP 쿼리의 조인 재현)
                Integer joinCnt = wmsJdbc.queryForObject(
                    "SELECT COUNT(*) FROM KNRAWMS.TMS_SHPDI SI " +
                    "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
                    "WHERE SI.STDLNR = ?", Integer.class, key);
                out.put("shpdi_join_shpdh_count", joinCnt);
            }
            out.put("ok", true);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    private String firstNonEmpty(String a, String b) {
        return (a != null && !a.isEmpty()) ? a : (b == null ? "" : b);
    }

    /** 적재뷰 타이틀용 최신 차량번호·SAP 선적번호. 없으면 빈 문자열. (SELECT 전용) */
    public Map<String, Object> loadViewTitle(String stdlnr) {
        String no = str(stdlnr);
        if (no.isEmpty()) return err("stdlnr 필수");
        try {
            List<Object> args = new ArrayList<>();
            String where = dispatchRowsWhere(no, args);
            String stknum = wmsJdbc.queryForObject(
                "SELECT MAX(TRIM(SI.STKNUM)) FROM KNRAWMS.TMS_SHPDI SI WHERE " + where, String.class, args.toArray());
            List<String> carno = wmsJdbc.queryForList(
                "SELECT NOTE FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO = ?", String.class, no);
            return Map.of("ok", true, "stknum", str(stknum), "carno", carno.isEmpty() ? "" : str(carno.get(0)));
        } catch (Exception e) { return errMap(e); }
    }

    public Map<String, Object> sapItems(Map<String, Object> body) {
        // ── 우선순위1: stknum(=TMS_SHPDI.STDLNR) 기반 적재뷰용 아이템 + 차량제원 ──
        //   프론트 _sapShowLoadImage 계약: {stknum, cartype} → {ok, items[], veh}
        //   (적재 시각화 2D/3D 렌더러가 대문자 SKU 아이템 스키마를 기대)
        String stknum = str(body.get("stknum"));
        if (!stknum.isEmpty()) {
            try {
                List<Object> rowArgs = new ArrayList<>();
                String rowsWhere = dispatchRowsWhere(stknum, rowArgs);
                String sql =
                    "SELECT SI.SHPOKY, SI.SHPOIT, SI.SKUKEY, SI.DESC01, " +
                    "  SI.QTSHPO, SI.UOMKEY, " +
                    "  ROUND(SI.QTSHPO * COALESCE(M.NETWGT,0), 1) AS KG_WEIGHT, " +
                    "  COALESCE(M.NETWGT, 0) AS GRSWGT, " +
                    // ── [3D 일치] 원지 1롤 단중(UNIT_WEIGHT) — 배차탭 search 와 '동일' 서브쿼리 ──
                    //   원지 롤수 계산식 rollCount = ceil(KG_WEIGHT / single_w) 의 single_w 가
                    //   이 값이다. 기존엔 sapItems 가 UNIT_WEIGHT 를 주지 않아 프론트가 fallback 600
                    //   으로 계산 → 배차저장 前(자동배차 items, UNIT_WEIGHT 포함)과 3D 롤수/배치가
                    //   달랐다. 여기에 동일 서브쿼리를 추가해 저장 前/後 3D를 일치시킨다.
                    // ── [원지 롤수 정확도] UNIT_WEIGHT = 원지 1롤 단중 ──────────
                    //   기존 MAX(QTYRCV) 는 여러 입고건 최댓값(여러 롤 합산분)을 잡아
                    //   1롤 단중을 과대평가 → 롤수 과소산정 버그. 출고예정정보 PLT당개수
                    //   와 동일 패턴(RECDI 최근입고 1건, LOTA 일치, STATIT='FRV')으로 정정.
                    //   로트 불일치 시 최신 입고 1건 폴백(없으면 0 → 프론트 fallback).
                    "  COALESCE(" +
                    "    (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd " +
                    "      WHERE rd.SKUKEY = SI.SKUKEY AND rd.STATIT = 'FRV' " +
                    "        AND rd.LOTA01 = SI.LOTA01 AND rd.LOTA02 = SI.LOTA02), " +
                    "    (SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd " +
                    "      WHERE rd.SKUKEY = SI.SKUKEY AND rd.STATIT = 'FRV'), " +
                    "    0) AS UNIT_WEIGHT, " +
                    "  SH.DPTNKY, COALESCE(CT.NAME01, SH.DPTNKY) AS DPTNM, " +
                    // ── 적재뷰(3D) 판지 단수 산출용 추가 필드 (출고예정정보 ShipmentService 동일 산식) ──
                    //  · SOK_PER_R : 1R당 SOK 환산계수(MEASI UOMKEY='SOK'). 속포장 분할단위 표현용.
                    //  · PLT_PER_UNIT : 판지(SKUG05='10') RECDI 최근입고 QTYRCV(LOTA 일치, STATIT='FRV').
                    //                   '출고예정정보 PLT당 개수' 와 동일. 벌크/속포장 1PLT=1단 기준.
                    "  COALESCE((SELECT ME.QTAUOM FROM KNRAWMS.MEASI ME " +
                    "             WHERE ME.WAREKY=SH.WAREKY AND ME.MEASKY=SI.MEASKY " +
                    "               AND ME.UOMKEY='SOK' AND ROWNUM=1), 0) AS SOK_PER_R, " +
                    "  CASE WHEN SI.SKUG05='10' THEN " +
                    "       COALESCE((SELECT MAX(rd.QTYRCV) FROM KNRAWMS.RECDI rd " +
                    "                  WHERE rd.SKUKEY = SI.SKUKEY " +
                    "                    AND rd.STATIT = 'FRV' " +
                    "                    AND rd.LOTA01 = SI.LOTA01 " +
                    "                    AND rd.LOTA02 = SI.LOTA02 " +
                    // [PLT당개수 신뢰도] 730일 이내 입고건만 사용 — 오래된 입고(단위변경/이상치) 혼입 방지
                    "                    AND rd.CREDAT >= TO_CHAR(SYSDATE-730,'YYYYMMDD')), 0) " +
                    "       ELSE 0 END AS PLT_PER_UNIT, " +
                    // ── 적재뷰(3D) 판지 1단(1PLT) 높이 산출용 두께 (출고예정정보 '높이(cm)' 산식 동일) ──
                    //  · THICKNESS : TMS_THICKNESS 공통코드(CMCDV) CDESC1(µm).
                    //                코드값 = SKUKEY 3~8번째 자리(SUBSTR(SKUKEY,3,6)) = 프론트 slice(2,8) 동일.
                    //  · 높이(cm) = (QTSHPO × 500 × THICKNESS) / PLT_CNT / 10000  (프론트에서 산출)
                    "  COALESCE((SELECT CASE WHEN REGEXP_LIKE(TRIM(CV.CDESC1),'^[0-9]+(\\.[0-9]+)?$') " +
                    "                          THEN TO_NUMBER(TRIM(CV.CDESC1)) ELSE 0 END " +
                    "             FROM KNRAWMS.CMCDV CV " +
                    "             WHERE CV.CMCDKY='TMS_THICKNESS' " +
                    "               AND CV.CMCDVL=SUBSTR(SI.SKUKEY,3,6) " +
                    "               AND ROWNUM=1), 0) AS THICKNESS " +
                    "FROM KNRAWMS.TMS_SHPDI SI " +
                    "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
                    "LEFT JOIN KNRAWMS.SKUMA M  ON M.SKUKEY  = SI.SKUKEY " +
                    "LEFT JOIN KNRAWMS.BZPTN CT ON CT.PTNRKY = SH.DPTNKY AND CT.PTNRTY = 'CT' " +
                    // ※ STATIT='NEW' 제거: 배차저장은 STDLNR 만 갱신하므로 STATIT='NEW' 를
                    //   강제하면 적재뷰 품목이 "품목 없음" 으로 누락된다. STDLNR 기준으로 통일.
                    "WHERE " + rowsWhere +
                    "ORDER BY SI.SVBELN, SI.SHPOKY, CAST(SI.SHPOIT AS INTEGER)";
                List<Map<String, Object>> items = wmsJdbc.queryForList(sql, rowArgs.toArray());

                // 차량 제원(veh): cartype 기준 TMS_DS_VEHICLE(MariaDB) 1건
                Map<String, Object> veh = null;
                String cartype = str(body.get("cartype"));
                if (!cartype.isEmpty()) {
                    try {
                        List<Map<String, Object>> vs = tmsJdbc.queryForList(
                            "SELECT CARTYPE, LENGTH_M, WIDTH_M, HEIGHT_M, LOAD_TON, PALLET_HEIGHT_M " +
                            "FROM KNRAWMS.TMS_DS_VEHICLE WHERE CARTYPE=? FETCH FIRST 1 ROWS ONLY", cartype);
                        if (!vs.isEmpty()) veh = vs.get(0);
                    } catch (Exception ignore) { /* veh 없으면 프론트 기본치수 */ }
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("items", items);
                out.put("veh", veh);
                // ── [3D 통일/재현] 3D 배치(roll_layout) 확보 우선순위 ─────────────────
                //   ① 배차 당시 저장 스냅샷(TMS_PS_DISPATCH_H.LOAD_LAYOUT, stknum=DISPATCH_NO)
                //      → 배차 시점의 PS제약조건 3D 물리검증 결과를 '그대로' 재현(가장 정확).
                //   ② 스냅샷이 없으면(구 배차/미저장) computeLoadLayout 로 현재 제약조건 실시간 산출.
                //   ③ 그래도 실패면 roll_layout 미포함 → 프론트 기하 추정 fallback.
                boolean layoutFromSnapshot = false;
                try {
                    List<Map<String, Object>> lrows = tmsJdbc.queryForList(
                        "SELECT LOAD_LAYOUT FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO = ?", stknum);
                    if (!lrows.isEmpty()) {
                        // CLOB 안전 변환(Oracle 은 CLOB 을 java.sql.Clob 로 줄 수 있음)
                        String snap = clobToString(lrows.get(0).get("LOAD_LAYOUT"));
                        if (snap != null && !snap.isBlank()) {
                            out.put("load_layout_json", snap);   // 프론트가 JSON.parse 하여 사용
                            layoutFromSnapshot = true;
                        }
                    }
                } catch (Exception se) {
                    // LOAD_LAYOUT 컬럼 미생성(DDL 전) 등 → 조용히 실시간 산출로 진행
                    log.warn("[SAP-items] LOAD_LAYOUT 조회 스킵(무시): {}", se.getMessage());
                }
                // ★[속합짐] 스냅샷 유무와 무관하게 적용 제약(applied_constraints)을 응답에 담는다.
                //   프론트 sap/배차확정탭 3D·2D 가 '새 세션(자동배차 미실행)'에서도 판지 속합짐
                //   (BOARD_SOK_*)을 그릴 수 있도록, computeLoadLayout 이 산출한 현재 적용 제약을 전달.
                //   · 스냅샷이 없을 때: roll_layout + applied_constraints 모두 산출값 사용.
                //   · 스냅샷이 있을 때: roll_layout 은 스냅샷(배차 당시)을 쓰되, 판지 합짐 제약은
                //     현재 활성 제약(applied_constraints)으로 프론트가 _lvComputePlacement 산출.
                try {
                    Map<String, Object> layout = autoDispatchService.computeLoadLayout(items, cartype, null);
                    if (layout != null) {
                        if (!layoutFromSnapshot) {
                            out.put("roll_layout",        layout.get("roll_layout"));
                            out.put("roll3d_fits",        layout.get("roll3d_fits"));
                            out.put("board_max_height_m", layout.get("board_max_height_m"));
                        }
                        // 현재 품목·차량 기준 배치 좌표. 스냅샷 좌표가 현재 품목과 맞지 않을 때도 쓰므로 항상 전달한다.
                        if (layout.get("load_plan") != null) out.put("load_plan", layout.get("load_plan"));
                        // applied_constraints 는 스냅샷 유무와 무관하게 항상 전달(판지 속합짐 반영용).
                        if (layout.get("applied_constraints") != null) {
                            out.put("applied_constraints", layout.get("applied_constraints"));
                        }
                    }
                } catch (Exception le) {
                    log.warn("[SAP-items] roll_layout/applied_constraints 산출 실패(무시, 기하추정 fallback): {}", le.getMessage());
                }
                return out;
            } catch (Exception e) { return errMap(e); }
        }

        // ── 우선순위2(하위호환): disp_h_id 기반 TMS_PS_DISPATCH_D 원시행 ──
        Long dispHId = toLong(body.get("disp_h_id"));
        if (dispHId == null) return err("stknum 또는 disp_h_id 필수");
        try {
            List<Map<String, Object>> rows = tmsJdbc.queryForList(
                "SELECT d.*, h.CARTYPE, h.DISP_DATE FROM KNRAWMS.TMS_PS_DISPATCH_D d " +
                "JOIN KNRAWMS.TMS_PS_DISPATCH_H h ON h.DISP_H_ID=d.DISP_H_ID " +
                "WHERE d.DISP_H_ID=? ORDER BY d.ITEM_SEQ", dispHId
            );
            return Map.of("ok", true, "rows", rows);
        } catch (Exception e) { return errMap(e); }
    }

    /**
     * 선택한 가선적번호(STDLNR)에 매핑된 납품문서 상세 목록.
     * Flask: api_ps_sap_docs 이식.
     *   입력 : { stknum }  (= TMS_SHPDI.STDLNR 값)
     *   기준 : SI.STDLNR = ?   (STATIT/STATUS 무관 → 배차저장·DRAFT 포함)
     *   반환 : 프론트 _sapDocColDefs 기대 컬럼
     *          (SVBELN/SHPOKY/SHPOIT/RQSHPD/DPTNKYNM/SKUKEY/DESC01/QTSHPO/UOMKEY/LINE_KG 등)
     *
     * ■ DataSource: TMS_SHPDI/TMS_SHPDH/SKUMA/BZPTN → Oracle KNRAWMS (wmsJdbc)
     */
    public Map<String, Object> sapDocs(Map<String, Object> body) {
        String stknum = str(body.get("stknum"));   // UI에서 STKNUM 키로 전달 (= STDLNR 값)
        if (stknum.isEmpty()) return err("stknum 필수");
        try {
            List<Object> rowArgs = new ArrayList<>();
            String rowsWhere = dispatchRowsWhere(stknum, rowArgs);
            String sql =
                "SELECT " +
                "  SI.STDLNR AS STKNUM, " +
                "  SI.SVBELN, SI.SHPOKY, SI.SHPOIT, SI.STATIT, SI.SKUKEY, SI.DESC01, " +
                "  SI.QTSHPO, SI.UOMKEY, SI.QTSHPD, " +
                "  ROUND(SI.QTSHPO * COALESCE(M.NETWGT,0), 1) AS LINE_KG, " +
                "  COALESCE(M.NETWGT, 0) AS NETWGT, " +
                "  SH.RQSHPD, SH.DPTNKY, " +
                "  COALESCE(CT.NAME01, SH.DPTNKY) AS DPTNKYNM, " +
                "  SH.SHPMTY, SH.CARTON, SH.CARNO, SH.VEHINO, SH.DRIVER, SH.DRIVERCEL " +
                "FROM KNRAWMS.TMS_SHPDI SI " +
                "JOIN KNRAWMS.TMS_SHPDH SH ON SI.SHPOKY = SH.SHPOKY " +
                "LEFT JOIN KNRAWMS.SKUMA M  ON M.SKUKEY  = SI.SKUKEY " +
                "LEFT JOIN KNRAWMS.BZPTN CT ON CT.PTNRKY = SH.DPTNKY AND CT.PTNRTY = 'CT' " +
                // ※ STATIT='NEW' 제거: 배차저장은 STDLNR 만 갱신하므로 STATIT='NEW' 를
                //   강제하면 납품문서 상세가 누락된다. STDLNR 기준으로 통일.
                "WHERE " + rowsWhere +
                "ORDER BY SI.SVBELN, SI.SHPOKY, CAST(SI.SHPOIT AS INTEGER)";
            List<Map<String, Object>> rows = wmsJdbc.queryForList(sql, rowArgs.toArray());
            for (Map<String, Object> r : rows) r.put("STKNUM", stknum);   // 승계행은 STDLNR 이 공백
            return Map.of("ok", true, "rows", rows, "total", rows.size());
        } catch (Exception e) { return errMap(e); }
    }

    public Map<String, Object> vehicleSearch(Map<String, Object> body) {
        try {
            // KNRAWMS.VHCMA (차량마스터) → wmsJdbc
            // ── 검색 조건 ──
            //   vehicle_no    : 차량번호 부분검색 (VEHICLE_NO LIKE)
            //   driver_name   : 기사명 부분검색 (DRIVER_NAME LIKE)
            //   vehicle_class : 차량톤수(공통코드 TMS_CARCLASS10 유형코드) → VEHICLE_CLASS 정확일치
            //   ※ [변경] 기존 CARTYPE(=CARCLASS_CD) 자동 필터링 제거.
            //     운영 데이터상 VHCMA.CARTYPE 과 CARCLASS_CD 매칭이 맞지 않아
            //     "조회된 차량이 없습니다" 가 발생했음 → 사용자가 직접 톤수코드로
            //     VEHICLE_CLASS 를 조회하는 방식으로 변경.
            String vehicleNo    = str(body.get("vehicle_no"));
            String driverName   = str(body.get("driver_name"));
            String vehicleClass = str(body.get("vehicle_class"));

            StringBuilder sql = new StringBuilder(
                "SELECT * FROM KNRAWMS.VHCMA WHERE (USE_YN IS NULL OR USE_YN='Y')");
            List<Object> args = new ArrayList<>();
            if (!vehicleNo.isEmpty()) {
                sql.append(" AND VEHICLE_NO LIKE ?");
                args.add("%" + vehicleNo + "%");
            }
            if (!driverName.isEmpty()) {
                sql.append(" AND DRIVER_NAME LIKE ?");
                args.add("%" + driverName + "%");
            }
            if (!vehicleClass.isEmpty()) {
                sql.append(" AND VEHICLE_CLASS = ?");
                args.add(vehicleClass);
            }
            sql.append(" ORDER BY VEHICLE_ID FETCH FIRST 100 ROWS ONLY");

            List<Map<String, Object>> rows = wmsJdbc.queryForList(sql.toString(), args.toArray());
            // 프론트는 data.rows 를 사용 → rows 키로 반환(호환 위해 vehicles 도 함께 제공)
            Map<String, Object> resp = new HashMap<>();
            resp.put("ok", true);
            resp.put("rows", rows);
            resp.put("vehicles", rows);
            return resp;
        } catch (Exception e) { return errMap(e); }
    }

    /**
     * 가선적번호에 차량을 배정한다. 입력: { stdlnr, vehicle_no, driver_name, contact_no }
     *
     * <p>차량번호·기사명·연락처를 모두 배차 헤더(가선적번호당 1행)에 저장하므로, 한 납품문서를 여러 차량이
     * 나눠 실어도 서로 섞이지 않는다. SAP 선적생성 후에도 변경할 수 있다. 배차 차종(CARTYPE)은 적재 검증
     * 기준이라 바꾸지 않는다.</p>
     */
    @Transactional
    public Map<String, Object> assignVehicle(Map<String, Object> body) {
        String stdlnr = str(body.get("stdlnr")), vehicleNo = str(body.get("vehicle_no"));
        String driver = str(body.get("driver_name")), contact = str(body.get("contact_no"));
        if (stdlnr.isEmpty() || vehicleNo.isEmpty()) return err("가선적번호와 차량번호는 필수입니다.");
        try {
            String masterFix = wmsJdbc.queryForObject(
                "SELECT MAX(TRIM(FIX_YN)) FROM KNRAWMS.VHCMA WHERE TRIM(VEHICLE_NO) = ?", String.class, vehicleNo);
            boolean driverCols = hasDriverColumns();
            // 같은 차량을 다시 고르면 수기로 지정한 고정여부를 유지하고, 다른 차량이면 차량마스터 값을 따른다.
            List<Object> args = new ArrayList<>(List.of(vehicleNo, "Y".equals(str(masterFix)) ? "Y" : "N", vehicleNo));
            if (driverCols) { args.add(driver); args.add(contact); }
            args.add(stdlnr);
            int updated = tmsJdbc.update(
                "UPDATE KNRAWMS.TMS_PS_DISPATCH_H SET FIX_YN = CASE WHEN TRIM(NOTE) = ? THEN FIX_YN ELSE ? END, NOTE = ? " +
                (driverCols ? ", DRIVER_NM = ?, DRIVER_TEL = ? " : "") +
                "WHERE DISPATCH_NO = ? AND COALESCE(STATUS,' ') NOT IN ('CANCELLED','TEMP')", args.toArray());
            if (updated == 0) return err("저장된 배차를 찾을 수 없습니다: " + stdlnr);
            if (!driverCols)
                log.warn("[차량배정] TMS_PS_DISPATCH_H 에 DRIVER_NM/DRIVER_TEL 컬럼이 없어 차량번호만 저장 (sql/FIX_PS_DISPATCH_H_ADD_DRIVER.sql 실행 필요)");
            log.info("[차량배정] 가선적번호={}, 차량번호={}, 기사명={}", stdlnr, vehicleNo, driver);
            String fixYn = tmsJdbc.queryForObject(
                "SELECT MAX(FIX_YN) FROM KNRAWMS.TMS_PS_DISPATCH_H WHERE DISPATCH_NO = ?", String.class, stdlnr);
            return Map.of("ok", true, "carno", vehicleNo, "driver", driver, "drivercel", contact, "fix_yn", str(fixYn));
        } catch (Exception e) { return errMap(e); }
    }

    private volatile boolean driverColumnsFound;

    /** 배차 헤더에 기사 컬럼이 있는지. 없으면 매번 다시 확인하므로 DDL 실행 후 재기동이 필요 없다. */
    private boolean hasDriverColumns() {
        if (driverColumnsFound) return true;
        try {
            Integer cnt = wmsJdbc.queryForObject(
                "SELECT COUNT(*) FROM ALL_TAB_COLUMNS WHERE OWNER='KNRAWMS' AND TABLE_NAME='TMS_PS_DISPATCH_H' " +
                "AND COLUMN_NAME IN ('DRIVER_NM','DRIVER_TEL')", Integer.class);
            driverColumnsFound = cnt != null && cnt == 2;
        } catch (Exception e) {
            log.warn("[차량배정] 기사 컬럼 확인 실패(차량마스터 값으로 표시): {}", e.getMessage());
        }
        return driverColumnsFound;
    }

    // ════════════════════════════════════════════════════════════════
    //  WMS_IFC301 공통처리 API 호출 / 환경 감지 / STDOUT.LOG
    // ════════════════════════════════════════════════════════════════

    /**
     * 실행 환경 감지.
     *   시스템프로퍼티/환경변수 APP_ENV|SPRING_PROFILES_ACTIVE 가 production/prod → 'prod'
     *   그 외 → 'dev'
     */
    private String detectEnv() {
        String v = firstNonEmpty(
            System.getProperty("app.env"),
            firstNonEmpty(System.getenv("APP_ENV"),
                firstNonEmpty(System.getProperty("spring.profiles.active"),
                    System.getenv("SPRING_PROFILES_ACTIVE")))).toLowerCase();
        return (v.contains("prod")) ? "prod" : "dev";
    }

    private String wmsIfcUrl(String env) {
        return "prod".equals(env) ? WMS_IFC_URL_PROD : WMS_IFC_URL_DEV;
    }

    /**
     * 선적생성/삭제 후 WMS_IFC301 공통처리 API 호출.
     *   payload: { GUBUN, STDLNR, TKNUM }
     */
    private Map<String, Object> callWmsIfc301(String stdlnr, String tknum, String gubun, String env) {
        String url = wmsIfcUrl(env);
        String gubunLabel = "C".equals(gubun) ? "선적생성" : ("D".equals(gubun) ? "선적삭제" : gubun);
        String payload = String.format(
            "{\"GUBUN\":\"%s\",\"STDLNR\":\"%s\",\"TKNUM\":\"%s\"}",
            jsonEsc(gubun), jsonEsc(stdlnr), jsonEsc(tknum));

        // ── WMS_IFC301 요청 상세 로그 (가독성 좋게 STDOUT.LOG 기록) ──
        StringBuilder reqLog = new StringBuilder();
        reqLog.append(System.lineSeparator());
        reqLog.append("┌──────────────── WMS API 요청 (WMS_IFC301) ────────────────").append(System.lineSeparator());
        reqLog.append("│ ENV     : ").append(env).append(System.lineSeparator());
        reqLog.append("│ METHOD  : POST").append(System.lineSeparator());
        reqLog.append("│ URL     : ").append(url).append(System.lineSeparator());
        reqLog.append("│ [BODY]").append(System.lineSeparator());
        reqLog.append("│   GUBUN  = '").append(gubun).append("' (").append(gubunLabel).append(")").append(System.lineSeparator());
        reqLog.append("│   STDLNR = '").append(stdlnr).append("'  (가선적번호)").append(System.lineSeparator());
        reqLog.append("│   TKNUM  = '").append(tknum).append("'  (SAP 선적번호)").append(System.lineSeparator());
        reqLog.append("└────────────────────────────────────────────────────────────");
        stdoutLog(reqLog.toString());
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(WMS_API_READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                // POST 방식 명시 (WMS_IFC301 은 POST 만 지원 — GET 은 'method not supported' 오류)
                .method("POST", HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int sc = resp.statusCode();
            String bodyText = resp.body() == null ? "" : resp.body();
            String snippet = bodyText.length() > 500 ? bodyText.substring(0, 500) : bodyText;
            boolean ok = sc >= 200 && sc < 300;
            // 리다이렉트(3xx) 감지 — WMS 앞단(L4/L7) 이 리다이렉트하면 POST 가 유실될 수 있음
            String location = resp.headers().firstValue("Location").orElse("");
            boolean redirected = sc >= 300 && sc < 400;

            // ── WMS_IFC301 응답 상세 로그 ──
            StringBuilder resLog = new StringBuilder();
            resLog.append(System.lineSeparator());
            resLog.append("┌──────────────── WMS API 응답 (WMS_IFC301) ────────────────").append(System.lineSeparator());
            resLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            resLog.append("│ METHOD  : POST").append(System.lineSeparator());
            resLog.append("│ 성공여부 : ").append(ok ? "성공" : "실패").append(System.lineSeparator());
            resLog.append("│ STATUS  : ").append(sc).append(System.lineSeparator());
            if (redirected) {
                resLog.append("│ ▶ 경고  : 3xx 리다이렉트 감지 → Location='").append(location).append("'").append(System.lineSeparator());
                resLog.append("│           (리다이렉트 추종 시 POST→GET 변환되어 실패하므로 자동추종 금지됨. WMS 앞단 설정 확인 필요)").append(System.lineSeparator());
            }
            resLog.append("│ BODY    : ").append(snippet.isEmpty() ? "(없음)" : snippet).append(System.lineSeparator());
            resLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(resLog.toString());
            log.info("WMS_IFC301 호출: ok={}, status={}, stdlnr={}, tknum={}, gubun={}", ok, sc, stdlnr, tknum, gubun);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", ok);
            r.put("status_code", sc);
            r.put("body", snippet);
            return r;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            String diag = diagnoseWmsNetworkError(url, ex);
            StringBuilder errLog = new StringBuilder();
            errLog.append(System.lineSeparator());
            errLog.append("┌──────────────── WMS API 오류 (WMS_IFC301) ────────────────").append(System.lineSeparator());
            errLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            errLog.append("│ STDLNR  : ").append(stdlnr).append(" / TKNUM : ").append(tknum).append(" / GUBUN : ").append(gubun).append(System.lineSeparator());
            errLog.append("│ 예외유형 : ").append(ex.getClass().getName()).append(System.lineSeparator());
            errLog.append("│ ERROR   : ").append(ex.getMessage()).append(System.lineSeparator());
            errLog.append("│ ▶ 진단  : ").append(diag).append(System.lineSeparator());
            errLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(errLog.toString());
            log.error("WMS_IFC301 호출 실패: stdlnr={}, tknum={}, msg={}", stdlnr, tknum, ex.getMessage(), ex);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", ex.getMessage());
            r.put("diagnosis", diag);
            return r;
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  납품분할 (PS배차 > 납품분할) — SAP RFC(개발중) + WMS API 호출
    // ════════════════════════════════════════════════════════════════

    /**
     * 납품분할 처리 — <b>납품문서(SVBELN) 단위 1회 호출</b>.
     *
     * <pre>
     * 처리 순서
     *   1) 입력(splits) 로 RFC 입력 파라메터 목록 구성
     *        [ {"SVBELN","SPOSNR","SKUKEY","SPLIT_QTY"}, ... ]  (아이템 복수, 요청은 1회)
     *   2) SAP RFC 호출 (납품문서 단위 1회)
     *        ※ RFC 는 개발단계 — 확정 전까지 실제 호출하지 않도록 if(false) 로 게이트.
     *          (RFC 명/파라메터가 확정되면 if(true) 로 전환)
     *          현재는 RFC 성공으로 간주하고 다음 단계 진행.
     *   3) RFC 성공 시 WMS_IFC301 API 호출
     *        ※ 개발환경 도메인(https://wmsdev.kleannara.com, 443)은 WAS 서버에서 방화벽 차단 →
     *          도달 가능한 IP(http://10.2.14.190:8182) 로 호출 (wmsIfcUrl(env) 기본값에 반영됨).
     * </pre>
     *
     * @param svbeln 납품문서번호 (SVBELN)
     * @param splits [{SVBELN,SPOSNR,skukey,desc01,org_qty,split_qty}, ...]
     * @return { ok, splits }
     */
    public Map<String, Object> shipmentSplit(String svbeln, List<Map<String, Object>> splits) {
        // 기존 호환: WMS I/F 를 '매 SVBELN 분할 직후' 호출(과거 동작).
        return shipmentSplit(svbeln, splits, /*skipWmsIfc=*/false);
    }

    /**
     * 납품분할 처리 — WMS I/F 호출 시점 제어 오버로드.
     *
     * <p>[WMS I/F 1회 호출 설계] skipWmsIfc=true 면 이 메서드는 'SAP 납품분할 RFC +
     * TMS_PS_DISPATCH_D 문서번호 갱신'까지만 수행하고 <b>WMS 공통처리 API(TMS_IFC3012)는
     * 호출하지 않는다</b>. 호출측(배차저장 분할 루프)이 모든 SVBELN 의 SAP 분할을 끝낸 뒤,
     * 누적된 분할결과로 {@link #flushWmsIfcSplit(List)} 를 <b>1회</b> 호출해 WMS I/F 를 모은다.</p>
     *
     * <p>[배경] 과거엔 SVBELN 단위로 shipmentSplit 가 반복 호출되며 WMS I/F 도 매번(예:18회)
     * 호출됐다. 그 사이 WMS 가 SAP 분할문서를 역방향 I/F 하면서 배차저장 데이터와
     * 충돌/누락/유실 위험이 있었다. → WMS I/F 를 '모든 납품분할 이후 1회'로 모은다.</p>
     *
     * @param skipWmsIfc true 면 WMS I/F(TMS_IFC3012) 호출을 보류(호출측이 나중에 1회 flush)
     */
    public Map<String, Object> shipmentSplit(String svbeln, List<Map<String, Object>> splits, boolean skipWmsIfc) {
        if (svbeln == null || svbeln.isBlank()) return err("납품문서(SVBELN) 필수");
        if (splits == null || splits.isEmpty())  return err("splits 필수");

        // ── 1) RFC 입력 파라메터 구성: [{SVBELN,SPOSNR,SKUKEY,SPLIT_QTY}, ...] ──
        List<Map<String, Object>> rfcParams = new ArrayList<>();
        for (Map<String, Object> s : splits) {
            String sVbeln  = firstNonEmpty(str(s.get("SVBELN")), svbeln);
            String sPosnr  = str(s.get("SPOSNR"));
            String sSkukey = firstNonEmpty(str(s.get("SKUKEY")), str(s.get("skukey")));
            BigDecimal splitQty = toQty(s.get("split_qty") != null ? s.get("split_qty") : s.get("SPLIT_QTY"));
            // ★[SAP 분할 신규행 가선적 승계] 이 조각이 배차된 가선적번호(dispatch_no=STDLNR).
            //   프론트가 split 요청 splits[]에 dispatch_no 를 실어 보낸다(없으면 공백).
            //   updateTmsSplitDocNo 가 SAP 채번 신규 SVBELN_O 행의 STDLNR 부여/기존행 비노출에
            //   1:1 로 사용한다. (각 조각이 자기 가선적번호를 들고 가 수량/순번 추측매칭 불필요)
            String sDispatchNo = firstNonEmpty(str(s.get("dispatch_no")), str(s.get("DISPATCH_NO")));
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("SVBELN",    sVbeln);
            p.put("SPOSNR",    sPosnr);
            p.put("SKUKEY",    sSkukey);
            p.put("SPLIT_QTY", splitQty);
            p.put("DISPATCH_NO", sDispatchNo);   // 가선적번호(STDLNR) 보존
            // ★[증상1 근본수정] 조각 고유키(NEW_SHPOKY/NEW_SHPOIT) 패스스루 복원.
            //   saveDispatch(splitTmsShpdiRow)가 조각마다 채번한 '고유 SHPOIT'(원본 MAX+10)를
            //   splits[] 로 넘겨도, 과거엔 이 RFC param(p) 구성에서 복사하지 않아 updateTmsSplitDocNo
            //   가 p.get("NEW_SHPOIT")=null → '폴백(DISPATCH_NO+ORG_SHPOIT)' 경로로만 매칭했다.
            //   같은 원본(ORG_SHPOIT 동일)이 N조각으로 분할될 때 폴백은 조각을 1:1 구분 못 해
            //   첫 조각만 갱신되고 나머지는 '갱신 0건(매칭 실패)' → SAP 신규 SVBELN_O 행 STDLNR
            //   승계 실패 → 미배차 다수/차량 소실(예:59→58). NEW_* 를 그대로 실어 '정확' 경로로
            //   조각 1건=1행 매칭되게 한다. (SAP RFC T_DATA 입력엔 쓰이지 않는 패스스루 필드)
            p.put("NEW_SHPOKY", str(s.get("NEW_SHPOKY")));
            p.put("NEW_SHPOIT", str(s.get("NEW_SHPOIT")));
            rfcParams.add(p);
        }

        // 수동 분할에서 분할수량 합계가 원수량과 같으면 전량분할이다. SAP 호출 전에 검증한다.
        List<Map<String, Object>> fullPieces = new ArrayList<>();
        String fullErr = markFullSplits(splits, rfcParams, fullPieces);
        if (fullErr != null) return err(fullErr);

        // ── 요청 로그 (가독성) ──
        StringBuilder reqLog = new StringBuilder();
        reqLog.append(System.lineSeparator());
        reqLog.append("┌──────────────── 납품분할 요청 (SAP RFC 입력) ────────────────").append(System.lineSeparator());
        reqLog.append("│ SVBELN  : ").append(svbeln).append("  (납품문서 단위 1회 호출)").append(System.lineSeparator());
        reqLog.append("│ 아이템수 : ").append(rfcParams.size()).append(System.lineSeparator());
        for (Map<String, Object> p : rfcParams) {
            reqLog.append("│   - SPOSNR=").append(p.get("SPOSNR"))
                  .append(", SKUKEY=").append(p.get("SKUKEY"))
                  .append(", SPLIT_QTY=").append(p.get("SPLIT_QTY")).append(System.lineSeparator());
        }
        reqLog.append("└────────────────────────────────────────────────────────────");
        stdoutLog(reqLog.toString());

        // ── 2) SAP RFC 호출 (Z_TMS_DELIVERY_SPLIT / TABLES T_DATA) ──
        Map<String, Object> rfc = callSapRfcDeliverySplit(rfcParams);
        boolean rfcOk  = Boolean.TRUE.equals(rfc.get("ok"));
        String  rfcMsg = str(rfc.get("msg"));

        // 전량분할은 원본에 남는 수량이 없으므로 원본 행을 신규문서로 바꾼다(WMS 호출 전에 끝나야 한다).
        for (Map<String, Object> p : fullPieces) renumberFullSplitRow(svbeln, p);

        if (!rfcOk) {
            // SAP 는 행 단위로 커밋하므로 실패가 섞여도 성공(S)한 신규문서는 이미 존재한다. 성공분은 반영한다.
            boolean partial = rfcParams.stream().anyMatch(p ->
                "S".equalsIgnoreCase(str(p.get("MSGTY"))) && !str(p.get("SVBELN_O")).isBlank());
            stdoutLog("납품분할 SAP RFC " + (partial ? "부분 실패 → 성공분만 반영: " : "실패 → WMS API 미호출: ") + rfcMsg);
            if (partial) {
                updateTmsSplitDocNo(svbeln, rfcParams);
                if (!skipWmsIfc) callWmsIfc301Split(svbeln, rfcParams, detectEnv());
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("partial", partial);
            r.put("ok", false);
            r.put("error", "SAP RFC 실패: " + rfcMsg);
            r.put("rfc_msg", rfcMsg);
            r.put("mock", rfc.get("mock"));
            r.put("splits", rfcParams);   // 실패해도 입력값(+부분 SVBELN_O) 반환
            return r;
        }

        // ── 2-1) SAP 채번 결과(SVBELN_O)를 프론트/TMS 갱신용 필드로 승격 ──
        //   TMS 가 임시 분할했던 납품문서번호를 SAP 기준(SVBELN_O)으로 대체한다.
        //   - SHPOKY / SVBELN : SAP 채번된 신규 납품문서번호(SVBELN_O)
        //   - SHPOIT / SPOSNR : 품목순번(동일 유지)
        //   - ORG_SHPOKY      : 분할 대상(원본) 납품문서번호(SVBELN)
        //   - ORG_SHPOIT      : 원본 품목순번(SPOSNR)
        for (Map<String, Object> p : rfcParams) {
            String svbelnO = str(p.get("SVBELN_O"));
            String orgVbeln = str(p.get("SVBELN"));
            String posnr    = str(p.get("SPOSNR"));
            if (!svbelnO.isBlank()) {
                p.put("SHPOKY", svbelnO);
                p.put("SVBELN", svbelnO);     // 신규 문서번호로 갱신
            }
            p.put("SHPOIT",     posnr);
            p.put("ORG_SHPOKY", orgVbeln);
            p.put("ORG_SHPOIT", posnr);
            p.put("SKUKEY",     str(p.get("SKUKEY")));
            p.put("QTSHPO",     toQty(p.get("SPLIT_QTY")));
            p.put("IS_SPLIT",   1);
        }

        // ── 3) RFC 성공 → WMS_IFC301 API 호출 (개발환경 IP URL 사용) ──
        //   rfcParams 각 항목에는 이미 callSapRfcDeliverySplit() 에서 SVBELN_O 가 채워져 있음.
        //   [WMS I/F 1회 호출] skipWmsIfc=true 면 여기서 호출하지 않고, 호출측이 모든 SVBELN
        //   분할을 끝낸 뒤 flushWmsIfcSplit() 로 '1회' 모아서 호출한다.
        String env = detectEnv();
        Map<String, Object> wmsResult;
        if (skipWmsIfc) {
            wmsResult = new LinkedHashMap<>();
            wmsResult.put("ok", true);                 // SAP 분할은 성공 → 이 단계는 성공 처리
            wmsResult.put("deferred", true);           // WMS I/F 는 뒤에서 1회 flush 예정
            stdoutLog("납품분할 WMS I/F 보류(skipWmsIfc) — SVBELN=" + svbeln
                    + " : 모든 납품분할 완료 후 TMS_IFC3012 를 1회만 호출합니다.");
        } else {
            wmsResult = callWmsIfc301Split(svbeln, rfcParams, env);
        }

        // ── 4) TMS DB(TMS_PS_DISPATCH_D) 임의 분할 납품문서번호 → SAP SVBELN_O 갱신 ──
        //   이미 저장된 분할행(ORG_SHPOKY=원본 SVBELN, SHPOIT=SPOSNR)이 있으면
        //   SHPOKY 를 SAP 채번번호로 갱신한다. (저장 전이면 update 0건 → 무해)
        //   ※ 이 갱신은 WMS I/F 와 무관(TMS 내부 DB)하므로 skipWmsIfc 여부와 상관없이 수행한다.
        int updated = updateTmsSplitDocNo(svbeln, rfcParams);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", Boolean.TRUE.equals(wmsResult.get("ok")));
        r.put("rfc_msg", rfcMsg);
        r.put("mock", rfc.get("mock"));
        r.put("wms", wmsResult);
        r.put("wms_deferred", skipWmsIfc);   // 호출측이 flush 대상인지 식별
        r.put("tms_updated", updated);
        r.put("splits", rfcParams);   // SVBELN_O(=SHPOKY) 포함 → 프론트 로컬 갱신 + WMS flush 입력
        return r;
    }

    /**
     * 수동 분할 요청의 품목별 합계를 TMS_SHPDI 수량과 대조해 전량분할을 찾는다.
     * 전량이면 마지막 조각에 원본 행 키를 붙여 fullPieces 에 담는다. 배차저장 분할(dispatch_no 있음)은 대상이 아니다.
     *
     * @return 오류 메시지. 정상이면 null
     */
    private String markFullSplits(List<Map<String, Object>> splits, List<Map<String, Object>> rfcParams,
                                  List<Map<String, Object>> fullPieces) {
        Map<String, List<Integer>> byRow = new LinkedHashMap<>();
        for (int i = 0; i < splits.size(); i++) {
            String poky = str(splits.get(i).get("SHPOKY")), poit = str(splits.get(i).get("SHPOIT"));
            if (str(rfcParams.get(i).get("DISPATCH_NO")).isEmpty() && !poky.isEmpty() && !poit.isEmpty())
                byRow.computeIfAbsent(poky + "|" + poit, k -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<Integer>> e : byRow.entrySet()) {
            String[] key = e.getKey().split("\\|");
            List<Map<String, Object>> rows = wmsJdbc.queryForList(
                "SELECT CASE WHEN TRIM(SKUG05)='20' THEN QTYORG ELSE QTSHPO END AS QTY, STDLNR " +
                "FROM KNRAWMS.TMS_SHPDI WHERE SHPOKY=? AND SHPOIT=?", key[0], key[1]);
            if (rows.isEmpty()) continue;
            BigDecimal org = toQty(rows.get(0).get("QTY")), sum = BigDecimal.ZERO;
            for (int i : e.getValue()) sum = sum.add(toQty(rfcParams.get(i).get("SPLIT_QTY")));
            Map<String, Object> last = rfcParams.get(e.getValue().get(e.getValue().size() - 1));
            String label = "납품문서 " + str(last.get("SVBELN")) + " 품목 " + str(last.get("SPOSNR"));
            int cmp = sum.compareTo(org);
            if (cmp > 0) return label + ": 분할수량 합계(" + sum.toPlainString() + ")가 현재 수량("
                + org.toPlainString() + ")보다 많습니다. 재조회 후 다시 시도하세요.";
            if (cmp < 0) continue;
            String stdlnr = str(rows.get(0).get("STDLNR"));
            if (!stdlnr.isEmpty()) return label + ": 가선적번호 " + stdlnr
                + " 에 배차된 품목은 전량분할할 수 없습니다. 배차삭제 후 분할하세요.";
            last.put("FULL_SHPOKY", key[0]);
            last.put("FULL_SHPOIT", key[1]);
            last.put("FULL_ORG_QTY", org);
            fullPieces.add(last);
        }
        return null;
    }

    /** 전량분할된 원본 행을 마지막 조각의 신규문서로 바꾼다. 나머지 조각은 WMS 가 신규문서로 넣는다. */
    private void renumberFullSplitRow(String orgSvbeln, Map<String, Object> p) {
        String newSvbeln = str(p.get("SVBELN_O")), poky = str(p.get("FULL_SHPOKY")), poit = str(p.get("FULL_SHPOIT"));
        if (newSvbeln.isEmpty() || !"S".equalsIgnoreCase(str(p.get("MSGTY")))) return;
        // 조각이 여러 개면 원본 행에는 마지막 조각의 비율만 남긴다(생활용품은 QTSHPO 와 QTYORG 의 단위가 다르다).
        BigDecimal last = toQty(p.get("SPLIT_QTY")), org = toQty(p.get("FULL_ORG_QTY"));
        try {
            int n = wmsJdbc.update(
                "UPDATE KNRAWMS.TMS_SHPDI SET SVBELN=?, SPOSNR=?, SSORNU=?, SSORIT=?, " +
                "  QTSHPO=ROUND(QTSHPO*?/?,3), QTYORG=ROUND(COALESCE(QTYORG,0)*?/?,3), LMODAT=?, LMOTIM=?, LMOUSR='WEB' " +
                "WHERE SHPOKY=? AND SHPOIT=? AND SVBELN=? AND TRIM(STDLNR) IS NULL " +
                "  AND NOT EXISTS (SELECT 1 FROM KNRAWMS.TMS_SHPDI n WHERE n.SVBELN=?)",
                newSvbeln, SPLIT_NEW_POSNR, newSvbeln, SPLIT_NEW_POSNR, last, org, last, org,
                LocalDate.now().format(YMDFORMAT), java.time.LocalTime.now().format(HMSFORMAT),
                poky, poit, orgSvbeln, newSvbeln);
            stdoutLog("[납품분할][전량분할" + (n == 1 ? "" : "-경고") + "] " + poky + "/" + poit
                + " SVBELN " + orgSvbeln + "→" + newSvbeln + " (" + n + "건)");
        } catch (Exception ex) {
            stdoutLog("[납품분할][전량분할-오류] " + poky + "/" + poit + " SVBELN " + orgSvbeln
                + "→" + newSvbeln + " → " + ex.getMessage());
        }
    }

    /**
     * [WMS I/F 1회 호출] 모든 SAP 납품분할(shipmentSplit(..., skipWmsIfc=true)) 이 끝난 뒤,
     * 누적된 분할결과(splits)를 원본 납품문서(SVBELN) 단위로 묶어 WMS 공통처리 API(TMS_IFC3012)를
     * <b>SVBELN 그룹당 1회</b>(여러 SVBELN 이면 그룹 수만큼, 매 품목/청크마다가 아님)로 호출한다.
     *
     * <p>[목적] 과거엔 shipmentSplit 가 SVBELN 마다 WMS I/F 를 즉시 호출(예:18회)하여, WMS 가
     * 분할문서를 역방향 I/F 하는 시점이 배차저장/후속 분할과 뒤섞여 데이터 충돌·누락·유실 위험이
     * 있었다. 납품분할을 모두 마친 뒤 한데 모아 호출함으로써 I/F 시점을 '분할 완료 이후'로 고정한다.</p>
     *
     * @param allSplits 각 shipmentSplit(skipWmsIfc=true) 응답의 "splits" 를 모두 이어붙인 목록
     *                  (각 항목에 SVBELN(=SAP 채번 SVBELN_O), SPOSNR, SKUKEY, SPLIT_QTY 등 포함)
     * @return { ok, groups:[{svbeln, ok, ...}], called(호출 횟수) }
     */
    public Map<String, Object> flushWmsIfcSplit(List<Map<String, Object>> allSplits) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (allSplits == null || allSplits.isEmpty()) {
            out.put("ok", true);
            out.put("called", 0);
            out.put("groups", new ArrayList<>());
            stdoutLog("WMS I/F flush — 대상 분할 0건(호출 없음).");
            return out;
        }

        // ★★[요구사항 — WMS I/F 전체 1회 호출] 2026-12-08
        //   WMS(TMS_IFC3012)는 '납품분할이 모두 끝났다'는 신호만 받으면 되는 구조이므로,
        //   납품문서(SVBELN) 단위로 나눠 호출하지 않고 '반복문이 모두 끝난 뒤 BODY 파라미터 없이
        //   단 1회만' 호출한다. (과거엔 SVBELN 그룹당 1회 = 예:18회 호출되어 요구와 불일치했음)
        //   → SVBELN 별 그룹핑/루프 제거. 분할 대상이 1건 이상이면 파라미터 없는 호출 1회로 종료.
        String env = detectEnv();
        int svbelnCnt = 0;   // 참고용: 분할에 관여한 고유 납품문서 수(로그 표기용, 호출수와 무관)
        {
            java.util.HashSet<String> uniq = new java.util.HashSet<>();
            for (Map<String, Object> p : allSplits) {
                if (p == null) continue;
                String grpKey = firstNonEmpty(str(p.get("ORG_SHPOKY")), str(p.get("SVBELN")));
                if (grpKey != null && !grpKey.isBlank()) uniq.add(grpKey.strip());
            }
            svbelnCnt = uniq.size();
        }

        Map<String, Object> wms = callWmsIfc301Once(env);   // ★ BODY 파라미터 없이 1회만 호출
        boolean ok = Boolean.TRUE.equals(wms.get("ok"));

        List<Map<String, Object>> groups = new ArrayList<>();
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("ok", ok);
        g.put("wms", wms);
        groups.add(g);

        out.put("ok", ok);
        out.put("called", 1);           // 항상 1회
        out.put("groups", groups);
        stdoutLog("WMS I/F flush 완료 — 분할 관여 납품문서 " + svbelnCnt + "건(총 분할행 " + allSplits.size()
                + "건)에 대해 TMS_IFC3012 를 '파라미터 없이 1회' 호출, 성공=" + ok);
        return out;
    }

    /**
     * 미연동(테스트) 납품분할 — SAP/WMS RFC 를 호출하지 않고 TMS 자체로 분할 결과를 만든다.
     *
     * <p>목적: SAP·WMS 연동 없이 자동배차/수기배차 및 납품분할 테스트를 자유롭게 수행.</p>
     *
     * <p>연동(shipmentSplit)과의 차이:
     * <ul>
     *   <li>SAP RFC(Z_TMS_DELIVERY_SPLIT) / WMS_IFC301 호출 없음</li>
     *   <li>SAP 채번(SVBELN_O) 대신 TMS 임시 분할문서번호를 자체 생성:
     *       원본SVBELN + "-S" + 2자리순번 (예: 0823932282-S1)</li>
     *   <li>분할행 응답에 IS_SPLIT=1, DESC02='OFFLINE'(미연동) 부여</li>
     * </ul>
     * 반환 형식은 shipmentSplit 과 동일(splits[] 에 SHPOKY/SVBELN/ORG_* 채움)하여
     * 프론트가 동일하게 로컬 갱신할 수 있도록 한다.</p>
     */
    /**
     * ※ 트랜잭션 주의: wmsTransactionManager 는 JpaTransactionManager 라서, 이 메서드에
     *   @Transactional 을 걸면 JPA 커넥션에만 트랜잭션이 잡히고 wmsJdbc(JdbcTemplate)는
     *   DataSource 에서 별도 커넥션을 받아 실행되어 실제 INSERT/UPDATE 가 커밋되지 않는
     *   (성공 응답이지만 DB 무반영) 문제가 발생했다.
     *   → @Transactional 을 제거하고 JdbcTemplate 의 auto-commit(문장 단위 즉시 커밋)에
     *     의존한다. (각 update 는 실행 즉시 커밋됨)
     */
    public Map<String, Object> shipmentSplitOffline(String svbeln, List<Map<String, Object>> splits) {
        if (svbeln == null || svbeln.isBlank()) return err("납품문서(SVBELN) 필수");
        if (splits == null || splits.isEmpty())  return err("splits 필수");

        stdoutLog("[납품분할][미연동] SVBELN=" + svbeln + " 아이템수=" + splits.size()
                + " (SAP/WMS RFC 미호출 — TMS 가 TMS_SHPDI 직접 분할)");

        // ※ SHPOKY(출하문서번호, VARCHAR(10)) 는 원본 값을 그대로 유지한다.
        //   (별도 '-S1' 등 신규 문서번호를 만들지 않는다 — VARCHAR(10) 초과/포맷 문제 방지)
        //   신규 분할 행은 같은 SHPOKY 안에서 SHPOIT 를 (기존 최대 SHPOIT + 10) 으로 채번하여 INSERT 한다.

        List<Map<String, Object>> outParams = new ArrayList<>();
        int insCntTotal  = 0;                     // 실제 INSERT 반영 건수 합
        int updCntTotal  = 0;                     // 실제 UPDATE 반영 건수 합

        for (Map<String, Object> s : splits) {
            // 원본 납품문서 식별: SHPOKY(원본 납품문서번호) + SHPOIT/SPOSNR(원본 품목순번)
            String orgShpoky = firstNonEmpty(str(s.get("SHPOKY")), firstNonEmpty(str(s.get("SVBELN")), svbeln));
            String orgShpoit = firstNonEmpty(str(s.get("SHPOIT")), str(s.get("SPOSNR")));
            BigDecimal splitQty = toQty(s.get("split_qty") != null ? s.get("split_qty") : s.get("SPLIT_QTY"));
            if (splitQty.signum() <= 0) continue;

            // ── 1) 원본 TMS_SHPDI 행 SELECT (SHPOKY + SHPOIT 정확 매칭) ──
            //   [자료형] SHPOKY VARCHAR2(10), SHPOIT VARCHAR2(6) — 공백 패딩 없음.
            //          컬럼은 raw 그대로, 파라미터(strip)와 등가 비교 → 인덱스 사용 가능.
            String orgShpokyT = orgShpoky == null ? null : orgShpoky.strip();
            String orgShpoitT = orgShpoit == null ? null : orgShpoit.strip();
            List<Map<String, Object>> orgRows = wmsJdbc.queryForList(
                "SELECT * FROM KNRAWMS.TMS_SHPDI " +
                " WHERE SHPOKY = ? AND SHPOIT = ?",
                orgShpokyT, orgShpoitT);
            if (orgRows.isEmpty()) {
                // SHPOIT 포맷차(0010 vs 10) 대비 숫자 매칭 재시도 (숫자변환은 함수 불가피)
                orgRows = wmsJdbc.queryForList(
                    "SELECT * FROM KNRAWMS.TMS_SHPDI " +
                    " WHERE SHPOKY = ? " +
                    "   AND REGEXP_LIKE(SHPOIT,'^[0-9]+$') AND REGEXP_LIKE(?,'^[0-9]+$') " +
                    "   AND TO_NUMBER(SHPOIT) = TO_NUMBER(?)",
                    orgShpokyT, orgShpoitT, orgShpoitT);
            }
            if (orgRows.isEmpty()) {
                stdoutLog("[납품분할][미연동] 원본 TMS_SHPDI 없음 → skip (SHPOKY=" + orgShpoky
                        + ", SHPOIT=" + orgShpoit + ")");
                continue;
            }
            Map<String, Object> org = orgRows.get(0);
            BigDecimal orgQty = toQty(org.get("QTSHPO"));
            // 원본 실제 SHPOKY/SHPOIT (패딩 포함 원본값) — 이후 UPDATE/INSERT 의 정확 매칭에 사용
            String realShpoky = str(org.get("SHPOKY"));
            String realShpoit = str(org.get("SHPOIT"));
            if (splitQty.compareTo(orgQty) >= 0) {
                stdoutLog("[납품분할][미연동] 분할수량(" + splitQty + ") >= 원수량(" + orgQty + ") → skip");
                continue;
            }

            // 신규 SHPOIT 채번: 같은 SHPOKY(원본 출하문서) 내 기존 SHPOIT 최대값 + 10
            //   원본 SHPOIT 자릿수(패딩)를 그대로 유지한다. (예: 000010 → 000020)
            long maxItem;
            try {
                Long mx = wmsJdbc.queryForObject(
                    "SELECT NVL(MAX(TO_NUMBER(SHPOIT)),0) FROM KNRAWMS.TMS_SHPDI " +
                    " WHERE SHPOKY=? AND REGEXP_LIKE(SHPOIT,'^[0-9]+$')",
                    Long.class, realShpoky == null ? null : realShpoky.strip());
                maxItem = (mx == null ? 0L : mx);
            } catch (Exception e) {
                maxItem = toLongOr0(realShpoit);
                stdoutLog("[납품분할][미연동] SHPOIT MAX 조회 실패(원본기준 대체): " + e.getMessage());
            }
            long newItemNo   = maxItem + 10;
            int  itemWidth   = realShpoit.trim().length() > 0 ? realShpoit.trim().length() : 6;
            String newShpoit = String.format("%0" + itemWidth + "d", newItemNo);

            // ── 2) 신규 분할 행 INSERT (원본 행 복제 + SHPOKY 유지 / SHPOIT +10 / 분할수량 / 마커) ──
            //   ★[원본 데이터 유지] 신규 분할행이 원본 쪼개기 데이터를 유지하도록 원본 컬럼을
            //     그대로 복제한다(과거엔 일부만 복제 → QTYORG/단위·중량·SAP참조 유실).
            //     · 수량 QTSHPO, QTYORG : 분할수량으로 신규행 등록(원본은 아래서 차감).
            //       HL(SKUG05='20') 납품수량 원천이 QTYORG 이므로 QTSHPO 와 동일 분할.
            //     · 나머지 속성/단위/중량/SAP참조(QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01,
            //       GRSWGT, NETWGT, WGTUNT, LOTA06, LOTA17, AWMSNO, SEBELN, SEBELP, SSORNU,
            //       SSORIT, SAPSTS)은 원본 SELECT 복제. SHPOKY, SVBELN 은 원본 유지.
            String insSql =
                "INSERT INTO KNRAWMS.TMS_SHPDI " +
                " (SHPOKY, SHPOIT, SKUKEY, DESC01, DESC02, SKUG05, MEASKY, UOMKEY, " +
                "  QTSHPO, QTYORG, QTALOC, QTJCMP, QTSHPD, STATIT, STDLNR, SVBELN, " +
                "  QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01, GRSWGT, NETWGT, WGTUNT, " +
                "  LOTA01, LOTA02, LOTA03, LOTA06, LOTA17, TLOTA01, TLOTA02, ALSTKY, " +
                "  AWMSNO, SEBELN, SEBELP, SSORNU, SSORIT, SAPSTS, " +
                "  CREDAT, CRETIM, CREUSR, LMODAT, LMOTIM, LMOUSR) " +
                "SELECT SHPOKY, ?, SKUKEY, DESC01, 'OFFLINE', SKUG05, MEASKY, UOMKEY, " +
                "       ?, ?, 0, 0, 0, STATIT, ' ', SVBELN, " +
                "       QTPUOM, DUOMKY, QTDUOM, ASKU04, SKUG01, GRSWGT, NETWGT, WGTUNT, " +
                "       LOTA01, LOTA02, LOTA03, LOTA06, LOTA17, TLOTA01, TLOTA02, ALSTKY, " +
                "       AWMSNO, SEBELN, SEBELP, SSORNU, SSORIT, SAPSTS, " +
                "       TO_CHAR(SYSDATE,'YYYYMMDD'), TO_CHAR(SYSDATE,'HH24MISS'), 'WEB', " +
                "       TO_CHAR(SYSDATE,'YYYYMMDD'), TO_CHAR(SYSDATE,'HH24MISS'), 'WEB' " +
                "  FROM KNRAWMS.TMS_SHPDI " +
                " WHERE SHPOKY=? AND SHPOIT=?";
            stdoutLog("[납품분할][미연동][SQL-INSERT] " + insSql
                    + " || params=[" + newShpoit + ", " + splitQty + ", " + splitQty + ", "
                    + realShpoky + ", " + realShpoit + "]");
            int insCnt = wmsJdbc.update(insSql,
                newShpoit, splitQty, splitQty, realShpoky, realShpoit);
            insCntTotal += insCnt;

            // ── 3) 원본 행 수량 차감 UPDATE (QTSHPO, QTYORG 동시 차감 — 분할 전·후 합 보존) ──
            //   QTYORG 는 음수 방지를 위해 GREATEST(QTYORG - split, 0) 로 하한 0 처리.
            String updSql =
                "UPDATE KNRAWMS.TMS_SHPDI " +
                "   SET QTSHPO = QTSHPO - ?, " +
                "       QTYORG = GREATEST(COALESCE(QTYORG,0) - ?, 0), " +
                "       LMODAT = TO_CHAR(SYSDATE,'YYYYMMDD'), LMOUSR = 'WEB' " +
                " WHERE SHPOKY=? AND SHPOIT=?";
            stdoutLog("[납품분할][미연동][SQL-UPDATE] " + updSql
                    + " || params=[" + splitQty + ", " + splitQty + ", " + realShpoky + ", " + realShpoit + "]");
            int updCnt = wmsJdbc.update(updSql, splitQty, splitQty, realShpoky, realShpoit);
            updCntTotal += updCnt;

            stdoutLog("[납품분할][미연동][결과] 원본(" + realShpoky + "/" + realShpoit + ", " + orgQty
                    + ") → 신규(" + realShpoky + "/" + newShpoit + ", " + splitQty
                    + ") | INSERT=" + insCnt + "건, UPDATE=" + updCnt + "건, 원본잔량=" + orgQty.subtract(splitQty));

            Map<String, Object> p = new LinkedHashMap<>();
            p.put("SVBELN",      realShpoky);      // 출하문서번호(원본 유지)
            p.put("SHPOKY",      realShpoky);      // SHPOKY 유지
            p.put("SHPOIT",      newShpoit);       // 신규 채번 순번(원본 최대 SHPOIT + 10)
            p.put("SPOSNR",      orgShpoit);
            p.put("SKUKEY",      str(org.get("SKUKEY")));
            p.put("SPLIT_QTY",   splitQty);
            p.put("QTSHPO",      splitQty);
            p.put("ORG_SHPOKY",  realShpoky);      // 원본 납품문서번호
            p.put("ORG_SHPOIT",  realShpoit);
            p.put("SVBELN_O",    realShpoky);      // 프론트/updateTmsSplitDocNo 호환(문서번호 불변)
            p.put("MSGTY",       "S");
            p.put("IS_SPLIT",    1);
            p.put("DESC02",      "OFFLINE");       // 미연동 구분
            // ★[증상1 근본수정 — 미연동 경로도 조각 고유키 전달] 미연동 분할은 여기서 자체
            //   채번한 newShpoit(원본 MAX+10)로 신규 TMS_SHPDI 행을 만들므로, 그 고유키를
            //   NEW_SHPOKY/NEW_SHPOIT 로 실어 updateTmsSplitDocNo 가 '정확' 경로(조각 1:1)로
            //   매칭하게 한다(연동 경로와 동일 동작 — 폴백 뭉개짐 방지).
            p.put("NEW_SHPOKY",  realShpoky);      // 미연동은 SHPOKY 유지(신규 문서번호 안 만듦)
            p.put("NEW_SHPOIT",  newShpoit);       // 자체 채번한 조각 고유 SHPOIT
            outParams.add(p);
        }

        stdoutLog("[납품분할][미연동][합계] INSERT=" + insCntTotal + "건, UPDATE=" + updCntTotal + "건");

        if (outParams.isEmpty())
            return err("미연동 분할 대상이 없습니다(원본 미존재/수량 초과).");
        // 실제 반영 0건이면 성공 오인 방지 — 명확히 실패 반환
        if (insCntTotal == 0)
            return err("미연동 분할 INSERT 0건 — TMS_SHPDI 원본행 매칭 실패(SHPOKY/SHPOIT 확인).");

        // TMS_PS_DISPATCH_D 에 이미 저장된 분할행이 있으면 신규번호로 갱신(저장 전이면 0건).
        int updated = updateTmsSplitDocNo(svbeln, outParams);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("offline", true);
        r.put("rfc_msg", "미연동(테스트) 분할 — TMS_SHPDI 직접 분할 완료");
        r.put("shpdi_inserted", insCntTotal);   // 실제 INSERT 건수(검증용)
        r.put("shpdi_updated",  updCntTotal);   // 실제 원본 UPDATE 건수(검증용)
        r.put("tms_updated", updated);
        r.put("splits", outParams);
        return r;
    }

    /**
     * [B안 근본 해결] 선적생성 시, 특정 가선적번호(stdlnr)가 다른 가선적과 공유하는
     * 납품문서(orgSvbeln)를 <b>그 가선적이 보유한 품목·수량만큼 떼어내어</b>
     * SAP 납품분할(Z_TMS_DELIVERY_SPLIT)로 <b>새 납품문서(SVBELN_O)로 분리</b>한다.
     *
     * <p>배경: 원지 롤 분할(splitTmsShpdiRow)은 분할 신규행의 SVBELN 을 원본 그대로
     * 복제하므로, 여러 가선적이 동일 SVBELN 을 공유한다. SAP 는 납품문서당 선적 1개만
     * 허용하므로 2번째 가선적부터 선적생성이 거부된다. 이를 해결하기 위해, 선적생성
     * 직전에 공유 납품문서를 가선적 단위로 분리하여 각 가선적이 고유 SVBELN 을 갖게 한다.</p>
     *
     * <p>처리:
     * <ol>
     *   <li>TMS_SHPDI 에서 (STDLNR=stdlnr AND SVBELN=orgSvbeln) 품목 목록 조회
     *       → RFC 입력 [{SVBELN, SPOSNR(=SHPOIT), SKUKEY, SPLIT_QTY(=QTSHPO)}]</li>
     *   <li>Z_TMS_DELIVERY_SPLIT 호출 → 각 품목에 SVBELN_O(신규 채번) 수신</li>
     *   <li>성공(MSGTY='S') 시 해당 가선적의 TMS_SHPDI 행 SVBELN 을 SVBELN_O 로 갱신</li>
     * </ol>
     * ※ 운영 SAP 연동 전용. mock 환경에서는 callSapRfcDeliverySplit 이 가짜 SVBELN_O 를
     *   채번하여 흐름만 검증한다(실제 분리 아님).</p>
     *
     * @return { ok, newSvbeln(대표 신규문서), splitRows, msg }
     */
    private Map<String, Object> splitSharedSvbelnForStdlnr(String stdlnr, String orgSvbeln) {
        Map<String, Object> ret = new LinkedHashMap<>();
        // 1) 이 가선적이 보유한, 해당 원본 SVBELN 의 품목 목록 조회
        //  ★[방안 A] SPOSNR(원본 품목순번)을 함께 조회한다. 원지 롤 분할로 생성된 신규
        //    분할행은 SHPOIT 이 MAX+10 으로 새로 채번(예:000110)되지만, SPOSNR 컬럼에는
        //    splitTmsShpdiRow 가 '원본 품목순번'을 보존해 둔다. SAP 납품분할은 원본
        //    품목순번 기준으로만 분할 가능하므로, SAP 입력에는 SHPOIT 대신 SPOSNR 을 쓴다.
        //    (SPOSNR 이 비어있는 구데이터/비분할행은 SHPOIT 로 폴백 → 기존 동작 유지)
        List<Map<String, Object>> items;
        try {
            items = wmsJdbc.queryForList(
                "SELECT SI.SHPOIT, TRIM(COALESCE(SI.SPOSNR,'')) AS SPOSNR, " +
                "       SI.SKUKEY, SI.QTSHPO FROM KNRAWMS.TMS_SHPDI SI " +
                "WHERE SI.STDLNR=? AND SI.SVBELN=? ORDER BY SI.SHPOIT",
                stdlnr, orgSvbeln);
        } catch (Exception ex) {
            ret.put("ok", false);
            ret.put("msg", "분할대상 품목 조회 실패: " + ex.getMessage());
            return ret;
        }
        if (items.isEmpty()) {
            ret.put("ok", false);
            ret.put("msg", "분할대상 품목 없음(STDLNR=" + stdlnr + ", SVBELN=" + orgSvbeln + ")");
            return ret;
        }

        // 2) RFC 입력 파라미터 구성 [{SVBELN, SPOSNR, SKUKEY, SPLIT_QTY}]
        //  ★[방안 A] SAP 로 보내는 품목순번(SPOSNR)은 '원본 품목순번'이어야 한다.
        //    - SPOSNR_SAP(=it.SPOSNR) : SAP 분할 입력용 원본 품목순번. 신규 분할행이면
        //      splitTmsShpdiRow 가 원본 SHPOIT 를 SPOSNR 에 보존해 둔 값. 비분할/구데이터는
        //      SPOSNR 이 비어 SHPOIT 로 폴백한다.
        //    - SHPOIT_TMS(=it.SHPOIT) : TMS_SHPDI 내부 고유키. 분할 성공 후 SVBELN 갱신 WHERE
        //      매칭에 사용(신규 분할행은 SHPOIT 이 유일하므로 정확 매칭).
        List<Map<String, Object>> rfcParams = new ArrayList<>();
        for (Map<String, Object> it : items) {
            String shpoitTms = str(it.get("SHPOIT"));
            String sposnrSap = str(it.get("SPOSNR"));
            if (sposnrSap.isBlank()) sposnrSap = shpoitTms;   // 폴백: 원본순번 미보존 데이터
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("SVBELN",     orgSvbeln);
            p.put("SPOSNR",     sposnrSap);        // SAP 입력: 원본 품목순번
            p.put("SHPOIT_TMS", shpoitTms);        // TMS 갱신 매칭용 내부 고유키
            p.put("SKUKEY",     str(it.get("SKUKEY")));
            p.put("SPLIT_QTY",  toQty(it.get("QTSHPO")));
            rfcParams.add(p);
        }
        stdoutLog("[shipment-create][자동납품분할][REQ] stdlnr=" + stdlnr
                + " orgSVBELN=" + orgSvbeln + " 품목수=" + rfcParams.size());

        // 3) SAP 납품분할 RFC 호출 (Z_TMS_DELIVERY_SPLIT)
        Map<String, Object> rfc = callSapRfcDeliverySplit(rfcParams);
        boolean rfcOk = Boolean.TRUE.equals(rfc.get("ok"));
        // ★[부분성공 정합성] SAP 는 '품목별'로 성공(S)/실패(E)를 섞어 응답할 수 있다.
        //   (예: 같은 SVBELN 의 일부 품목만 이미 선적이 걸려 'E:수량변경 실패', 나머지는
        //    'S:신규문서 생성'). 과거엔 allOk=false 면 여기서 즉시 return 하여, 이미 SAP 에
        //   생성된 신규 납품문서(성공 품목)를 TMS 에 반영하지 않아 SAP↔TMS 불일치가 남았다.
        //   → 전체 실패(성공 품목 0건)일 때만 중단하고, 1건이라도 성공(S + SVBELN_O)이 있으면
        //     아래 4)로 내려가 '성공 품목만' TMS 에 반영한다. 실패 품목은 msg 로 남겨 재시도.
        long sapSuccessCnt = rfcParams.stream()
            .filter(p -> "S".equalsIgnoreCase(str(p.get("MSGTY"))) && !str(p.get("SVBELN_O")).isBlank())
            .count();
        if (!rfcOk && sapSuccessCnt == 0) {
            ret.put("ok", false);
            ret.put("msg", "SAP 납품분할 실패: " + str(rfc.get("msg")));
            ret.put("mock", rfc.get("mock"));
            return ret;
        }

        // 4) 채번된 SVBELN_O 로 해당 가선적의 TMS_SHPDI 행 SVBELN 갱신
        //    ★[방안 A] 갱신 매칭 키는 'SPOSNR(원본순번)' 이 아니라 'SHPOIT_TMS(내부 고유키)' 다.
        //      신규 분할행은 SHPOIT 이 유일(MAX+10 채번)하므로 SHPOIT 으로 정확히 1행만 매칭된다.
        //      (SPOSNR 로 매칭하면 원본행과 분할행이 같은 SPOSNR 을 공유해 오매칭될 수 있다)
        int updated = 0;
        String repSvbelnO = "";
        List<Map<String, Object>> splitRows = new ArrayList<>();
        String today = LocalDate.now().format(YMDFORMAT);
        for (Map<String, Object> p : rfcParams) {
            String svbelnO = str(p.get("SVBELN_O"));
            String posnr   = str(p.get("SPOSNR"));         // SAP 원본 품목순번(로그/응답용)
            String shpoit  = str(p.get("SHPOIT_TMS"));     // TMS 내부 고유키(갱신 매칭용)
            if (shpoit.isBlank()) shpoit = posnr;          // 폴백(구데이터)
            if (svbelnO.isBlank() || !"S".equalsIgnoreCase(str(p.get("MSGTY")))) continue;
            if (repSvbelnO.isEmpty()) repSvbelnO = svbelnO;
            try {
                int n = wmsJdbc.update(
                    // 신규 문서의 품목번호도 맞춰야 WMS 가 같은 문서를 다시 INSERT 하지 않는다.
                    "UPDATE KNRAWMS.TMS_SHPDI SET SVBELN=?, SPOSNR=?, LMODAT=?, LMOUSR='WEB' " +
                    "WHERE STDLNR=? AND SVBELN=? AND SHPOIT=?",
                    svbelnO, SPLIT_NEW_POSNR, today, stdlnr, orgSvbeln, shpoit);
                updated += n;
                stdoutLog("[shipment-create][자동납품분할][TMS갱신] stdlnr=" + stdlnr
                        + " SHPOIT(TMS)=" + shpoit + " SPOSNR(SAP)=" + posnr
                        + " SVBELN " + orgSvbeln + " → " + svbelnO + " (" + n + "건)");
            } catch (Exception ex) {
                stdoutLog("[shipment-create][자동납품분할][TMS갱신-오류] stdlnr=" + stdlnr
                        + " SHPOIT(TMS)=" + shpoit + " → " + ex.getMessage());
            }
            Map<String, Object> sr = new LinkedHashMap<>();
            sr.put("sposnr", posnr);
            sr.put("shpoit", shpoit);
            sr.put("org_svbeln", orgSvbeln);
            sr.put("new_svbeln", svbelnO);
            splitRows.add(sr);
        }

        // ★[부분성공 판정] SAP 가 일부 품목만 성공(S)한 경우(sapSuccessCnt>0 && !rfcOk)는
        //   '성공 품목은 TMS 에 반영(updated)' 하되, 전체로는 '분할 미완료' 이므로 ok=false 로
        //   돌려 선적생성은 중단시킨다(남은 실패 품목이 있는 가선적은 선적할 수 없음).
        //   - 완전 성공(rfcOk=true) + updated>0  → ok=true (분할 완료)
        //   - 부분 성공(rfcOk=false, sapSuccessCnt>0) → ok=false (성공분만 반영, 실패분 재시도 필요)
        //   - 완전 실패는 위 3) 에서 이미 return 됨
        boolean partial = !rfcOk && sapSuccessCnt > 0;
        boolean finalOk = rfcOk && updated > 0;
        ret.put("ok", finalOk);
        ret.put("partial", partial);
        ret.put("newSvbeln", repSvbelnO);
        ret.put("splitRows", splitRows);
        ret.put("updated", updated);
        ret.put("mock", rfc.get("mock"));
        if (finalOk) {
            ret.put("msg", "납품분할 완료: " + orgSvbeln + " → " + repSvbelnO + " (" + updated + "행 갱신)");
        } else if (partial) {
            // 성공 품목은 반영됐으나 일부 품목 실패 → 원 SAP 메시지를 그대로 전달(재시도 판단 근거)
            ret.put("msg", "SAP 납품분할 부분성공(성공 " + updated + "행 TMS 반영, 일부 품목 실패): "
                    + str(rfc.get("msg")));
        } else {
            ret.put("msg", "납품분할 응답은 성공했으나 TMS_SHPDI 갱신 0건(SVBELN_O 미채번 또는 매칭 실패)");
        }
        return ret;
    }

    /**
     * TMS 임의 분할 납품문서번호를 SAP 채번번호(SVBELN_O)로 갱신.
     *
     * <p>TMS_PS_DISPATCH_D 에 이미 저장된 분할행이 존재하는 경우,
     * (ORG_SHPOKY = 원본 SVBELN, SHPOIT = SPOSNR) 로 매칭하여 SHPOKY 를 SVBELN_O 로 갱신한다.
     * 배차저장(saveDispatch) 이전이면 매칭행이 없어 0건 갱신되며 정상 흐름이다.</p>
     *
     * @return 갱신된 행 수 합계
     */
    private int updateTmsSplitDocNo(String orgSvbeln, List<Map<String, Object>> rfcParams) {
        int total = 0;
        for (Map<String, Object> p : rfcParams) {
            String svbelnO    = str(p.get("SVBELN_O"));
            String posnr      = str(p.get("SPOSNR"));         // 원본 품목순번(SPOSNR)
            String dispatchNo = str(p.get("DISPATCH_NO"));    // 이 조각의 가선적번호(STDLNR)
            if (svbelnO.isBlank()) continue;               // 채번 실패행 skip
            if (!"S".equalsIgnoreCase(str(p.get("MSGTY")))) continue;
            try {
                // ═══════════════════════════════════════════════════════════════════
                // [배경 / PR#685 롤백 사유 — 배차 소실(58→44) 근본수정]
                //   PR#685 는 SAP 납품분할 후 "신규 I/F행에 STDLNR 부여(대체) + 기존 배차행을
                //   STATIT='FCN' 으로 비노출" 하도록 했으나, 운영 로그(stdout_14) 분석 결과:
                //     · (대체) 신규행 STDLNR 부여 = 0건 (79회 전부 '대상 0건')
                //         → WMS 가 SAP 신규문서(SVBELN_O)를 TMS_SHPDI 에 역방향 I/F 하는 시점이
                //           이 메서드 실행보다 '늦어서' 신규행이 아직 DB 에 없음(타이밍 불일치).
                //     · (비노출) 기존 배차행 FCN 전환 = 94건 실행
                //         → '대체'는 하나도 안 됐는데 '숨기기'만 실행되어, 정상 배차된 차량
                //           15대(예: 260806456T 등)가 통째로 목록에서 사라짐(배차확정 58→선적목록 44).
                //   ⇒ FCN 비노출과 신규행 STDLNR 부여는 '대체 신규행이 실제로 존재함'이 전제인데
                //     WMS I/F 타이밍상 전제가 성립하지 않아 '멀쩡한 배차를 지우는' 역효과만 냈다.
                //   ⇒ 두 UPDATE(신규행 부여 mNew / 기존행 비노출 mHide)를 '제거(롤백)'한다.
                //     신규 분할문서의 가선적 승계/기존행 정리는 WMS I/F 완료 시점을 보장할 수 있는
                //     별도 설계(예: WMS 역방향 I/F 후처리/배치, 또는 flush 이후 지연 재처리)로
                //     분리해야 안전하다. 여기서는 '배차 소실을 멈추는 것'이 최우선이다.
                //
                //   유지: (b) TMS_PS_DISPATCH_D 의 분할 상세행 SVBELN 을 신규번호(SVBELN_O)로 갱신.
                //   추가: 같은 조각의 TMS_SHPDI 행 SVBELN 도 신규번호로 갱신(renumberSplitRow).
                //         STDLNR(배차상태)/STATIT(노출여부)은 계속 건드리지 않는다.
                // ═══════════════════════════════════════════════════════════════════

                // ── 1) [진단] 처리 대상 현황 로그 ──────────────────────────────────
                stdoutLog("[배차진단-SVBELN매핑] ORG_SVBELN=" + orgSvbeln + ", SPOSNR=" + posnr
                        + ", SVBELN_O=" + svbelnO + ", DISPATCH_NO(STDLNR)=" + (dispatchNo.isBlank() ? "(없음)" : dispatchNo));

                // ── 2) (b) TMS_PS_DISPATCH_D : 분할 상세행 납품문서번호를 신규 SVBELN_O 로 갱신 ──
                //   ※ dispatchNo(가선적번호)가 있으면 그 배차로 한정(정확), 없으면 과거 호환 매칭.
                //   ※ TMS_SHPDI(STDLNR/STATIT)는 절대 건드리지 않는다 → 배차상태/노출 유지(소실 방지).
                // ★[분할 1:1 매칭 — ORA-00001(UK_PS_DISPATCH_D) 근본수정] 조각 고유 SHPOIT 사용.
                //   한 배차에 같은 원본(ORG_SHPOIT=SPOSNR, 예:000010)이 N조각으로 분할되면,
                //   ORG_SHPOIT 로만 WHERE 하면 '같은 원본의 모든 조각행'이 한꺼번에 매칭되어
                //   첫 SVBELN_O 로 여러 행을 덮어써 UK(DISPATCH_NO,SHPOKY,SHPOIT) 위반 → 분할 차량 소실.
                //   saveDispatch 의 splitTmsShpdiRow 가 조각마다 채번한 '고유 SHPOIT'(NEW_SHPOIT)로
                //   WHERE 하면 '조각 1건 = 1행' 으로 정확 매칭되어 충돌이 사라진다.
                String newShpoit = str(p.get("NEW_SHPOIT"));   // 조각 고유 SHPOIT (없으면 구경로 폴백)
                String newShpoky = str(p.get("NEW_SHPOKY"));   // 조각 고유 SHPOKY(= 원본 출하문서번호)
                int nPd;
                if (!dispatchNo.isBlank() && !newShpoit.isBlank() && !newShpoky.isBlank()) {
                    // [정확 경로 v3] 조각 고유 (SHPOKY + SHPOIT) 로 단 1행만 갱신.
                    //   ★[ORA-00001 근본수정 + (가)안 v2 회귀 수정] UK_PS_DISPATCH_D 는
                    //     (DISPATCH_NO, SHPOKY, SHPOIT) 다. SHPOIT 는 '원본 출하문서(SHPOKY)별
                    //     MAX+10' 으로 채번되므로, 한 배차 안에서 '서로 다른 출하문서(SHPOKY)의
                    //     조각'끼리 SHPOIT 가 겹칠 수 있다(운영 확인). 그래서 SHPOIT 만 매칭하면
                    //     다른 출하문서의 같은 SHPOIT 행까지 후보가 되어 UK 충돌(ORA-00001)이 났다.
                    //   · v2(직전 PR#732)에서 'ORG_SHPOKY=orgSvbeln' 을 넣었으나, 테이블의
                    //     ORG_SHPOKY 는 '출하문서번호'(예:2004742668)인데 orgSvbeln 은
                    //     '납품문서번호 SVBELN'(예:0824060066)이라 서로 달라 '전건 0건 매칭'(소실
                    //     위험 104건)이 됐다. ⇒ 비교 컬럼을 바로잡는다.
                    //   · 올바른 1행 식별 = UK 구성과 동일하게 (DISPATCH_NO, SHPOKY, SHPOIT).
                    //     분할행의 SHPOKY 는 splitTmsShpdiRow 가 넣은 'NEW_SHPOKY'(원본 출하문서
                    //     번호)이고 아직 SVBELN_O 로 안 바뀐 상태다. 따라서 SHPOKY=NEW_SHPOKY AND
                    //     SHPOIT=NEW_SHPOIT 로 '이 배차의, 이 출하문서의, 이 고유 SHPOIT' 단 1행만
                    //     정확히 특정 → UK 충돌/오매칭 동시 해소.
                    //   · SHPOKY 는 NUMBER 일 수 있어 TO_CHAR 로 비교(ORA-00932 방지).
                    // ★[컬럼 오매핑 근본수정] SHPOKY(출하문서번호 컬럼)에는 SVBELN(납품문서번호)을
                    //   넣지 않는다. SAP 채번 납품문서번호(svbelnO)는 SVBELN 컬럼에만 반영하고,
                    //   SHPOKY 는 원본 출하문서번호(NEW_SHPOKY) 그대로 유지한다.
                    //   (과거: SET SHPOKY=svbelnO 로 출하문서번호 자리에 0824... 가 저장되는 버그)
                    //   재갱신 방지 조건도 SHPOKY→SVBELN 기준으로 교정(멱등성 유지).
                    nPd = tmsJdbc.update(
                        "UPDATE KNRAWMS.TMS_PS_DISPATCH_D " +
                        // 품목 전량을 떼어낸 행은 IS_SPLIT=0 으로 저장되므로 고유키로 찾고 분할행으로 표시한다.
                        "   SET SVBELN=?, IS_SPLIT=1 " +                // ★SVBELN 컬럼에만 납품문서번호 반영
                        " WHERE DISPATCH_NO=? " +
                        "   AND SHPOIT=? " +                            // ★조각 고유 SHPOIT
                        "   AND TRIM(COALESCE(TO_CHAR(SHPOKY),''))=? " +     // ★조각 고유 SHPOKY(=원본 출하문서번호)로 1행 특정
                        "   AND (SVBELN IS NULL OR SVBELN=?) " +         // 아직 원본 SVBELN(또는 공백)인 분할행만
                        "   AND (SVBELN IS NULL OR SVBELN <> ?)",       // 이미 신규 SVBELN 이면 재갱신 방지
                        svbelnO, dispatchNo, newShpoit, newShpoky, orgSvbeln, svbelnO);
                } else if (!dispatchNo.isBlank() && !newShpoit.isBlank()) {
                    // [정확 경로 폴백] NEW_SHPOKY 가 없을 때(구 프론트) — SHPOIT 고유키만으로 매칭.
                    //   과거 동작(PR#731 직후)과 동일. NEW_SHPOKY 가 오면 위 v3 경로가 우선.
                    // ★[컬럼 오매핑 근본수정] SHPOKY 유지, SVBELN 컬럼에만 납품문서번호 반영.
                    nPd = tmsJdbc.update(
                        "UPDATE KNRAWMS.TMS_PS_DISPATCH_D " +
                        "   SET SVBELN=? " +
                        " WHERE DISPATCH_NO=? AND IS_SPLIT=1 " +
                        "   AND SHPOIT=? " +
                        "   AND (SVBELN IS NULL OR SVBELN=?) " +
                        "   AND (SVBELN IS NULL OR SVBELN <> ?)",
                        svbelnO, dispatchNo, newShpoit, orgSvbeln, svbelnO);
                } else if (!dispatchNo.isBlank()) {
                    // [폴백] NEW_SHPOIT 미전달(구 프론트/직접 호출) — 기존 ORG_SHPOIT 매칭 유지(하위호환).
                    //   과거 1:1 분할 케이스에서는 충돌이 없으므로 기존 동작을 보존한다.
                    // ★[컬럼 오매핑 근본수정] SHPOKY 유지, SVBELN 컬럼에만 납품문서번호 반영.
                    nPd = tmsJdbc.update(
                        "UPDATE KNRAWMS.TMS_PS_DISPATCH_D " +
                        "   SET SVBELN=? " +
                        " WHERE DISPATCH_NO=? AND IS_SPLIT=1 " +
                        "   AND ORG_SHPOIT=? " +
                        "   AND (SVBELN IS NULL OR SVBELN=?) " +
                        "   AND (SVBELN IS NULL OR SVBELN <> ?)",
                        svbelnO, dispatchNo, posnr, orgSvbeln, svbelnO);
                } else {
                    // 가선적번호 미전달(구 프론트/직접 호출): 원본문서+원본순번 기준으로만 갱신
                    // ★[컬럼 오매핑 근본수정] SHPOKY 유지, SVBELN 컬럼에만 납품문서번호 반영.
                    nPd = tmsJdbc.update(
                        "UPDATE KNRAWMS.TMS_PS_DISPATCH_D " +
                        "   SET SVBELN=? " +
                        " WHERE ORG_SHPOKY=? AND IS_SPLIT=1 " +
                        "   AND ORG_SHPOIT=? " +
                        "   AND (SVBELN IS NULL OR SVBELN=?) " +
                        "   AND (SVBELN IS NULL OR SVBELN <> ?)",
                        svbelnO, orgSvbeln, posnr, orgSvbeln, svbelnO);
                }
                total += nPd;
                // ── [분할 갱신 진단 — 59↔57 소실 재발 추적용] ─────────────────────────────
                //   어떤 경로(정확/폴백/구경로)로 몇 행을 갱신했는지, 조각 고유키(NEW_SHPOIT)가
                //   전달됐는지 '매 건' 요약 로그를 남긴다. nPd=0(매칭 실패)이면 분할행이 신규번호로
                //   갱신되지 못해 조회에서 차량 소실로 이어질 수 있으므로 '경고'로 구분해 기록한다.
                //   (운영 재배포 후 이 로그로 PR#720 수정이 UK 충돌/소실을 실제로 없앴는지 검증)
                String _updPath = (!dispatchNo.isBlank() && !str(p.get("NEW_SHPOIT")).isBlank())
                                  ? "정확(DISPATCH_NO+SHPOIT고유)"
                                  : (!dispatchNo.isBlank() ? "폴백(DISPATCH_NO+ORG_SHPOIT)" : "구경로(ORG_SHPOKY+ORG_SHPOIT)");
                if (nPd > 0) {
                    stdoutLog("[납품분할][TMS갱신][PS_DISPATCH_D] DISPATCH_NO=" + (dispatchNo.isBlank() ? "(없음)" : dispatchNo)
                            + ", ORG_SHPOIT=" + posnr + ", NEW_SHPOIT=" + (str(p.get("NEW_SHPOIT")).isBlank() ? "(없음)" : str(p.get("NEW_SHPOIT")))
                            + " SVBELN " + orgSvbeln + "→" + svbelnO + " (" + nPd + "건, 경로=" + _updPath + ")"
                            + " ※STDLNR/STATIT 미변경");
                } else {
                    // nPd=0 : 매칭 실패 — 분할행이 신규 SVBELN_O 로 갱신되지 못함(소실 위험). 원인 추적용 경고.
                    stdoutLog("[납품분할][TMS갱신-경고] 갱신 0건 — 분할행 매칭 실패(소실 위험) "
                            + "DISPATCH_NO=" + (dispatchNo.isBlank() ? "(없음)" : dispatchNo)
                            + ", ORG_SVBELN=" + orgSvbeln + ", ORG_SHPOIT=" + posnr
                            + ", NEW_SHPOIT=" + (str(p.get("NEW_SHPOIT")).isBlank() ? "(없음)" : str(p.get("NEW_SHPOIT")))
                            + ", SVBELN_O=" + svbelnO + ", 경로=" + _updPath
                            + " — 해당 조각이 이미 갱신됐거나(재호출) 저장 전이면 정상, 그 외엔 분할행 키 불일치 점검 필요.");
                }

                if (!dispatchNo.isBlank() && !newShpoit.isBlank() && !newShpoky.isBlank()) {
                    renumberSplitRow(newShpoky, newShpoit, dispatchNo, orgSvbeln, svbelnO);
                }

                // ── 3) [PR-1 매핑 저장] 분할 요청↔SAP 응답 매핑을 TMS_PS_DISPATCH_SPLIT 에 영속 기록 ──
                //   [목적] WMS 가 SAP 신규 분할문서(SVBELN_O)를 TMS_SHPDI 에 '비동기'로 INSERT 하므로
                //     (사용자 확인), 이 메서드 실행 시점엔 신규행이 아직 DB 에 없다. 따라서 여기서
                //     STDLNR 을 직접 부여할 수 없다(과거 PR#685 가 이걸 시도해 '대상 0건'으로 실패+
                //     FCN 비노출 부작용으로 배차 소실). → 대신 '매핑만' 저장해 두고, 나중에 WMS 가
                //     신규행을 넣은 뒤 searchDocs(납품문서목록 조회) 시점에 이 매핑으로 STDLNR 을
                //     '지연 승계'한다.
                //   [키 설계 — 사용자 확정] WMS 가 채번하는 SHPOKY/SHPOIT 는 값이 바뀌므로 매칭키로
                //     못 쓴다. SAP 가 채번한 NEW_SVBELN(=SVBELN_O) + NEW_SPOSNR(=원본 SPOSNR) 을
                //     매칭키로 저장한다(WMS 신규행의 SVBELN/SPOSNR 과 일치).
                //   [PR-1 범위] 저장(INSERT)만 한다. 지연 승계 UPDATE 는 PR-2 에서(먼저 진단로그로 검증).
                //   ※ dispatchNo(가선적번호)가 없으면 승계할 가선적을 알 수 없어 매핑 저장도 skip.
                if (!dispatchNo.isBlank()) {
                    try {
                        String skukey   = str(p.get("SKUKEY"));
                        BigDecimal splitQty = toQty(p.get("SPLIT_QTY"));
                        String splitKey = dispatchNo + "|" + svbelnO + "|" + posnr;   // PK(멱등)
                        // MERGE: 같은 (가선적|신규문서|순번) 재요청 시 중복 INSERT 방지(멱등)
                        // ★[버그수정] 바인드 파라미터 개수 일치 — SQL 의 '?' 는 총 11개
                        //   (USING절 SPLIT_KEY 1개 + INSERT VALUES 10개). 과거엔 INSERT VALUES
                        //   첫 자리(SPLIT_KEY)의 splitKey 를 빠뜨려 10개만 넘겨 ORA-17041
                        //   ('누락된 IN/OUT 매개변수: 11')로 매핑 INSERT 가 전부 실패했다.
                        //   → USING절(1) + INSERT SPLIT_KEY(2) 로 splitKey 를 '두 번' 바인딩한다.
                        int mMap = tmsJdbc.update(
                            "MERGE INTO KNRAWMS.TMS_PS_DISPATCH_SPLIT t " +
                            " USING (SELECT ? AS SPLIT_KEY FROM DUAL) s " +   // #1 USING SPLIT_KEY
                            "   ON (t.SPLIT_KEY = s.SPLIT_KEY) " +
                            " WHEN NOT MATCHED THEN INSERT " +
                            "   (SPLIT_KEY, ORG_SHPOKY, ORG_SHPOIT, " +
                            "    ORG_SVBELN, ORG_SPOSNR, NEW_SVBELN, NEW_SPOSNR, STDLNR, " +
                            "    SKUKEY, SPLIT_QTY, STATUS, CREDAT, CREUSR) " +
                            "   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', " +   // #2~#11
                            "           TO_CHAR(SYSDATE,'YYYYMMDD'), 'WEB')",
                            splitKey,                      // #1  USING SPLIT_KEY
                            splitKey,                      // #2  INSERT SPLIT_KEY (★추가: 누락됐던 값)
                            orgSvbeln, posnr,              // #3,#4  ORG_SHPOKY/ORG_SHPOIT (원본 문서/순번)
                            orgSvbeln, posnr,              // #5,#6  ORG_SVBELN/ORG_SPOSNR (SAP 원본 문서/순번)
                            svbelnO, posnr,                // #7,#8  NEW_SVBELN(=SVBELN_O)/NEW_SPOSNR — 지연승계 매칭키
                            dispatchNo,                    // #9  STDLNR (부여할 가선적번호)
                            skukey, splitQty);             // #10,#11 SKUKEY/SPLIT_QTY
                        stdoutLog("[납품분할][매핑저장][TMS_PS_DISPATCH_SPLIT] KEY=" + splitKey
                                + " NEW_SVBELN=" + svbelnO + ", NEW_SPOSNR=" + posnr
                                + " → STDLNR(가선적)=" + dispatchNo + " STATUS=PENDING (" + mMap + "건 INSERT)");
                    } catch (Exception mex) {
                        stdoutLog("[납품분할][매핑저장-오류] SVBELN_O=" + svbelnO + ", SPOSNR=" + posnr
                                + ", STDLNR=" + dispatchNo + " → " + mex.getMessage());
                    }
                }
            } catch (Exception ex) {
                // 갱신 실패는 흐름을 막지 않되 로그 남김
                stdoutLog("[납품분할][TMS갱신-오류] ORG_SVBELN=" + orgSvbeln
                        + ", SPOSNR=" + posnr + ", SVBELN_O=" + svbelnO + " → " + ex.getMessage());
            }
        }
        return total;
    }

    /** SAP 납품분할로 생긴 신규 문서의 품목번호. 요청 1행당 1품목 문서를 새로 만들므로 원본 품목번호와 무관하다. */
    private static final String SPLIT_NEW_POSNR = "000010";

    /**
     * 배차저장이 만든 분할조각(TMS_SHPDI)의 납품문서번호를 SAP 신규번호로 바꾼다. 가선적번호는 그대로 둔다.
     *
     * <p>TMS_IFC3012 호출 전에 끝나야 한다. WMS(P_AIRWMS_IFTMS113_PROC)는 (SVBELN,SPOSNR) 로 행을 찾으므로
     * <ul>
     *   <li>신규번호 행이 이미 있으면 같은 문서를 다시 INSERT 하지 않고,</li>
     *   <li>조각들이 원본번호를 공유하지 않으면 끝단의 중복제거가 원본 잔량 행을 DELETE 하지 않는다.</li>
     * </ul>
     * WMS 가 먼저 신규문서를 넣었다면 갱신하지 않고 분할 매핑 승계로 처리한다.</p>
     */
    private void renumberSplitRow(String shpoky, String shpoit, String stdlnr, String orgSvbeln, String newSvbeln) {
        try {
            int n = wmsJdbc.update(
                "UPDATE KNRAWMS.TMS_SHPDI SET SVBELN=?, SPOSNR=?, SSORNU=?, SSORIT=?, LMODAT=?, LMOTIM=?, LMOUSR='WEB' " +
                "WHERE SHPOKY=? AND SHPOIT=? AND STDLNR=? AND SVBELN=? " +
                "  AND NOT EXISTS (SELECT 1 FROM KNRAWMS.TMS_SHPDI n WHERE n.SVBELN=?)",
                newSvbeln, SPLIT_NEW_POSNR, newSvbeln, SPLIT_NEW_POSNR,
                LocalDate.now().format(YMDFORMAT), java.time.LocalTime.now().format(HMSFORMAT),
                shpoky, shpoit, stdlnr, orgSvbeln, newSvbeln);
            stdoutLog("[납품분할][TMS_SHPDI갱신" + (n == 1 ? "" : "-경고") + "] STDLNR=" + stdlnr
                + ", " + shpoky + "/" + shpoit + " SVBELN " + orgSvbeln + "→" + newSvbeln + " (" + n + "건)"
                + (n == 1 ? "" : " — WMS 가 신규문서를 먼저 반영했거나 조각이 없음. 분할 매핑으로 승계합니다."));
        } catch (Exception ex) {
            stdoutLog("[납품분할][TMS_SHPDI갱신-오류] STDLNR=" + stdlnr + ", " + shpoky + "/" + shpoit
                + " SVBELN " + orgSvbeln + "→" + newSvbeln + " → " + ex.getMessage());
        }
    }

    /**
     * SAP RFC {@code Z_TMS_DELIVERY_SPLIT} 직접 호출 (JCo).
     *
     * <p>인터페이스: {@code TABLES T_DATA STRUCTURE ZSDS112} 단일 테이블.
     * IMPORT/EXPORT 스칼라 파라미터가 없으므로 T_DATA 를 입력으로 채워 실행한 뒤,
     * <b>같은 테이블의 각 행</b>에서 RETURN 필드(SVBELN_O/MSGTY/MSG)를 읽어온다.</p>
     *
     * <p>결과는 인자로 전달된 {@code rfcParams} 각 Map 에 직접 반영한다.
     *   - SVBELN_O : SAP 채번된 분할 납품문서번호
     *   - MSGTY    : 'S'(성공)/'E'(에러)
     *   - MSG      : 처리 메시지</p>
     *
     * @param rfcParams [{SVBELN,SPOSNR,SKUKEY,SPLIT_QTY}, ...] (호출 후 SVBELN_O/MSGTY/MSG 추가됨)
     * @return { ok, msg, mock, rows }
     */
    public Map<String, Object> callSapRfcDeliverySplit(List<Map<String, Object>> rfcParams) {
        // ── Mock 모드: 실제 SAP 미연결 환경 → 가짜 SVBELN_O 채번하여 흐름 유지 ──
        if (jcoProps.isMock()) {
            stdoutLog("[Z_TMS_DELIVERY_SPLIT][MOCK] rows=" + rfcParams.size());
            return deliverySplitMock(rfcParams, "mock=true");
        }

        stdoutLog("[Z_TMS_DELIVERY_SPLIT][REQ] rows=" + rfcParams.size());
        try {
            // 1) Destination 획득
            JCoDestination dest = JCoDestinationManager.getDestination(SapJcoConfig.DEST_NAME);

            // 2) RFC Function 객체 생성
            JCoFunction function = dest.getRepository().getFunction(RFC_DELIVERY_SPLIT);
            if (function == null) {
                return errMapMsg("RFC 함수를 찾을 수 없음: " + RFC_DELIVERY_SPLIT);
            }

            // 3) TABLE T_DATA 입력 세팅 (INPUT: SVBELN/SPOSNR/SKUKEY/SPLIT_QTY)
            //    SVBELN 은 SAP LIKP-VBELN(CHAR10) → 좌측 '0' 패딩
            JCoTable tData = function.getTableParameterList().getTable("T_DATA");
            for (Map<String, Object> p : rfcParams) {
                tData.appendRow();
                tData.setValue("SVBELN",    padVbeln10(str(p.get("SVBELN"))));
                tData.setValue("SPOSNR",    str(p.get("SPOSNR")));
                tData.setValue("SKUKEY",    str(p.get("SKUKEY")));
                tData.setValue("SPLIT_QTY", toQty(p.get("SPLIT_QTY")).toPlainString());
            }
            logDeliverySplitRequest(rfcParams);

            // 4) RFC 실행
            function.execute(dest);

            // 5) 결과 수신 — 같은 T_DATA 테이블의 각 행에서 RETURN 필드 읽기
            JCoTable outData = function.getTableParameterList().getTable("T_DATA");
            boolean allOk = true;
            StringBuilder msgAll = new StringBuilder();
            int rowCnt = outData.getNumRows();
            for (int i = 0; i < rowCnt && i < rfcParams.size(); i++) {
                outData.setRow(i);
                String svbelnO = outData.getString("SVBELN_O");
                String msgty   = outData.getString("MSGTY");
                String msg     = outData.getString("MSG");
                Map<String, Object> p = rfcParams.get(i);
                p.put("SVBELN_O", svbelnO != null ? svbelnO.trim() : "");
                p.put("MSGTY",    msgty   != null ? msgty.trim()   : "");
                p.put("MSG",      msg     != null ? msg.trim()     : "");
                if (!"S".equalsIgnoreCase(str(msgty))) allOk = false;
                if (msgAll.length() > 0) msgAll.append(" / ");
                msgAll.append("[").append(str(msgty)).append("] ").append(str(msg));
            }
            logDeliverySplitResponse(allOk, rfcParams);

            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok",   allOk);
            r.put("msg",  msgAll.toString());
            r.put("mock", false);
            r.put("rows", rfcParams);
            return r;

        } catch (JCoException e) {
            String key = e.getKey() != null ? e.getKey() : "";
            String msg = e.getMessage() != null ? e.getMessage() : "";
            log.error("SAP JCo RFC(Z_TMS_DELIVERY_SPLIT) 호출 실패: key={}, msg={}", key, msg, e);
            stdoutLog("[Z_TMS_DELIVERY_SPLIT][ERR] key=" + key + " msg=" + msg);
            if (isConnError(key + " " + msg)) {
                stdoutLog("[Z_TMS_DELIVERY_SPLIT][MOCK-FALLBACK] 사유(연결오류)=" + key);
                return deliverySplitMock(rfcParams, "conn_error: "
                        + (msg.length() > 120 ? msg.substring(0, 120) : msg));
            }
            return errMapMsg("SAP RFC 오류(" + key + "): " + msg);
        } catch (Throwable t) {
            // JCo 네이티브 라이브러리 미로딩 등 → mock fallback (기능 흐름 유지)
            String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            log.error("SAP JCo RFC(Z_TMS_DELIVERY_SPLIT) 호출 실패(런타임/네이티브): msg={}", msg, t);
            stdoutLog("[Z_TMS_DELIVERY_SPLIT][ERR-NATIVE] msg=" + msg);
            stdoutLog("[Z_TMS_DELIVERY_SPLIT][MOCK-FALLBACK] 사유(JCo 라이브러리 미로딩)");
            return deliverySplitMock(rfcParams, "jco_unavailable: "
                    + (msg.length() > 120 ? msg.substring(0, 120) : msg));
        }
    }

    /**
     * 납품분할 RFC Mock — 실제 SAP 미연결 환경에서 SVBELN_O 를 임시 채번하여 흐름을 유지.
     * mock SVBELN_O 규칙: 원본 SVBELN 뒤에 "-S{index}" 접미(중복 방지). 성공(MSGTY='S') 처리.
     */
    private Map<String, Object> deliverySplitMock(List<Map<String, Object>> rfcParams, String reason) {
        for (int i = 0; i < rfcParams.size(); i++) {
            Map<String, Object> p = rfcParams.get(i);
            String base = str(p.get("SVBELN"));
            p.put("SVBELN_O", base + "-S" + (i + 1));
            p.put("MSGTY",    "S");
            p.put("MSG",      "MOCK 채번 (" + reason + ")");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok",   true);
        r.put("msg",  "MOCK: " + reason);
        r.put("mock", true);
        r.put("rows", rfcParams);
        return r;
    }

    /** {ok:false, msg:...} 형태 에러 맵 */
    private Map<String, Object> errMapMsg(String msg) {
        stdoutLog("[Z_TMS_DELIVERY_SPLIT][FAIL] " + msg);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok",   false);
        r.put("msg",  msg);
        r.put("mock", false);
        return r;
    }

    /** 납품분할 RFC 요청 로그 */
    private void logDeliverySplitRequest(List<Map<String, Object>> rfcParams) {
        StringBuilder sb = new StringBuilder();
        sb.append(System.lineSeparator());
        sb.append("┌──────────────── SAP RFC 요청 (Z_TMS_DELIVERY_SPLIT) ────────────────").append(System.lineSeparator());
        sb.append("│ FUNCTION : ").append(RFC_DELIVERY_SPLIT).append(System.lineSeparator());
        sb.append("│ [TABLE] T_DATA (STRUCTURE ZSDS112, ").append(rfcParams.size()).append("건)").append(System.lineSeparator());
        for (Map<String, Object> p : rfcParams) {
            sb.append("│   - SVBELN=").append(str(p.get("SVBELN")))
              .append(", SPOSNR=").append(str(p.get("SPOSNR")))
              .append(", SKUKEY=").append(str(p.get("SKUKEY")))
              .append(", SPLIT_QTY=").append(toQty(p.get("SPLIT_QTY")).toPlainString()).append(System.lineSeparator());
        }
        sb.append("└────────────────────────────────────────────────────────────");
        stdoutLog(sb.toString());
    }

    /** 납품분할 RFC 응답 로그 (SVBELN_O/MSGTY/MSG) */
    private void logDeliverySplitResponse(boolean allOk, List<Map<String, Object>> rfcParams) {
        StringBuilder sb = new StringBuilder();
        sb.append(System.lineSeparator());
        sb.append("┌──────────────── SAP RFC 응답 (Z_TMS_DELIVERY_SPLIT) ────────────────").append(System.lineSeparator());
        sb.append("│ 전체성공 : ").append(allOk ? "성공" : "일부/전체 실패").append(System.lineSeparator());
        for (Map<String, Object> p : rfcParams) {
            sb.append("│   - SVBELN=").append(str(p.get("SVBELN")))
              .append(" → SVBELN_O=").append(str(p.get("SVBELN_O")))
              .append(", MSGTY=").append(str(p.get("MSGTY")))
              .append(", MSG=").append(str(p.get("MSG"))).append(System.lineSeparator());
        }
        sb.append("└────────────────────────────────────────────────────────────");
        stdoutLog(sb.toString());
    }

    /**
     * 납품분할 확정 후 WMS 공통처리 API(TMS_IFC3012) 호출.
     *   payload: { GUBUN:"S"(분할), SVBELN, SPLITS:[{SVBELN,SPOSNR,SKUKEY,SPLIT_QTY}, ...] }
     *   URL   : WMS_SPLIT_IFC_URL (http://10.2.14.190:8182/common/tmsApi/json/TMS_IFC3012.data)
     *   ※ 선적생성/삭제(WMS_IFC301)와 다른 인터페이스이므로 전용 URL 사용.
     */
    /**
     * ★[요구사항 2026-12-08] WMS 공통처리 API(TMS_IFC3012)를 <b>BODY 파라미터 없이 단 1회</b> 호출.
     *
     * <p>납품분할(여러 SVBELN)이 모두 끝난 뒤, WMS 에 '분할 완료' 신호만 1회 전달하면 되는
     * 요구에 맞춰, SVBELN/SPLITS 등 파라미터를 싣지 않고 빈 JSON({})을 POST 한다.
     * (flushWmsIfcSplit 가 반복문 종료 후 1회만 호출)</p>
     */
    private Map<String, Object> callWmsIfc301Once(String env) {
        String url = WMS_SPLIT_IFC_URL;
        String payload = "{}";   // ★ BODY 파라미터 없이(빈 JSON) 1회 호출

        StringBuilder reqLog = new StringBuilder();
        reqLog.append(System.lineSeparator());
        reqLog.append("┌──────────────── WMS API 요청 (TMS_IFC3012 / 납품분할 — 전체 1회) ────────────────").append(System.lineSeparator());
        reqLog.append("│ ENV     : ").append(env).append(System.lineSeparator());
        reqLog.append("│ METHOD  : POST").append(System.lineSeparator());
        reqLog.append("│ URL     : ").append(url).append(System.lineSeparator());
        reqLog.append("│ [BODY]  : (파라미터 없음 / 빈 JSON {})").append(System.lineSeparator());
        reqLog.append("└────────────────────────────────────────────────────────────");
        stdoutLog(reqLog.toString());
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(WMS_API_READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .method("POST", HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int sc = resp.statusCode();
            String bodyText = resp.body() == null ? "" : resp.body();
            String snippet = bodyText.length() > 500 ? bodyText.substring(0, 500) : bodyText;
            boolean ok = sc >= 200 && sc < 300;

            StringBuilder resLog = new StringBuilder();
            resLog.append(System.lineSeparator());
            resLog.append("┌──────────────── WMS API 응답 (TMS_IFC3012 / 납품분할 — 전체 1회) ────────────────").append(System.lineSeparator());
            resLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            resLog.append("│ 성공여부 : ").append(ok ? "성공" : "실패").append(System.lineSeparator());
            resLog.append("│ STATUS  : ").append(sc).append(System.lineSeparator());
            resLog.append("│ BODY    : ").append(snippet.isEmpty() ? "(없음)" : snippet).append(System.lineSeparator());
            resLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(resLog.toString());
            log.info("TMS_IFC3012(납품분할, 전체 1회) 호출: ok={}, status={} (파라미터 없음)", ok, sc);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", ok);
            r.put("status_code", sc);
            r.put("body", snippet);
            return r;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            String diag = diagnoseWmsNetworkError(url, ex);
            StringBuilder errLog = new StringBuilder();
            errLog.append(System.lineSeparator());
            errLog.append("┌──────────────── WMS API 오류 (TMS_IFC3012 / 납품분할 — 전체 1회) ────────────────").append(System.lineSeparator());
            errLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            errLog.append("│ 예외유형 : ").append(ex.getClass().getName()).append(System.lineSeparator());
            errLog.append("│ ERROR   : ").append(ex.getMessage()).append(System.lineSeparator());
            errLog.append("│ ▶ 진단  : ").append(diag).append(System.lineSeparator());
            errLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(errLog.toString());
            log.error("TMS_IFC3012(납품분할, 전체 1회) 호출 실패: msg={}", ex.getMessage(), ex);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", ex.getMessage());
            r.put("diagnosis", diag);
            return r;
        }
    }

    private Map<String, Object> callWmsIfc301Split(String svbeln, List<Map<String, Object>> rfcParams, String env) {
        String url = WMS_SPLIT_IFC_URL;

        // payload JSON 구성: {"GUBUN":"S","SVBELN":"...","SPLITS":[{...}, ...]}
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < rfcParams.size(); i++) {
            Map<String, Object> p = rfcParams.get(i);
            if (i > 0) items.append(",");
            items.append(String.format(
                "{\"SVBELN\":\"%s\",\"SPOSNR\":\"%s\",\"SKUKEY\":\"%s\",\"SPLIT_QTY\":%s,\"SVBELN_O\":\"%s\"}",
                jsonEsc(str(p.get("SVBELN"))), jsonEsc(str(p.get("SPOSNR"))),
                jsonEsc(str(p.get("SKUKEY"))), toQty(p.get("SPLIT_QTY")).toPlainString(),
                jsonEsc(str(p.get("SVBELN_O")))));
        }
        String payload = String.format(
            "{\"GUBUN\":\"S\",\"SVBELN\":\"%s\",\"SPLITS\":[%s]}",
            jsonEsc(svbeln), items.toString());

        // ── 요청 로그 ──
        StringBuilder reqLog = new StringBuilder();
        reqLog.append(System.lineSeparator());
        reqLog.append("┌──────────────── WMS API 요청 (TMS_IFC3012 / 납품분할) ────────────────").append(System.lineSeparator());
        reqLog.append("│ ENV     : ").append(env).append(System.lineSeparator());
        reqLog.append("│ METHOD  : POST").append(System.lineSeparator());
        reqLog.append("│ URL     : ").append(url).append(System.lineSeparator());
        reqLog.append("│ [BODY]").append(System.lineSeparator());
        reqLog.append("│   GUBUN  = 'S' (납품분할)").append(System.lineSeparator());
        reqLog.append("│   SVBELN = '").append(svbeln).append("'").append(System.lineSeparator());
        reqLog.append("│   SPLITS = ").append(rfcParams.size()).append("건").append(System.lineSeparator());
        reqLog.append("└────────────────────────────────────────────────────────────");
        stdoutLog(reqLog.toString());
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(WMS_API_READ_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                // POST 방식 명시 (WMS_IFC301 은 POST 만 지원)
                .method("POST", HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int sc = resp.statusCode();
            String bodyText = resp.body() == null ? "" : resp.body();
            String snippet = bodyText.length() > 500 ? bodyText.substring(0, 500) : bodyText;
            boolean ok = sc >= 200 && sc < 300;
            String location = resp.headers().firstValue("Location").orElse("");
            boolean redirected = sc >= 300 && sc < 400;

            StringBuilder resLog = new StringBuilder();
            resLog.append(System.lineSeparator());
            resLog.append("┌──────────────── WMS API 응답 (TMS_IFC3012 / 납품분할) ────────────────").append(System.lineSeparator());
            resLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            resLog.append("│ METHOD  : POST").append(System.lineSeparator());
            resLog.append("│ 성공여부 : ").append(ok ? "성공" : "실패").append(System.lineSeparator());
            resLog.append("│ STATUS  : ").append(sc).append(System.lineSeparator());
            if (redirected) {
                resLog.append("│ ▶ 경고  : 3xx 리다이렉트 감지 → Location='").append(location).append("'").append(System.lineSeparator());
                resLog.append("│           (리다이렉트 추종 시 POST→GET 변환되어 실패하므로 자동추종 금지됨. WMS 앞단 설정 확인 필요)").append(System.lineSeparator());
            }
            resLog.append("│ BODY    : ").append(snippet.isEmpty() ? "(없음)" : snippet).append(System.lineSeparator());
            resLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(resLog.toString());
            log.info("TMS_IFC3012(납품분할) 호출: ok={}, status={}, svbeln={}, splits={}", ok, sc, svbeln, rfcParams.size());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", ok);
            r.put("status_code", sc);
            r.put("body", snippet);
            return r;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            String diag = diagnoseWmsNetworkError(url, ex);
            StringBuilder errLog = new StringBuilder();
            errLog.append(System.lineSeparator());
            errLog.append("┌──────────────── WMS API 오류 (TMS_IFC3012 / 납품분할) ────────────────").append(System.lineSeparator());
            errLog.append("│ URL     : ").append(url).append(System.lineSeparator());
            errLog.append("│ SVBELN  : ").append(svbeln).append(System.lineSeparator());
            errLog.append("│ 예외유형 : ").append(ex.getClass().getName()).append(System.lineSeparator());
            errLog.append("│ ERROR   : ").append(ex.getMessage()).append(System.lineSeparator());
            errLog.append("│ ▶ 진단  : ").append(diag).append(System.lineSeparator());
            errLog.append("└────────────────────────────────────────────────────────────");
            stdoutLog(errLog.toString());
            log.error("TMS_IFC3012(납품분할) 호출 실패: svbeln={}, msg={}", svbeln, ex.getMessage(), ex);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", ex.getMessage());
            r.put("diagnosis", diag);
            return r;
        }
    }

    /** null/비숫자 안전 long 변환 (0 기본값) */
    /** 수량 변환 — 소수 유지(SAP 납품수량 LFIMG 와 같은 3자리). 변환 불가면 0. */
    private static BigDecimal toQty(Object v) {
        if (v == null) return BigDecimal.ZERO;
        try {
            BigDecimal q = new BigDecimal(v.toString().trim()).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros();
            return q.scale() < 0 ? q.setScale(0) : q;   // 1E+1 표기 방지
        } catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }

    private long toLongOr0(Object v) {
        if (v == null) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try { return (long) Double.parseDouble(v.toString().trim()); }
        catch (Exception e) { return 0L; }
    }

    /**
     * WMS_IFC301 호출 실패(네트워크 예외) 시, 예외 유형별로 운영자가 취해야 할
     * 점검/조치 방향을 한국어 힌트로 반환한다. (로그·응답에 함께 노출)
     *
     * ※ 대부분의 원인은 TMS 코드가 아니라 서버 간 네트워크 도달성(방화벽/포트/DNS)이다.
     *   - connect timed out : TCP 연결(3-way handshake) 자체가 안 됨
     *                         → 방화벽에서 TMS서버 IP → WMS서버 443 포트가 막혔거나,
     *                           WMS서버가 443 포트로 리스닝하지 않음(포트 미오픈)
     *   - UnknownHostException : DNS 이름 해석 실패 (hosts/DNS 등록 필요)
     *   - ConnectException(refused) : 서버는 도달하나 해당 포트에 서비스 없음
     *   - read/response timeout : 연결은 됐으나 WMS 서버 응답이 느림/무응답
     */
    private String diagnoseWmsNetworkError(String url, Exception ex) {
        String cls = ex.getClass().getName();
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
        String host = "";
        try { host = URI.create(url).getHost(); } catch (Exception ignore) { }

        if (cls.contains("HttpConnectTimeoutException") || msg.contains("connect timed out")) {
            return "TCP 연결 자체가 수립되지 않음(connect timeout). "
                 + "① 방화벽에서 TMS서버 IP → " + host + ":443 아웃바운드가 허용됐는지, "
                 + "② WMS서버가 443 포트로 정상 리스닝(포트 오픈) 중인지 점검 필요. "
                 + "서버에서 `curl -kv " + url + "` / `nc -zv " + host + " 443` 로 도달성 확인.";
        }
        if (ex instanceof java.net.UnknownHostException || cls.contains("UnknownHostException")) {
            return "DNS 이름 해석 실패(호스트 '" + host + "' 를 찾을 수 없음). "
                 + "① DNS 서버에 등록됐는지, ② 없으면 서버 /etc/hosts 에 WMS서버 IP 를 등록. "
                 + "`nslookup " + host + "` 로 확인.";
        }
        if (cls.contains("ConnectException") || msg.contains("connection refused") || msg.contains("refused")) {
            return "연결 거부(connection refused) — 서버에는 도달하나 443 포트에 서비스가 없음. "
                 + "WMS 웹서버(https 443) 기동 상태 및 포트 확인 필요.";
        }
        if (msg.contains("timed out") || cls.contains("HttpTimeoutException")) {
            return "연결은 됐으나 WMS 서버 응답이 지연/무응답(read timeout). "
                 + "WMS_IFC301 처리 로직/DB 지연 여부를 WMS 측에서 점검 필요.";
        }
        if (cls.contains("SSL") || msg.contains("ssl") || msg.contains("certificate") || msg.contains("handshake")) {
            return "SSL/TLS 핸드셰이크 오류. 현재 인증서 검증은 생략(trust-all) 설정이므로, "
                 + "프로토콜/암호화 스위트 불일치 또는 프록시 중간개입 가능성 점검 필요.";
        }
        return "알 수 없는 네트워크 오류. 서버에서 `curl -kv " + url + "` 로 직접 도달성/응답 확인 필요.";
    }

    /**
     * RFC / API 호출·에러 로그를 기록.
     * (1) 애플리케이션 표준 로거(SLF4J/logback)에 INFO 로 남겨 콘솔/앱 로그에서 바로 확인
     * (2) 추가로 STDOUT.LOG 파일에도 append (파일 기록 실패해도 예외 미전파)
     */
    private synchronized void stdoutLog(String line) {
        // (1) 표준 로거 — 사용자가 보는 콘솔/logback 로그에 그대로 노출
        log.info("{}", line);

        // (2) 별도 STDOUT.LOG 파일에도 타임스탬프와 함께 기록
        String stamp = "[" + LocalDateTime.now().format(LOG_TS) + "] " + line + System.lineSeparator();
        try {
            Path p = Paths.get(STDOUT_LOG_PATH);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, stamp, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            // 파일 로깅 실패는 무시 (표준 로거에는 이미 남았으므로 흐름 방해 금지)
            log.warn("STDOUT.LOG 파일 기록 실패({}): {}", STDOUT_LOG_PATH, e.getMessage());
        }
    }

    private String jsonEsc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    // ════════════════════════════════════════════════════════════════
    //  Mock 응답
    // ════════════════════════════════════════════════════════════════

    private Map<String, Object> sapRfcMock(String gubun, String tknum, String reason) {
        if ("C".equals(gubun)) {
            long seq = MOCK_SEQ.incrementAndGet() % 10_000_000L;
            String mockTknum = String.format("9%07d", seq);
            log.info("[MOCK] SAP RFC 선적생성: tknum={}, reason={}", mockTknum, reason);
            return Map.of(
                "ok",       true,
                "E_RETURN", Map.of("TYPE","S","CODE","488",
                                   "MESSAGE","[MOCK] 선적문서 생성됨 [" + mockTknum + "]"),
                "E_TKNUM",  mockTknum,
                "mock",     true
            );
        } else {
            log.info("[MOCK] SAP RFC 선적삭제: tknum={}, reason={}", tknum, reason);
            return Map.of(
                "ok",       true,
                "E_RETURN", Map.of("TYPE","S","CODE","489","MESSAGE","[MOCK] 선적문서 삭제됨"),
                "E_TKNUM",  "",
                "mock",     true
            );
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  헬퍼
    // ════════════════════════════════════════════════════════════════

    private String buildReturnMessage(JCoStructure eReturn) {
        StringBuilder sb = new StringBuilder(nullSafe(eReturn.getString("MESSAGE")));
        for (String vi : List.of("MESSAGE_V1","MESSAGE_V2","MESSAGE_V3","MESSAGE_V4")) {
            try {
                String v = eReturn.getString(vi);
                if (v != null && !v.isBlank()) sb.append(" ").append(v);
            } catch (JCoRuntimeException ignored) { /* 필드 없으면 무시 */ }
        }
        return sb.toString().trim();
    }

    private long safeParseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0L; }
    }

    /**
     * SQL IN-절 바인딩용 Object[] 구성 헬퍼.
     * 선행 단일 파라미터(first) 뒤에 목록(rest)을 순서대로 이어 붙인다.
     * (예: SVBELN 1개 + STDLNR N개 → [SVBELN, STDLNR1, STDLNR2, ...])
     */
    private Object[] buildArgs(Object first, List<String> rest) {
        List<Object> args = new ArrayList<>();
        args.add(first);
        if (rest != null) args.addAll(rest);
        return args.toArray();
    }

    /**
     * 느슨한 Boolean 파싱. null/빈값이면 기본값(def) 반환.
     * true/"true"/"Y"/"1"/"yes" → true, false/"false"/"N"/"0"/"no" → false.
     */
    private boolean parseBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean) return (Boolean) v;
        String s = v.toString().trim();
        if (s.isEmpty()) return def;
        if (s.equalsIgnoreCase("true") || s.equals("1")
            || s.equalsIgnoreCase("Y") || s.equalsIgnoreCase("yes")) return true;
        if (s.equalsIgnoreCase("false") || s.equals("0")
            || s.equalsIgnoreCase("N") || s.equalsIgnoreCase("no")) return false;
        return def;
    }

    /**
     * 납품번호(VBELN)를 SAP 스펙(C(10))에 맞춰 10자리 문자로 정규화.
     * - 앞뒤 공백 제거 후 왼쪽 '0' 패딩 (SAP는 납품번호를 우측정렬 0-패딩 저장)
     * - 이미 10자리 이상이면 그대로 사용(값 손상 방지: 숫자 파싱하지 않음)
     */
    private String padVbeln10(String vbeln) {
        String v = (vbeln == null) ? "" : vbeln.trim();
        if (v.length() >= 10) return v;
        StringBuilder sb = new StringBuilder();
        for (int i = v.length(); i < 10; i++) sb.append('0');
        sb.append(v);
        return sb.toString();
    }

    /**
     * SAP RFC 요청 상세를 가독성 좋게 STDOUT.LOG 에 기록.
     * RFC 함수명 / IMPORT 파라미터 / TABLE(T_VBELN) 전송 내용을 한 블록으로 남긴다.
     */
    private void logRfcRequest(String gubun, String iTknum, List<String> tVbelnRows) {
        String gubunLabel = "C".equals(gubun) ? "선적생성" : ("D".equals(gubun) ? "선적삭제" : gubun);
        StringBuilder sb = new StringBuilder();
        sb.append(System.lineSeparator());
        sb.append("┌──────────────── SAP RFC 요청 ────────────────").append(System.lineSeparator());
        sb.append("│ FUNCTION : ").append(RFC_SHIPMENT).append(System.lineSeparator());
        sb.append("│ 구분      : ").append(gubun).append(" (").append(gubunLabel).append(")").append(System.lineSeparator());
        sb.append("│ [IMPORT]").append(System.lineSeparator());
        sb.append("│   I_GUBUN = '").append(gubun).append("'").append(System.lineSeparator());
        sb.append("│   I_TKNUM = '").append(iTknum).append("'").append(System.lineSeparator());
        sb.append("│   I_VBELN = (미전송, OPTIONAL 미사용)").append(System.lineSeparator());
        sb.append("│ [TABLE] T_VBELN  (STRUCTURE ZSDS109, ").append(tVbelnRows.size()).append("건)").append(System.lineSeparator());
        if (tVbelnRows.isEmpty()) {
            sb.append("│   (없음)").append(System.lineSeparator());
        } else {
            int i = 1;
            for (String v : tVbelnRows) {
                sb.append(String.format("│   %02d) VBELN = '%s'%n", i++, v));
            }
        }
        sb.append("└───────────────────────────────────────────────");
        stdoutLog(sb.toString());
    }

    /**
     * SAP RFC 응답 상세를 가독성 좋게 STDOUT.LOG 에 기록.
     * E_TKNUM 및 E_RETURN 구조체(TYPE/CODE/MESSAGE/MESSAGE_V1~V4)를 전부 남겨
     * "선적유형 는(은) 없습니다" 같은 메시지 치환변수(V1~V4) 원인 파악을 돕는다.
     */
    private void logRfcResponse(String gubun, boolean ok, String eTknum, JCoStructure eReturn) {
        StringBuilder sb = new StringBuilder();
        sb.append(System.lineSeparator());
        sb.append("┌──────────────── SAP RFC 응답 ────────────────").append(System.lineSeparator());
        sb.append("│ FUNCTION : ").append(RFC_SHIPMENT).append(" (구분 ").append(gubun).append(")").append(System.lineSeparator());
        sb.append("│ 성공여부  : ").append(ok ? "성공(S/I)" : "실패").append(System.lineSeparator());
        sb.append("│ [EXPORT]").append(System.lineSeparator());
        sb.append("│   E_TKNUM = '").append(eTknum != null ? eTknum : "").append("'").append(System.lineSeparator());
        sb.append("│ [EXPORT] E_RETURN").append(System.lineSeparator());
        String retMsg = "";
        for (String f : List.of("TYPE","CODE","MESSAGE","MESSAGE_V1","MESSAGE_V2","MESSAGE_V3","MESSAGE_V4")) {
            String v;
            try { v = eReturn.getString(f); } catch (JCoRuntimeException ex) { v = "(필드없음)"; }
            if ("MESSAGE".equals(f)) retMsg = nullSafe(v);
            sb.append(String.format("│   %-11s = '%s'%n", f, nullSafe(v)));
        }
        // ── 실패 시 진단 힌트 (실제 RFC 소스 분석 기반) ──
        if (!ok) {
            String hint = diagnoseRfcError(retMsg);
            if (!hint.isEmpty()) {
                sb.append("│ ▶ 진단힌트 : ").append(hint).append(System.lineSeparator());
            }
        }
        sb.append("└───────────────────────────────────────────────");
        stdoutLog(sb.toString());
    }

    /**
     * SAP RFC(Z_TMS_SHIPMENT_CRDL) 오류 메시지에 대한 진단 힌트.
     * 실제 ABAP 소스의 오류 분기 및 BAPI_SHIPMENT_CREATE 동작을 근거로,
     * WMS/TMS 코드가 아니라 SAP 마스터/업무 데이터 이슈임을 운영자에게 안내한다.
     */
    private String diagnoseRfcError(String msg) {
        if (msg == null) return "";
        String m = msg;
        if (m.contains("선적유형"))
            return "SAP가 선적유형(SHTYP)을 결정하지 못함. 실제 RFC 로직상 선행 판매오더의 유통경로(VBAK-VTWEG)가 '10'/'30'이 아니거나 미조회 시 SHTYP 공란→BAPI_SHIPMENT_CREATE 실패. 해당 납품문서의 VTWEG/출하지점(VSTEL) 마스터를 SAP 담당과 확인 필요";
        if (m.contains("출하지점을 찾을수 없") )
            return "납품문서(LIKP)의 출하지점(VSTEL) 미설정. SAP 납품문서 확인 필요";
        if (m.contains("출하지점이 서로 다른"))
            return "선택한 납품문서들의 출하지점(VSTEL)이 상이함. 동일 출하지점 납품문서끼리만 선적 가능";
        if (m.contains("운송경로를 찾을수 없"))
            return "납품문서(LIKP)의 운송경로(ROUTE) 미설정. SAP 납품문서 확인 필요";
        if (m.contains("운송경로는 직접 지정"))
            return "복수 운송경로 존재로 자동결정 불가. SAP측 운송경로 지정 필요";
        if (m.contains("선적문서가 생성된 납품문서"))
            return "이미 선적문서(VTTP)가 존재하는 납품문서. 중복 생성 불가";
        if (m.contains("납품문서가 없"))
            return "T_VBELN 이 비어 전송됨. WMS TMS_SHPDI.SVBELN 조회결과 확인 필요";
        return "";
    }

    private Map<String, Object> err(String msg) {
        return Map.of("ok", false, "error", msg);
    }

    private Map<String, Object> errMap(Exception e) {
        log.error("SapRfcService error: {}", e.getMessage(), e);
        return Map.of("ok", false, "error", e.getMessage() != null ? e.getMessage() : "알 수 없는 오류");
    }

    private String str(Object v)      { return v == null ? "" : v.toString().trim(); }
    private String nullSafe(String v) { return v == null ? "" : v; }

    /**
     * CLOB/String 어떤 형태로 조회돼도 안전하게 원문 문자열로 변환한다.
     *   Oracle JDBC 는 CLOB 컬럼을 java.sql.Clob 로 반환할 수 있어, 이 경우
     *   toString() 을 하면 내용이 아닌 객체 참조가 된다 → getSubString 으로 전체를 읽는다.
     *   (Spring JdbcTemplate 이 이미 String 으로 매핑했다면 그대로 사용)
     */
    private String clobToString(Object v) {
        if (v == null) return null;
        if (v instanceof String s) return s;
        if (v instanceof java.sql.Clob clob) {
            try {
                long len = clob.length();
                return len == 0 ? "" : clob.getSubString(1, (int) len);
            } catch (Exception e) {
                log.warn("[SAP-items] CLOB 변환 실패: {}", e.getMessage());
                return null;
            }
        }
        return v.toString();
    }

    private Long toLong(Object v) {
        try { return v == null ? null : Long.valueOf(v.toString()); }
        catch (Exception e) { return null; }
    }
}
