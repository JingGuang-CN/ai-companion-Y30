@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
title Y30 AI Companion - Launch (Dev)
cd /d "%~dp0"

:: Force data/plugin area to project sandbox (keeps data on D: drive, not %LOCALAPPDATA%)
set "Y30_DATA_DIR=%~dp0.y30-data"

:: ------- Step 0: Kill stale processes & purge caches -------
:: THE #1 cause of "changes not taking effect": an old y30-host.exe / y30-shell.exe
:: still running from a previous launch. cargo builds a NEW exe, but the OLD process
:: keeps serving stale logic, so edits to host/frontend "do nothing". Kill by image name
:: (works no matter where the stale copy sits) + wipe Vite's prebundle dir for a
:: guaranteed-fresh frontend. ASCII only on purpose.
echo [STEP] Cleaning stale Y30 processes & caches ...
taskkill /F /IM y30-host.exe /T >nul 2>nul
taskkill /F /IM y30-shell.exe /T >nul 2>nul
if exist "%~dp0frontend\node_modules\.vite\." (
    echo [OK] Removing Vite prebundle cache ...
    rmdir /S /Q "%~dp0frontend\node_modules\.vite" >nul 2>nul
)
echo [OK] Stale processes cleared.
echo.

:: ============================================
::   Y30 one-click launcher (dev mode)
::   Y30 now runs as a Tauri desktop shell:
::     shell\      Rust + Tauri, loads y30-host
::     frontend\   React + Vite dev server :5173
::   This script starts Vite first, waits for
::   http://localhost:5173, then cargo runs the
::   shell (debug build loads devUrl :5173).
::   NOTE: ASCII only on purpose - avoids GBK-UTF8
::   mojibake that breaks cmd parsing.
:: ============================================

echo.
echo ============================================
echo   Y30 AI Companion - one-click start (Shell)
echo ============================================
echo.

:: ------- Step 1: Check Rust toolchain -------
where cargo >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Cargo/Rust not found. Please install Rust.
    echo [ERROR] Download: https://rustup.rs/
    pause
    exit /b 1
)
echo [OK] Cargo detected.
echo.

:: ------- Step 2: Check Node.js -------
where node >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Node.js not found. Please install Node.js 18+.
    echo [ERROR] Download: https://nodejs.org/
    pause
    exit /b 1
)
echo [OK] Node.js detected.
echo.

:: ------- Step 3: Check shell and frontend -------
if not exist "shell\Cargo.toml" (
    echo [ERROR] shell\Cargo.toml not found.
    echo [ERROR] Make sure this script sits at the Y30 project root.
    pause
    exit /b 1
)
echo [OK] Found shell\Cargo.toml.

if not exist "frontend\node_modules\" (
    echo [ERROR] frontend\node_modules missing.
    echo [ERROR] Run: npm install --prefix frontend
    pause
    exit /b 1
)
echo [OK] Found frontend deps.
echo.

:: ------- Step 3.5: Clear stale dev server on :5173 -------
:: Ensures EVERY launch boots a FRESH Vite that re-reads source files
:: from disk instead of serving a stale in-memory transform cache left
:: by an old Vite process that survived a previous run (that old process
:: hijacks :5173 and silently serves outdated frontend code forever).
:: A few extra seconds on startup is acceptable for correctness.
:: NOTE: keep this ASCII-only so cmd parsing never breaks on non-ASCII.
echo [STEP] Clearing stale dev server on :5173 ...
powershell -NoProfile -Command "Get-NetTCPConnection -LocalPort 5173 -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }" >nul 2>nul
echo [OK] Port 5173 cleared.
echo.

:: ------- Step 4: Build the host executable -------
echo [STEP] Building Y30-host...
cargo build --manifest-path "%~dp0host\Cargo.toml"
if errorlevel 1 (
    echo [ERROR] Y30-host build failed.
    pause
    exit /b 1
)
echo [OK] Y30-host is ready.

:: Pin the shell to THIS fresh build. resolve_bin() checks Y30_HOST_BIN first,
:: so a stale y30-host.exe copy (e.g. shell\target\debug, .sim-install) can NEVER
:: shadow the one we just built. This is the definitive cure for the recurring
:: "host layer not rebuilt / old binary kept loading" problem.
set "Y30_HOST_BIN=%~dp0host\target\debug\y30-host.exe"
echo [OK] Pinned host -^> %Y30_HOST_BIN%
echo.

:: ------- Step 4.5: Build the frontend into embedded dist -------
:: THE window is launched via "cargo run" -> tauri::generate_context!() ->
:: frontendDist("..\frontend\dist"). It loads the EMBEDDED dist, NOT the Vite
:: dev server (:5173). Vite --force only refreshes the dev-source transform
:: cache; it NEVER touches dist. So without rebuilding dist here, every
:: frontend source edit is invisible to the window -> theme/background
:: persistence "never works". This step guarantees the window always runs the
:: latest frontend code on every launch.
echo [STEP] Building Y30-frontend (embedding latest source into dist)...
call npm --prefix "%~dp0frontend" run build
if errorlevel 1 (
    echo [ERROR] Frontend build failed.
    pause
    exit /b 1
)
echo [OK] Frontend embedded into dist.
echo.

:: ------- Step 5: Start Vite dev server (:5173) -------
:: --force wipes node_modules/.vite prebundle cache and re-bundles deps
:: on every launch, so Vite NEVER reuses cached source transforms from a
:: previous run - it always reads the latest files from disk. Slower start
:: is accepted in exchange for guaranteed-fresh frontend code.
:: Runs minimized in its own window so Vite errors stay visible.
echo [STEP] Starting Vite dev server (--force, no cache) on http://localhost:5173 ...
start "Y30 Vite dev server" /min cmd /c "set TAURI_ENV_DEBUG=true&& cd /d "%~dp0frontend" && npm run dev -- --force"

:: ------- Step 6: Wait until :5173 is ready -------
set "READY="
for /l %%i in (1,1,60) do (
    powershell -NoProfile -Command "try { $r = Invoke-WebRequest -Uri 'http://localhost:5173' -UseBasicParsing -TimeoutSec 1; if ($r.StatusCode -lt 500) { exit 0 } else { exit 1 } } catch { exit 1 }" >nul 2>nul
    if not errorlevel 1 set "READY=1"
    if defined READY goto :ready
    ping -n 2 127.0.0.1 >nul
)
:ready
if not defined READY (
    echo [ERROR] Vite did not become ready on http://localhost:5173.
    echo [ERROR] Check the "Y30 Vite dev server" window for errors, then close it.
    pause
    exit /b 1
)
echo [OK] Vite is ready.
echo.

:: ------- Step 7: Run the desktop shell -------
echo [STEP] Starting Y30 desktop shell (cargo run)...
echo [INFO] The app window will open shortly. Close this window to stop.
echo.

cd /d "%~dp0shell"
call cargo run
set "EXIT_CODE=%errorlevel%"
cd /d "%~dp0"

:: ------- Step 8: Stop the Vite dev server -------
powershell -NoProfile -Command "Get-NetTCPConnection -LocalPort 5173 -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }" >nul 2>nul

echo.
if %EXIT_CODE% EQU 0 (
    echo [OK] App exited normally.
) else (
    echo [WARNING] App exited with code %EXIT_CODE% (non-zero).
    echo [WARNING] Check the console output above for details.
)

echo.
pause
exit /b %EXIT_CODE%
