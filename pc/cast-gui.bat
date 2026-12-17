@echo off
cd /d "%~dp0"
where pythonw >nul 2>nul
if %errorlevel%==0 (
  start "" pythonw "%~dp0cast_gui.py"
  exit /b
)
where python >nul 2>nul
if %errorlevel%==0 (
  start "" python "%~dp0cast_gui.py"
  exit /b
)
echo Python 3 (with tkinter) is required. Please install Python 3 and retry.
pause
