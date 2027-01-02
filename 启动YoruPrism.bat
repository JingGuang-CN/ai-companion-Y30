@echo off
setlocal
chcp 65001 >nul
title YoruPrism Legacy Desktop
cd /d "%~dp0"

set "YORUPRISM_DATA_DIR=%~dp0.yoruprism-data"
set "YORUPRISM_HOST_BIN=%~dp0host\target\debug\yoruprism-host.exe"

where cargo >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Install the Rust toolchain and native build tools.
    exit /b 1
)
where node >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Install Node.js and npm.
    exit /b 1
)
if not exist "%~dp0frontend\node_modules\" (
    echo [ERROR] Run: npm ci --prefix frontend
    exit /b 1
)

:: The shell embeds frontend/dist; no Vite server is needed for this launcher.
echo [STEP] Building the legacy host...
cargo build --manifest-path "%~dp0host\Cargo.toml" --locked
if errorlevel 1 exit /b 1

echo [STEP] Building the embedded renderer...
call npm --prefix "%~dp0frontend" run build
if errorlevel 1 exit /b 1

echo [STEP] Starting the Tauri shell...
cargo run --manifest-path "%~dp0shell\Cargo.toml" --locked
exit /b %errorlevel%
