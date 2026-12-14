@echo off
rem Avvia server e ricevitore Peekwall (doppio clic).
cd /d "%~dp0"
where node >nul 2>nul || (echo Node.js non trovato: installalo da https://nodejs.org & pause & exit /b 1)
for %%d in (web-receiver server) do (
  if not exist %%d\node_modules call npm --prefix %%d install || goto :errore
  call npm --prefix %%d run build || goto :errore
)
set "UXPLAY=%ProgramFiles%\uxplay-windows\uxplay-windows.exe"
rem Ricevitore AirPlay per iPhone, se installato e non già aperto.
tasklist | find /i "uxplay-windows.exe" >nul || if exist "%UXPLAY%" start "" "%UXPLAY%"
start "" cmd /c "timeout /t 2 >nul & start http://localhost:8787"
node server\dist\index.js
:errore
pause
