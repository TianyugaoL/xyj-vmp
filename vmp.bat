@echo off
setlocal
rem A Java 8 home can shadow a current JDK on PATH. Only change this process.
if defined JAVA_HOME if exist "%JAVA_HOME%\jre\lib\rt.jar" set "JAVA_HOME="
if defined JAVA_HOME if exist "%JAVA_HOME%\lib\rt.jar" set "JAVA_HOME="
if not exist "%~dp0build\install\vmp\bin\vmp.bat" (
    echo Run gradlew.bat installDist with JDK 17 first. 1>&2
    exit /b 1
)
"%~dp0build\install\vmp\bin\vmp.bat" %*
