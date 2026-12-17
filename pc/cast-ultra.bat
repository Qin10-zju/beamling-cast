@echo off
cd /d "%~dp0"
title Beamling - Ultra (1080p 14Mbps)
python cast.py --mode ultra %*
echo.
echo [Beamling 超清模式] stopped.
pause
