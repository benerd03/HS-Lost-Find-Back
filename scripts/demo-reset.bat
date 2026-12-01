@echo off
chcp 65001 >nul
rem 시연 데이터를 처음 상태로 되돌린다 (습득물·분실 신고·신청·전달·알림을 지우고 data/demo 샘플을 다시 넣음)
rem 서버가 켜져 있어야 한다. 관리자 비밀번호를 바꿨다면 아래 ADMIN_PW를 고친다.
set HOST=http://localhost:8080
set ADMIN_ID=admin
set ADMIN_PW=admin1234
set COOKIE=%TEMP%\hs-lost-found-admin-cookie.txt

echo [1/2] 관리자 로그인
curl.exe -s -c "%COOKIE%" -H "Content-Type: application/json" -d "{\"role\":\"ADMIN\",\"loginId\":\"%ADMIN_ID%\",\"password\":\"%ADMIN_PW%\"}" %HOST%/api/auth/login
echo.
echo [2/2] 시연 데이터 리셋
curl.exe -s -b "%COOKIE%" -X POST %HOST%/api/admin/demo/reset
echo.
del "%COOKIE%" >nul 2>&1
echo.
echo "foundItems":14 가 보이면 성공. 서버가 꺼져 있으면 아무것도 나오지 않는다.
pause
