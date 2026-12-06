@echo off
rem Creates the keystore (drftpd.key) used for TLS in the current directory.
rem The keystore password is random unless -p is given, and is never written to a file:
rem it is printed once at the end together with the lines to put in the config files.
rem
rem Usage: genkey.bat [-p password] [-n hostname] [-d days] [-f]
rem   -p password   use this keystore password instead of a random one
rem                 (-p drftpd gives the old behaviour: password "drftpd").
rem                 Use letters and digits only, cmd.exe mangles characters like & ^ % ! "
rem   -n hostname   add DNS:hostname as Subject Alternative Name
rem   -d days       validity in days (default 365)
rem   -f            replace an existing drftpd.key (the old one is kept if keytool fails)
rem Unlike genkey.sh this script never passed extra keytool options on, use -d for the validity.
setlocal

set "PW="
set "SAN="
set "DAYS=365"
set "FORCE=0"
set "RANDOMPW=0"

:parse
if "%~1"=="" goto parsed
if /i "%~1"=="-p" ( set "PW=%~2" & shift & shift & goto parse )
if /i "%~1"=="-n" ( set "SAN=%~2" & shift & shift & goto parse )
if /i "%~1"=="-d" ( set "DAYS=%~2" & shift & shift & goto parse )
if /i "%~1"=="-f" ( set "FORCE=1" & shift & goto parse )
echo Usage: %~nx0 [-p password] [-n hostname] [-d days] [-f] 1>&2
exit /b 2

:parsed
echo(%DAYS%| findstr /r "^[0-9][0-9]*$" >nul
if errorlevel 1 (
    echo Error: -d expects a number of days 1>&2
    exit /b 2
)

where keytool >nul 2>nul
if errorlevel 1 (
    echo Error: keytool not found, install a JDK and make sure it is on the PATH 1>&2
    exit /b 1
)

if exist drftpd.key (
    if "%FORCE%"=="0" (
        echo Error: drftpd.key already exists in %CD%, refusing to overwrite it ^(use -f to replace it^) 1>&2
        exit /b 1
    )
)

if "%PW%"=="" (
    where powershell >nul 2>nul
    if errorlevel 1 (
        echo Error: PowerShell is needed to generate a random password, use -p ^<password^> instead 1>&2
        exit /b 1
    )
    for /f "usebackq delims=" %%P in (`powershell -NoProfile -Command "$c='ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789'.ToCharArray(); $r=[System.Security.Cryptography.RandomNumberGenerator]::Create(); $b=New-Object byte[] 1; $s=''; while($s.Length -lt 24){ $r.GetBytes($b); if($b[0] -lt 256-(256 %% $c.Length)){ $s+=$c[$b[0] %% $c.Length] } }; $s"`) do set "PW=%%P"
    set "RANDOMPW=1"
)
if "%PW%"=="" (
    echo Error: could not generate a random password, use -p ^<password^> 1>&2
    exit /b 1
)
if not "%PW:~5,1%"=="" goto pwok
echo Error: the keystore password must have at least 6 characters 1>&2
exit /b 2
:pwok

rem The new key is created next to the old one and only moved over it when keytool succeeded,
rem so a failure with -f leaves the existing drftpd.key alone.
set "TMPKEY=drftpd.key.new.%RANDOM%%RANDOM%"
if exist "%TMPKEY%" del /f /q "%TMPKEY%"

rem The password is handed to keytool through the environment, not on the command line.
set "DRFTPD_KEYPASS=%PW%"

if "%SAN%"=="" (
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd -dname CN=drftpd -keypass:env DRFTPD_KEYPASS -keystore "%TMPKEY%" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity %DAYS%
) else (
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd -dname CN=drftpd -ext "SAN=dns:%SAN%" -keypass:env DRFTPD_KEYPASS -keystore "%TMPKEY%" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity %DAYS%
)
if errorlevel 1 (
    if exist "%TMPKEY%" del /f /q "%TMPKEY%"
    echo Error: keytool failed, drftpd.key was not created or changed 1>&2
    exit /b 1
)
if not exist "%TMPKEY%" (
    echo Error: keytool failed, drftpd.key was not created or changed 1>&2
    exit /b 1
)
move /y "%TMPKEY%" drftpd.key >nul
if errorlevel 1 (
    if exist "%TMPKEY%" del /f /q "%TMPKEY%"
    echo Error: could not write drftpd.key 1>&2
    exit /b 1
)

echo.
echo Created %CD%\drftpd.key ^(copy it to the config folder of the master and the slaves^).
if "%RANDOMPW%"=="1" echo The password was generated at random and is NOT stored anywhere else. Note it down now.
echo.
echo In config\master.conf ADD:
echo ssl.keystore.password=%PW%
echo and SET ^(replace the existing value of^):
echo slavemanager.ssl.keystore.password=%PW%
echo.
echo In config\slave.conf ADD:
echo ssl.keystore.password=%PW%
echo and SET ^(replace the existing value of^):
echo master.ssl.keystore.password=%PW%
echo.
echo Running this on a slave to give it its own key ^(needed to pin slave certificates^)?
echo Then only the slave.conf lines apply on that slave; the master keeps its own key.
endlocal
