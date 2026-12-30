@echo off
rem #
rem # This file is part of DrFTPD, Distributed FTP Daemon.
rem #
rem # DrFTPD is free software; you can redistribute it and/or
rem # modify it under the terms of the GNU General Public License
rem # as published by the Free Software Foundation; either version 2
rem # of the License, or (at your option) any later version.
rem #
rem # DrFTPD is distributed in the hope that it will be useful,
rem # but WITHOUT ANY WARRANTY; without even the implied warranty of
rem # MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
rem # GNU General Public License for more details.
rem #
rem # You should have received a copy of the GNU General Public License
rem # along with DrFTPD; if not, write to the Free Software
rem # Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
rem #

rem Installs the program outside of DrFTPD that a slave can use: MediaInfo (command line). The slave works
rem without it, only the media info of the files on it is missing.
rem
rem With deps.install=true in config\slave.conf, slave.bat runs it at every start (--auto). Or run it by hand:
rem
rem   install-deps.bat             show the command, ask, then run it
rem   install-deps.bat --yes       do not ask, and accept the agreements winget shows
rem   install-deps.bat --dry-run   only show the command
rem   install-deps.bat --auto      for slave.bat: like --yes, but it says nothing when there is nothing to do,
rem                                and tries again a day after a failure at the earliest
rem
rem It uses winget, Chocolatey or Scoop, the first one that is there, and downloads nothing itself. Without
rem deps.install=true DrFTPD never runs it: what to install and to trust is the choice of the admin.
rem
rem Exit codes: 0 MediaInfo works (or --dry-run), 1 it does not, 2 wrong option.

setlocal EnableExtensions DisableDelayedExpansion

set "URL=https://mediaarea.net/en/MediaInfo"
set "INSTALL="
set "YES="
set "AUTO="
set "FAILED=%~dp0logs\install-deps.failed"
set "DRY_RUN="
for %%O in (%*) do call :option "%%~O"
if defined HELP exit /b 0
if defined WRONG exit /b 2

rem The slave uses only this program when the setting is there.
findstr /r /c:"^ *mediainfo\.path *[=:] *[^ ]" "%~dp0config\slave.conf" >nul 2>&1
if errorlevel 1 goto :notset
if defined AUTO exit /b 0
echo NOTE: mediainfo.path is set in config\slave.conf: the slave uses only that program.
:notset

call :find
if defined FOUND (
    if not defined AUTO echo MediaInfo works already: "%FOUND%". Nothing to do.
    exit /b 0
)

if not defined AUTO goto :select
rem A slave that is restarted again and again must not start the package manager each time.
if not exist "%FAILED%" goto :mark
forfiles /p "%~dp0logs" /m install-deps.failed /d -1 >nul 2>&1
if errorlevel 1 exit /b 1
:mark
echo %DATE% %TIME% install-deps.bat --auto (deps.install=true in slave.conf)
echo If it fails it is tried again in a day. To try at the next start, delete logs\install-deps.failed.
if not exist "%~dp0logs" mkdir "%~dp0logs"
type nul > "%FAILED%"

:select
set "NOTE="
where winget >nul 2>&1
if not errorlevel 1 (
    set "INSTALL=winget install --id MediaArea.MediaInfo --exact --source winget"
    if defined YES set "INSTALL=winget install --id MediaArea.MediaInfo --exact --source winget --accept-source-agreements --accept-package-agreements"
    set "NOTE=winget installs it for the current user only. If the slave runs as another user, for example as a service, run this script as that user or set mediainfo.path in config\slave.conf."
    goto :selected
)
where choco >nul 2>&1
if not errorlevel 1 (
    set "INSTALL=choco install mediainfo-cli"
    if defined YES set "INSTALL=choco install mediainfo-cli -y"
    set "NOTE=Chocolatey needs administrator rights."
    goto :selected
)
where scoop >nul 2>&1
if not errorlevel 1 (
    set "INSTALL=scoop install mediainfo"
    set "NOTE=Scoop installs it for the current user only. If the slave runs as another user, run this script as that user or set mediainfo.path in config\slave.conf."
)
:selected
if not defined INSTALL (
    echo ERROR: no known package manager found: winget, choco ^(Chocolatey^) or scoop.
    echo   winget is part of "App Installer" in the Microsoft Store.
    echo   Or install the command line version ^(CLI^) of MediaInfo yourself: %URL%
    echo   and set mediainfo.path in config\slave.conf.
    exit /b 1
)

echo MediaInfo ^(command line^) is missing or does not work. Command to install it:
echo   %INSTALL%
echo %NOTE%
if defined DRY_RUN exit /b 0

if defined YES goto :install
set "ANSWER="
set /p "ANSWER=Run it now? [y/N] "
if /i "%ANSWER%"=="y" goto :install
if /i "%ANSWER%"=="yes" goto :install
echo Nothing was installed.
exit /b 1

:install
call %INSTALL%
if errorlevel 1 (
    echo ERROR: the command failed, see above. Other ways to install MediaInfo: %URL%
    exit /b 1
)
call :find
if defined FOUND (
    if defined AUTO del "%FAILED%"
    echo MediaInfo works: "%FOUND%". A running slave finds it within a minute.
    exit /b 0
)
echo ERROR: the command ended without an error, but no MediaInfo that works was found.
echo   Open a new window and try: mediainfo --version. Then set mediainfo.path in config\slave.conf to it.
exit /b 1

rem Subroutine: read the option %1.
:option
if /i "%~1"=="--yes" set "YES=1" & exit /b 0
if /i "%~1"=="--dry-run" set "DRY_RUN=1" & exit /b 0
if /i "%~1"=="--auto" set "AUTO=1" & set "YES=1" & exit /b 0
if /i "%~1"=="--help" (
    echo Usage: install-deps.bat [--yes] [--dry-run] [--auto]
    echo Installs MediaInfo ^(command line^) with winget, Chocolatey or Scoop.
    set "HELP=1"
    exit /b 0
)
echo ERROR: unknown option %1. Usage: install-deps.bat [--yes] [--dry-run] [--auto]
set "WRONG=1"
exit /b 0

rem Subroutine: set FOUND to the first MediaInfo command line program that works. The new PATH is not known in
rem this window after an installation, so the directories of the package managers are looked at too.
:find
set "FOUND="
for /f "delims=" %%F in ('where mediainfo.exe 2^>nul') do call :try "%%F"
call :try "%LOCALAPPDATA%\Microsoft\WinGet\Links\mediainfo.exe"
for /d %%D in ("%LOCALAPPDATA%\Microsoft\WinGet\Packages\MediaArea.MediaInfo_*") do call :try "%%D\mediainfo.exe"
call :try "%ProgramFiles%\WinGet\Links\mediainfo.exe"
call :try "%ProgramData%\chocolatey\bin\mediainfo.exe"
call :try "%USERPROFILE%\scoop\apps\mediainfo\current\mediainfo.exe"
exit /b 0

rem Subroutine: set FOUND to %1 when it is the command line version. The MediaInfo with a window has the same file
rem name and would open its window, so the type in the file (3 = command line) is read first.
:try
if defined FOUND exit /b 0
if not exist "%~1" exit /b 0
set "CANDIDATE=%~1"
set "TYPE="
for /f %%T in ('powershell -NoProfile -Command "$b=[IO.File]::ReadAllBytes($env:CANDIDATE); $b[[BitConverter]::ToInt32($b,60)+92]" 2^>nul') do set "TYPE=%%T"
if not "%TYPE%"=="3" exit /b 0
"%CANDIDATE%" --version 2>nul | findstr /c:"MediaInfo" >nul && set "FOUND=%CANDIDATE%"
exit /b 0
