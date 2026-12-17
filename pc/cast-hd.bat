@echo off
cd /d "%~dp0"
title Beamling - HD (1080p)
python cast.py --mode hd %*
echo.
echo [Beamling 高清模式] stopped.
pause
