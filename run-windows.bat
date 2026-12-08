@echo off
if not exist out mkdir out
if not exist lib mkdir lib
echo Place MySQL Connector/J .jar inside the lib folder.
javac -cp "lib\*" -d out src\lostlink\*.java
if errorlevel 1 pause & exit /b 1
java -Dlostlink.jdbc=true -cp "out;lib\*" lostlink.LostLinkApp
pause
