@echo off
setlocal EnableExtensions DisableDelayedExpansion

rem Install QishuiCookieTool.exe + bridge-main.js into <game>\config\xingyu\bin
rem Usage: drag your game folder (.minecraft or run) onto this .bat, or run it directly.

set "SRC=%~dp0"
set "TARGET=%~1"

if not "%TARGET%"=="" goto have_target

rem --- Auto detect common game directories ---
if exist "%APPDATA%\.minecraft\config" (
    set "TARGET=%APPDATA%\.minecraft"
    goto have_target
)
for /d %%D in ("%USERPROFILE%\Desktop\*") do (
    if exist "%%~D\run\config" set "TARGET=%%~D\run"
)
if not "%TARGET%"=="" goto have_target
if exist "%CD%\config" (
    set "TARGET=%CD%"
    goto have_target
)

echo [QishuiCookieTool] Could not auto-detect the game folder.
echo Drag your game folder onto this script, or type its full path below.
set /p "TARGET=Game folder path: "
if "%TARGET%"=="" exit /b 1

:have_target
rem Strip surrounding quotes if the user dragged a quoted path
set "TARGET=%TARGET:"=%"
set "DEST=%TARGET%\config\xingyu\bin"

if not exist "%SRC%QishuiCookieTool.exe" (
    echo [ERROR] QishuiCookieTool.exe not found next to this script.
    exit /b 2
)
if not exist "%SRC%bridge-main.js" (
    echo [ERROR] bridge-main.js not found next to this script.
    exit /b 3
)

if not exist "%DEST%" mkdir "%DEST%" || (
    echo [ERROR] Cannot create "%DEST%"
    exit /b 4
)

copy /Y "%SRC%QishuiCookieTool.exe" "%DEST%\" >nul || (
    echo [ERROR] Failed to copy QishuiCookieTool.exe
    exit /b 5
)
copy /Y "%SRC%bridge-main.js" "%DEST%\" >nul || (
    echo [ERROR] Failed to copy bridge-main.js
    exit /b 6
)

echo.
echo [OK] Installed into: %DEST%
dir /b "%DEST%\QishuiCookieTool.exe" "%DEST%\bridge-main.js"

where node >nul 2>nul
if errorlevel 1 (
    echo.
    echo [WARNING] Node.js was not found in PATH.
    echo Install Node.js 22+ or put node.exe next to QishuiCookieTool.exe.
)

echo.
pause
exit /b 0
