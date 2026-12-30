@echo off
rem y700-pilot ? Gradle ?????javac + aapt2 + d8 + zipalign + apksigner
rem ???build.bat   ??? out\y700-pilot.apk???? stdout ? BUILD_OK?
setlocal
set JAVA_HOME=D:\dev\tools\jdk17
set SDK=D:\dev\tools\android-sdk
set BT=%SDK%\build-tools\35.0.0
set AJ=%SDK%\platforms\android-35\android.jar
set ROOT=%~dp0
set KS=%ROOT%build\debug.keystore
set OUT=%ROOT%out

cd /d "%ROOT%"
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%\classes" "%OUT%\dex" "%OUT%\gen" "%OUT%\res_comp"

if not exist "%KS%" (
  if not exist "%ROOT%build" mkdir "%ROOT%build"
  "%JAVA_HOME%\bin\keytool.exe" -genkeypair -keystore "%KS%" -alias androiddebugkey -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Y700Pilot,O=Y700,C=CN"
  if errorlevel 1 goto :fail
)

"%BT%\aapt2.exe" compile --dir "app\res" -o "%OUT%\res_comp\compiled.zip"
if errorlevel 1 goto :fail

"%BT%\aapt2.exe" link -o "%OUT%\base.apk" -I "%AJ%" --manifest "app\AndroidManifest.xml" -A "app\assets" --java "%OUT%\gen" --min-sdk-version 29 --target-sdk-version 35 "%OUT%\res_comp\compiled.zip"
if errorlevel 1 goto :fail

dir /s /b "src\com\y700\pilot\*.java" > "%OUT%\sources.txt"
"%JAVA_HOME%\bin\javac.exe" -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options -classpath "%AJ%" -d "%OUT%\classes" @"%OUT%\sources.txt" "%OUT%\gen\com\y700\pilot\R.java"
if errorlevel 1 goto :fail

"%JAVA_HOME%\bin\jar.exe" cf "%OUT%\classes.jar" -C "%OUT%\classes" .
if errorlevel 1 goto :fail

call "%BT%\d8.bat" --lib "%AJ%" --min-api 29 --output "%OUT%\dex" "%OUT%\classes.jar"
if errorlevel 1 goto :fail

"%JAVA_HOME%\bin\jar.exe" -uf "%OUT%\base.apk" -C "%OUT%\dex" classes.dex
if errorlevel 1 goto :fail

"%BT%\zipalign.exe" -f 4 "%OUT%\base.apk" "%OUT%\aligned.apk"
if errorlevel 1 goto :fail

call "%BT%\apksigner.bat" sign --ks "%KS%" --ks-pass pass:android --key-pass pass:android --out "%OUT%\y700-pilot.apk" "%OUT%\aligned.apk"
if errorlevel 1 goto :fail

echo BUILD_OK %OUT%\y700-pilot.apk
goto :eof
:fail
echo BUILD_FAIL
exit /b 1