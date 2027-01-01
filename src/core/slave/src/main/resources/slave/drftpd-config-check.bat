@echo off
rem #
rem # This file is part of DrFTPD, Distributed FTP Daemon.
rem #
rem # DrFTPD is free software; you can redistribute it and/or
rem # modify it under the terms of the GNU General Public License
rem # as published by the Free Software Foundation; either version 3
rem # of the License, or (at your option) any later version.
rem #
rem # DrFTPD is distributed in the hope that it will be useful,
rem # but WITHOUT ANY WARRANTY; without even the implied warranty of
rem # MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
rem # GNU General Public License for more details.
rem #
rem # You should have received a copy of the GNU General Public License
rem # along with DrFTPD.  If not, see <https://www.gnu.org/licenses/>.

rem Compares your own configuration files with the .dist files of the installed version, and lists the commands
rem and settings that yours miss. Run it after an upgrade, before the start. Reads only, changes nothing.
rem Usage: drftpd-config-check.bat [config directory]
rem See "Settings missing after an upgrade" in UPGRADING.txt.

setlocal EnableExtensions
rem relative paths are meant from the current directory, java runs in the directory of this script
set "ARGS="
if not "%~1"=="" call :add "%~f1"
cd /d "%~dp0"

set "JAVA=java"
if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -classpath "lib/*;build/*" org.drftpd.common.util.ConfigUpgradeCheck %ARGS%
exit /b %ERRORLEVEL%

rem Subroutine: append the path %1 to ARGS. A backslash before the closing quote would take the quote away.
:add
set "ARG=%~1"
if "%ARG:~-1%"=="\" set "ARG=%ARG%."
set ARGS=%ARGS% "%ARG%"
exit /b 0
