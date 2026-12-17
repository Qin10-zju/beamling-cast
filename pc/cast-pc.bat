@echo off
cd /d "%~dp0"
title Beamling PC to Projector
python cast.py --mode hd %*
echo.
echo [Beamling PC] stopped.
pause
