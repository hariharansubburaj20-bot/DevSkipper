@echo off
setlocal
title DevSkipper - Trading demo
pushd "%~dp0examples\trading" || exit /b 1
set "PATH=%~dp0;%PATH%"
"%~dp0DevSkipper.exe" init
"%~dp0DevSkipper.exe" plan trade-service
echo.
echo You are in the trading example. This preview has not started any containers.
echo.
echo   devskipper doctor
echo   devskipper up trade-service
echo   devskipper status
echo   devskipper logs trade-service --tail 10
echo   devskipper down trade-service
echo.
echo Type exit to close this window.
"%ComSpec%" /D /K
popd
endlocal
