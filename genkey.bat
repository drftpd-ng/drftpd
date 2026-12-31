@echo off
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
rem
rem Creates the keystore (drftpd.key) used for TLS in the current directory, and exports its
rem public certificate to drftpd.pem. drftpd.key is private: keep it on this machine only.
rem The keystore password is random unless -p is given, and is never written to a file:
rem it is printed once at the end together with the lines to put in the config files.
rem
rem Usage: genkey.bat [-p password] [-n hostname] [-d days] [-f]
rem   -p password   use this keystore password instead of a random one
rem                 (-p drftpd gives the old behaviour: password "drftpd").
rem                 Use letters and digits only, cmd.exe mangles characters like & ^ % ! "
rem   -n hostname   add DNS:hostname as Subject Alternative Name (IP:address when an
rem                 IP address is given)
rem   -d days       validity in days (default 365)
rem   -f            replace an existing drftpd.key (the old one is kept if keytool fails)
rem                 drftpd.pem is always rewritten from drftpd.key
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

rem An IP address must be an IP entry of the certificate: a DNS entry never matches an address
set "SANTYPE=dns"
if "%SAN%"=="" goto santypeok
if not "%SAN::=%"=="%SAN%" set "SANTYPE=ip"
echo(%SAN%| findstr /r "^[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*$" >nul
if not errorlevel 1 set "SANTYPE=ip"
:santypeok

if "%SAN%"=="" (
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd -dname CN=drftpd -keypass:env DRFTPD_KEYPASS -keystore "%TMPKEY%" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity %DAYS%
) else (
    keytool -genkeypair -keyalg EC -groupname secp384r1 -sigalg SHA384withECDSA -alias drftpd -dname CN=drftpd -ext "SAN=%SANTYPE%:%SAN%" -keypass:env DRFTPD_KEYPASS -keystore "%TMPKEY%" -storetype pkcs12 -storepass:env DRFTPD_KEYPASS -validity %DAYS%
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
rem Export the public certificate (drftpd.pem) so it can be given to other machines or pinned.
rem It is exported from the new key before that key replaces drftpd.key, so a failure here leaves both
rem files as they were and no password is lost. drftpd.pem is always rewritten from the new key.
set "TMPPEM=drftpd.pem.new.%RANDOM%%RANDOM%"
if exist "%TMPPEM%" del /f /q "%TMPPEM%"
keytool -exportcert -rfc -alias drftpd -keystore "%TMPKEY%" -storepass:env DRFTPD_KEYPASS -file "%TMPPEM%" >nul 2>&1
if errorlevel 1 goto pemfail
if not exist "%TMPPEM%" goto pemfail
rem The new key holds the private key: drop the permissions inherited from the directory (often readable
rem by all local users) and give full control only to the current user and to SYSTEM, so that DrFTPD
rem still starts when it runs as a service under the LocalSystem account. *S-1-5-18 is SYSTEM whatever
rem the language of Windows. drftpd.pem is public and keeps the permissions of the directory.
rem It is done before the move so that drftpd.key never has the inherited permissions; a move on
rem the same volume keeps the ACL.
icacls "%TMPKEY%" /inheritance:r /grant:r "%USERDOMAIN%\%USERNAME%:F" /grant:r "*S-1-5-18:F" >nul 2>&1
if errorlevel 1 (
    echo Warning: could not restrict the permissions of drftpd.key, make sure only the account that runs DrFTPD can read it 1>&2
)
move /y "%TMPKEY%" drftpd.key >nul
if errorlevel 1 (
    if exist "%TMPKEY%" del /f /q "%TMPKEY%"
    if exist "%TMPPEM%" del /f /q "%TMPPEM%"
    echo Error: could not write drftpd.key 1>&2
    exit /b 1
)
move /y "%TMPPEM%" drftpd.pem >nul
if errorlevel 1 (
    if exist "%TMPPEM%" del /f /q "%TMPPEM%"
    echo Warning: drftpd.key was written but drftpd.pem could not be ^(export it with: keytool -exportcert -rfc -alias drftpd -keystore drftpd.key -file drftpd.pem^) 1>&2
)
set "FP="
keytool -J-Duser.language=en -J-Duser.country=US -printcert -file drftpd.pem > "%TMPPEM%.txt" 2>nul
if exist "%TMPPEM%.txt" (
    for /f "tokens=2" %%F in ('findstr /c:"SHA256:" "%TMPPEM%.txt"') do if not defined FP set "FP=%%F"
    del /f /q "%TMPPEM%.txt"
)
if not defined FP set "FP=<fingerprint>"
goto pemok
:pemfail
if exist "%TMPPEM%" del /f /q "%TMPPEM%"
if exist "%TMPKEY%" del /f /q "%TMPKEY%"
echo Error: the certificate could not be exported, drftpd.key and drftpd.pem were not created or changed 1>&2
exit /b 1
:pemok

echo.
echo Created %CD%\drftpd.key ^(PRIVATE: keep it on this machine only, never copy it to another machine^).
echo Created %CD%\drftpd.pem ^(the public certificate, safe to copy^).
echo SHA-256 fingerprint: %FP%
if "%RANDOMPW%"=="1" echo The password was generated at random and is NOT stored anywhere else. Note it down now.
echo.
echo Every machine ^(master and each slave^) should have its own drftpd.key, made by running this script on it.
echo.
echo On the MASTER: copy drftpd.pem to each slave as config\master.pem, and in each slave's config\slave.conf set:
echo master.ssl.verification_mode=certificate
echo master.ssl.certificate_authorities.1=config/master.pem
echo.
echo On a SLAVE ^(run this script on the slave itself^): pin its certificate on the master with:
echo SITE SLAVE ^<slavename^> SET fingerprint SHA256:%FP%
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
echo ^(Use the master.conf lines on the master and the slave.conf lines on a slave, each with its own password.^)
endlocal
