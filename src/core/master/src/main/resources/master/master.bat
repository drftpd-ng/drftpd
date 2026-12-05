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

rem ###############################################################################
rem #
rem # DrFTPD service example:
rem #
rem # Wrapper like: https://commons.apache.org/proper/commons-daemon/procrun.html
rem #
rem # or
rem #
rem # see docs (Windows service) - WinSW or procrun
rem #
rem ###############################################################################

rem JVM options (priority: master.jvmoptions file > DRFTPD_JVM_OPTS variable > defaults below):
rem  1. If the file master.jvmoptions exists next to this script, it is passed to java as an
rem     @argfile (one option per line, # starts a comment) INSTEAD of the defaults below.
rem     Upgrades never overwrite it. Copy master.jvmoptions.dist to start from an example.
rem  2. Else, if the environment variable DRFTPD_JVM_OPTS is set and not empty, its value is
rem     used INSTEAD of the defaults below.
rem  3. Else the defaults below are used.
rem Recommended in a file or variable (not a default, as it changes what happens on OutOfMemoryError):
rem -XX:+ExitOnOutOfMemoryError, so the JVM exits and a service wrapper can restart it.
rem
rem The java used is %JAVA_HOME%\bin\java.exe when it exists, else the first java.exe found in the PATH.
rem
rem Error window: if java exits with an error code (or cannot be started), the code is shown and the
rem script waits for a key (pause) so that a double-clicked window does not vanish. A normal exit
rem never pauses. Services, schedulers and scripts disable the pause with: set DRFTPD_NOPAUSE=1
rem (or by starting the script with the argument: nopause).

setlocal EnableExtensions

rem Minimum Java major version, keep in sync with maven.compiler.release in the root pom.xml.
set MIN_JAVA=17

set CLASSPATH=lib/*;build/*
rem Add JVM Options here however you see fit and please check if the max memory Xmx is good enough for your master.
set JVM_OPTS=-Djdk.tls.acknowledgeCloseNotify=true -Xms3G -Xmx3G -XX:+UseG1GC
rem Optional: -Dbytes.maxunit=M caps the largest unit used when formatting sizes (K, M, G, T, P or E).
rem It is global: it affects IRC announcements and FTP replies. Default: no cap (e.g. 50.0GB).
set OPTIONS=-Dlog4j.configurationFile=config/log4j2-master.xml
set PROGRAM=org.drftpd.master.Master

if /i "%~1"=="nopause" set DRFTPD_NOPAUSE=1

rem Run from the directory of this script, whatever the current directory is.
cd /d "%~dp0"
if errorlevel 1 (
    echo ERROR: cannot change to the script directory "%~dp0".
    set RC=1
    goto :fail
)

rem Select java
set "JAVA="
if not defined JAVA_HOME goto :usepath
if exist "%JAVA_HOME%\bin\java.exe" goto :usehome
echo WARNING: JAVA_HOME ^(%JAVA_HOME%^) has no bin\java.exe, using java from the PATH.
goto :usepath
:usehome
set "JAVA=%JAVA_HOME%\bin\java.exe"
goto :havejava
:usepath
for %%J in (java.exe) do set "JAVA=%%~$PATH:J"
:havejava
if defined JAVA goto :checkversion
echo ERROR: java not found. Install Java %MIN_JAVA% or newer, or set JAVA_HOME.
set RC=1
goto :fail

rem Check the java version (best effort: if it cannot be read, carry on)
:checkversion
set "JAVA_SPEC="
for /f "tokens=1,2 delims== " %%A in ('"%JAVA%" -XshowSettings:properties -version 2^>^&1') do if "%%A"=="java.specification.version" set "JAVA_SPEC=%%B"
if not defined JAVA_SPEC goto :options
set "JAVA_MAJOR="
set "JAVA_MINOR="
for /f "tokens=1,2 delims=. " %%A in ("%JAVA_SPEC%") do (
    set "JAVA_MAJOR=%%A"
    set "JAVA_MINOR=%%B"
)
rem Old scheme: 1.8 is Java 8
if "%JAVA_MAJOR%"=="1" set "JAVA_MAJOR=%JAVA_MINOR%"
echo %JAVA_MAJOR%| findstr /r "^[0-9][0-9]*$" >nul
if errorlevel 1 goto :options
if %JAVA_MAJOR% LSS %MIN_JAVA% (
    echo ERROR: Java %MIN_JAVA% or newer is required, but "%JAVA%" is version %JAVA_SPEC%.
    set RC=1
    goto :fail
)

rem Select the JVM options
:options
set "JVM_ARGS=%JVM_OPTS%"
if defined DRFTPD_JVM_OPTS set "JVM_ARGS=%DRFTPD_JVM_OPTS%"
if exist "master.jvmoptions" set "JVM_ARGS=@master.jvmoptions"

"%JAVA%" %JVM_ARGS% -classpath "%CLASSPATH%" %OPTIONS% %PROGRAM%
set RC=%ERRORLEVEL%
if "%RC%"=="0" exit /b 0

:fail
echo.
echo DrFTPD master stopped with error code %RC%.
if not defined DRFTPD_NOPAUSE pause
exit /b %RC%
