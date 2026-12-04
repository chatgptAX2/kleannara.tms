#!/bin/bash

echo "========================================="
echo " TMS 배포 시작: $(date '+%Y-%m-%d %H:%M:%S')"
echo "========================================="

# 소스 경로로 이동
cd /data/tms/source || { echo "❌ 소스 경로 이동 실패"; exit 1; }

# 최신 소스 pull
echo "▶ git pull..."
git pull origin main || { echo "❌ git pull 실패"; exit 1; }

# 배포 중 안내 페이지 배치 (nginx 표준 경로에 TMS 전용 파일로 복사)
# 타 서비스 /usr/share/nginx/html/50x.html 과 분리 — tms_50x.html 사용
# /usr/share/nginx/html 은 root 소유이므로 반드시 sudo 로 복사하고, 복사 성공을 검증한다.
echo "▶ 배포 중 안내 페이지 배치..."
NGINX_HTML_DIR="/usr/share/nginx/html"
TMS_50X_SRC="/data/tms/source/50x.html"
TMS_50X_DST="${NGINX_HTML_DIR}/tms_50x.html"
sudo cp "${TMS_50X_SRC}" "${TMS_50X_DST}" || { echo "❌ tms_50x.html 복사 실패"; exit 1; }
# 복사 검증: 파일 존재 + 크기 1바이트 이상
if [ ! -s "${TMS_50X_DST}" ]; then
  echo "❌ tms_50x.html 복사 검증 실패 (파일 없음 또는 비어있음): ${TMS_50X_DST}"
  exit 1
fi
echo "  ✓ tms_50x.html 배치 완료 ($(stat -c%s "${TMS_50X_DST}" 2>/dev/null || echo '?') bytes)"

# nginx 설정 반영 (TMS 전용 server 블록만 교체 — 타 서비스 설정에 영향 없음)
# ⚠ 서버에는 TMS 외 다른 서비스도 공존하므로 /etc/nginx/nginx.conf 전체를 덮지 않는다.
# 레포 tms.conf(error_page .../tms_50x.html 포함)만 /etc/nginx/conf.d/tms.conf 로 배치한다.
echo "▶ nginx TMS 설정 반영 (conf.d/tms.conf)..."
TMS_CONF_SRC="/data/tms/source/tms.conf"
TMS_CONF_DST="/etc/nginx/conf.d/tms.conf"
if [ -f "${TMS_CONF_SRC}" ]; then
  # 기존 TMS 설정만 백업 (타임스탬프) — 타 서비스 설정은 건드리지 않음
  TMS_CONF_BAK="${TMS_CONF_DST}.bak.$(date '+%Y%m%d%H%M%S')"
  sudo cp "${TMS_CONF_DST}" "${TMS_CONF_BAK}" 2>/dev/null || echo "  ⚠ 기존 tms.conf 백업 건너뜀 (원본 없음)"
  # 레포 TMS 설정 반영
  sudo cp "${TMS_CONF_SRC}" "${TMS_CONF_DST}" || { echo "❌ tms.conf 반영 실패"; exit 1; }
  # 문법 검증 후 reload, 실패 시 백업 롤백
  if sudo nginx -t; then
    sudo systemctl reload nginx || { echo "❌ nginx reload 실패"; exit 1; }
    echo "  ✓ nginx TMS 설정 반영 및 reload 완료"
  else
    echo "❌ nginx 설정 문법 오류 — TMS 설정을 백업으로 롤백합니다: ${TMS_CONF_BAK}"
    [ -f "${TMS_CONF_BAK}" ] && sudo cp "${TMS_CONF_BAK}" "${TMS_CONF_DST}"
    sudo nginx -t && sudo systemctl reload nginx
    exit 1
  fi
else
  echo "  ⚠ 레포 tms.conf 없음 (${TMS_CONF_SRC}) — nginx 설정 반영 건너뜀"
fi

# 빌드
echo "▶ 빌드 시작..."
cd tms-spring || { echo "❌ tms-spring 경로 이동 실패"; exit 1; }
./gradlew clean bootJar -x test -PsapJcoJar=/data/tms/app/libs/sapjco3.jar || { echo "❌ 빌드 실패"; exit 1; }

# jar 복사
echo "▶ jar 파일 복사..."
cp app/build/libs/app.jar /data/tms/app/app.jar || { echo "❌ jar 복사 실패"; exit 1; }

# 서비스 재시작
echo "▶ 서비스 재시작..."
sudo systemctl restart tms || { echo "❌ 서비스 재시작 실패"; exit 1; }

echo "========================================="
echo " ✅ 배포 완료: $(date '+%Y-%m-%d %H:%M:%S')"
echo "========================================="
