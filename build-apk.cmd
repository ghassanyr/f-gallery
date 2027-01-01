@echo off
rem Tests the app and builds f-gallery.apk in this folder.
setlocal
cd /d "%~dp0"

rem The JDK set up for f-maps comes first: JAVA_HOME may point to an older Java.
if exist "%USERPROFILE%\android-build\jdk\bin\java.exe" set "JAVA_HOME=%USERPROFILE%\android-build\jdk"
if not defined JAVA_HOME (
    echo No JDK found. Set JAVA_HOME to JDK 17 or newer.
    exit /b 1
)

call .\gradlew.bat testDebugUnitTest assembleRelease --console=plain || goto failed
copy /y app\build\outputs\apk\release\app-release.apk f-gallery.apk >nul || goto failed

echo.
echo Done: %CD%\f-gallery.apk
exit /b 0

:failed
echo.
echo FAILED. f-gallery.apk was not updated.
exit /b 1
