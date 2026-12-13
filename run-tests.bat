@echo off
rem Compiles LostLink + the automated tests into out-test and runs them. No MySQL server needed.
if exist out-test rmdir /s /q out-test
mkdir out-test\app
mkdir out-test\test
javac -d out-test\app src\lostlink\*.java
if errorlevel 1 pause & exit /b 1
javac -cp out-test\app -d out-test\test test\lostlink\*.java test\com\mysql\cj\jdbc\Driver.java
if errorlevel 1 pause & exit /b 1
java -cp "out-test\app;out-test\test" lostlink.LostLinkTests lostlink-data.ser
pause
