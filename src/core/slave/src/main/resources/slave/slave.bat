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

rem #################################################################
rem #
rem # DrFTPD service example:
rem #
rem # https://commons.apache.org/proper/commons-daemon/procrun.html
rem #
rem # or
rem #
rem # see docs (Windows service) - WinSW or procrun
rem #
rem #################################################################

rem JVM options (priority: slave.jvmoptions file > DRFTPD_JVM_OPTS variable > defaults below):
rem  1. If the file slave.jvmoptions exists next to this script, it is passed to java as an
rem     @argfile (one option per line, # starts a comment) INSTEAD of the defaults below.
rem     Upgrades never overwrite it. Copy slave.jvmoptions.dist to start from an example.
rem  2. Else, if the environment variable DRFTPD_JVM_OPTS is set and not empty, its value is
rem     used INSTEAD of the defaults below.
rem  3. Else the defaults below are used.
rem Recommended in a file or variable (not a default, as it changes what happens on OutOfMemoryError):
rem -XX:+ExitOnOutOfMemoryError, so the JVM exits and a service wrapper can restart it.
rem
rem The java used is %JAVA_HOME%\bin\java.exe when it is new enough, else the first java.exe found in the PATH.
rem
rem Error window: if java exits with an error code (or cannot be started), the code is shown and the
rem script waits for a key (pause) so that a double-clicked window does not vanish. A normal exit
rem never pauses. Services, schedulers and scripts disable the pause with: set DRFTPD_NOPAUSE=1
rem (or by starting the script with the argument: nopause).

setlocal EnableExtensions

rem Minimum Java major version, keep in sync with <release> of maven-compiler-plugin in the root pom.xml.
set MIN_JAVA=25

set CLASSPATH=lib/*;build/*
rem Add JVM Options here however you see fit and please check if the max memory Xmx is good enough for your slave.
set JVM_OPTS=-Djdk.tls.acknowledgeCloseNotify=true -Xms1G -Xmx1G -XX:+UseG1GC
set OPTIONS=-Dlog4j.configurationFile=config/log4j2-slave.xml
set PROGRAM=org.drftpd.slave.Slave

if /i "%~1"=="nopause" set DRFTPD_NOPAUSE=1

rem Run from the directory of this script, whatever the current directory is.
cd /d "%~dp0"
if errorlevel 1 (
    echo ERROR: cannot change to the script directory "%~dp0".
    set RC=1
    goto :fail
)

rem Stop when lib and build hold two versions of the same jar, as after copying a new version over an old
rem one: java loads every jar it finds there, so the old version (or a mix of both) would run.
rem Other libraries are not checked: a clean build can hold two versions of some of them.
set "MIXED="
for %%F in (lib\drftpd-*.jar build\drftpd-*.jar lib\lucene-*.jar lib\json-io-*.jar) do call :check_jar "%%F" "%%~nxF"
if not defined MIXED goto :jarsok
echo   Delete all the jars in "%CD%\lib" and "%CD%\build", then copy lib and build of the new
echo   version again ^(and your own plugins, if you have any^). See UPGRADING.txt.
set RC=1
goto :fail
:jarsok

rem Select java: JAVA_HOME first, then the PATH. A JAVA_HOME java that is missing or too old
rem is skipped with a warning when the java of the PATH can be used (older scripts always
rem used the PATH java).
set "JAVA="
set "HOME_WHY="
set "PATH_WHY="
if not defined JAVA_HOME goto :trypath
set "HOME_JAVA=%JAVA_HOME%\bin\java.exe"
if exist "%HOME_JAVA%" goto :checkhome
set "HOME_WHY=has no bin\java.exe"
goto :trypath
:checkhome
set "CHECK_JAVA=%HOME_JAVA%"
call :java_version
if not defined JAVA_MAJOR goto :homeok
if %JAVA_MAJOR% GEQ %MIN_JAVA% goto :homeok
set "HOME_WHY=is Java %JAVA_SPEC%"
goto :trypath
:homeok
set "JAVA=%HOME_JAVA%"
goto :options
:trypath
set "PATH_JAVA="
for %%J in (java.exe) do set "PATH_JAVA=%%~$PATH:J"
if defined PATH_JAVA goto :checkpath
set "PATH_WHY=no java.exe in the PATH"
goto :nojava
:checkpath
set "CHECK_JAVA=%PATH_JAVA%"
call :java_version
if not defined JAVA_MAJOR goto :pathok
if %JAVA_MAJOR% GEQ %MIN_JAVA% goto :pathok
set "PATH_WHY=%PATH_JAVA% is Java %JAVA_SPEC%"
goto :nojava
:pathok
set "JAVA=%PATH_JAVA%"
if defined HOME_WHY echo WARNING: JAVA_HOME ^(%JAVA_HOME%^) %HOME_WHY%, using "%JAVA%" ^(Java %JAVA_SPEC%^) from the PATH instead.
goto :options
:nojava
echo ERROR: no usable java found, Java %MIN_JAVA% or newer is required.
if defined HOME_WHY echo   JAVA_HOME ^(%JAVA_HOME%^) %HOME_WHY%
echo   PATH: %PATH_WHY%
echo   Install Java %MIN_JAVA% or newer, or set JAVA_HOME to it.
set RC=1
goto :fail

rem Select the JVM options
:options
set "JVM_ARGS=%JVM_OPTS%"
if defined DRFTPD_JVM_OPTS set "JVM_ARGS=%DRFTPD_JVM_OPTS%"
if exist "slave.jvmoptions" set "JVM_ARGS=@slave.jvmoptions"

rem deps.install=true: install MediaInfo when it is missing. In the background, so that the slave does not wait
rem for it, and with nothing to ask: see logs\install-deps.log.
if not exist install-deps.bat goto :start
findstr /r /c:"^ *deps\.install *[=:] *true" config\slave.conf >nul 2>&1
if errorlevel 1 goto :start
if not exist logs mkdir logs
start "" /b cmd /c ".\install-deps.bat --auto <nul >>logs\install-deps.log 2>&1"

:start
"%JAVA%" %JVM_ARGS% -classpath "%CLASSPATH%" %OPTIONS% %PROGRAM%
set RC=%ERRORLEVEL%
if "%RC%"=="0" exit /b 0

:fail
echo.
echo DrFTPD slave stopped with error code %RC%.
if not defined DRFTPD_NOPAUSE pause
exit /b %RC%

rem Subroutine: read the version of %CHECK_JAVA%, sets JAVA_SPEC and JAVA_MAJOR (empty when it cannot be read).
:java_version
set "JAVA_SPEC="
set "JAVA_MAJOR="
set "JAVA_MINOR="
for /f "tokens=1,2 delims== " %%A in ('"%CHECK_JAVA%" -XshowSettings:properties -version 2^>^&1') do if "%%A"=="java.specification.version" set "JAVA_SPEC=%%B"
if not defined JAVA_SPEC exit /b 0
for /f "tokens=1,2 delims=. " %%A in ("%JAVA_SPEC%") do (
    set "JAVA_MAJOR=%%A"
    set "JAVA_MINOR=%%B"
)
rem Old scheme: 1.8 is Java 8
if "%JAVA_MAJOR%"=="1" set "JAVA_MAJOR=%JAVA_MINOR%"
echo %JAVA_MAJOR%| findstr /r "^[0-9][0-9]*$" >nul
if errorlevel 1 set "JAVA_MAJOR="
exit /b 0

rem Subroutine: report the jar %1 (file name %2) when a jar of the same name with another version was seen.
:check_jar
set "BASE=%~2"
for %%D in (0 1 2 3 4 5 6 7 8 9) do call set "BASE=%%BASE:-%%D=/%%"
for /f "delims=/" %%B in ("%BASE%") do set "BASE=%%B"
if not defined JAR_%BASE% (
    set "JAR_%BASE%=%~2"
    set "FILE_%BASE%=%~1"
    exit /b 0
)
call set "FIRST=%%JAR_%BASE%%%"
if /i "%FIRST%"=="%~2" exit /b 0
if not defined MIXED echo ERROR: lib and build hold jars of two versions, probably an upgrade copied over the old version:
set MIXED=1
call echo   %%FILE_%BASE%%%
echo   %~1
exit /b 0
