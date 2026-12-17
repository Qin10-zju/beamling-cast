@echo off
cd /d "%~dp0"
title Beamling - Low Latency (720p)
python cast.py --mode latency %*
echo.
echo [Beamling 低延迟模式] stopped.
pause
