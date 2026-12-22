package com.company.module.dispatch.repository;

import com.company.module.dispatch.entity.PsDispatchH;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PsDispatchHRepository extends JpaRepository<PsDispatchH, String>, PsDispatchHRepositoryCustom {

    /** 배차번호 PREFIX 기반 당일 최대번호 조회 (채번용)
     *  ★[버그수정 — 1000번째 채번 충돌] 문자열 MAX 는 '260806999T' > '2608061000T'
     *    (문자 '9' > '1') 로 판단해, 하루 배차가 1000건을 넘으면 MAX 가 999T 로 고정되어
     *    nextDispatchNo 가 이미 존재하는 번호를 재채번 → UK_PS_DISPATCH_H_NO 위반(저장 실패).
     *    → 가운데 숫자부(prefix 제거 + 끝 'T' 제거)를 TO_NUMBER 로 정렬해 '숫자 최대'를 구한다.
     *    형식이 맞는 행(prefix+숫자+T)만 대상(REGEXP_LIKE)으로 안전하게 파싱한다. */
    @Query(value = """
        SELECT MAX_NO FROM (
          SELECT DISPATCH_NO AS MAX_NO
          FROM KNRAWMS.TMS_PS_DISPATCH_H
          WHERE DISPATCH_NO LIKE :prefix || '%T'
            AND REGEXP_LIKE(DISPATCH_NO, '^' || :prefix || '[0-9]+T$')
          ORDER BY TO_NUMBER(SUBSTR(DISPATCH_NO,
                     LENGTH(:prefix) + 1,
                     LENGTH(DISPATCH_NO) - LENGTH(:prefix) - 1)) DESC
        ) WHERE ROWNUM = 1
        """, nativeQuery = true)
    Optional<String> findMaxDispatchNoByPrefix(@Param("prefix") String prefix);

    // 검색 조건 기반 목록 조회(searchList)는 소프트파싱 제거를 위해
    // PsDispatchHRepositoryImpl 의 동적 WHERE 로 이관됨.

    /** 납품요청일 + 납품처 기준 조회 (자동배차 중복 체크용) */
    List<PsDispatchH> findByRqshpdAndDptnkyAndStatCdNot(
        String rqshpd, String dptnky, String statCd
    );
}
