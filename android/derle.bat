@echo off
rem Kaynaktan MorDPI.apk uretir. Gerekenler: Android SDK (platform 36 ve build-tools) ile JDK 17 veya ustu.
setlocal enabledelayedexpansion
cd /d "%~dp0"
if not defined ANDROID_HOME for %%D in ("%ProgramFiles(x86)%\Android\android-sdk" "%LOCALAPPDATA%\Android\Sdk") do if exist "%%~D\platforms\android-36\android.jar" set "ANDROID_HOME=%%~D"
if not defined JAVA_HOME for /d %%D in ("%ProgramFiles%\Android\openjdk\*" "%ProgramFiles%\Eclipse Adoptium\jdk*" "%ProgramFiles%\Java\jdk*") do if exist "%%~D\bin\javac.exe" set "JAVA_HOME=%%~D"
if not defined ANDROID_HOME (echo Android SDK bulunamadi. ANDROID_HOME degiskenini ayarla. & exit /b 1)
if not defined JAVA_HOME (echo JDK bulunamadi. JAVA_HOME degiskenini ayarla. & exit /b 1)
for /d %%D in ("%ANDROID_HOME%\build-tools\*") do set "BT=%%~D"
set "JAR=%ANDROID_HOME%\platforms\android-36\android.jar"
set "PATH=%JAVA_HOME%\bin;%PATH%"

if exist build rmdir /s /q build
mkdir build\gen build\classes build\dex || exit /b 1
"%BT%\aapt2.exe" compile --dir res -o build\res.zip || goto :hata
"%BT%\aapt2.exe" link -I "%JAR%" --manifest AndroidManifest.xml --java build\gen --min-sdk-version 29 --target-sdk-version 36 -o build\base.apk build\res.zip || goto :hata
javac -encoding UTF-8 -Xlint:-options -Xlint:-deprecation -nowarn --release 17 -classpath "%JAR%" -d build\classes java\tr\mordpi\*.java build\gen\tr\mordpi\R.java || goto :hata
jar --create --file build\classes.jar -C build\classes . || goto :hata
call "%BT%\d8.bat" --release --lib "%JAR%" --min-api 29 --output build\dex build\classes.jar || goto :hata
jar --update --file build\base.apk -C build\dex classes.dex || goto :hata
"%BT%\zipalign.exe" -f -p 4 build\base.apk build\hizali.apk || goto :hata

rem Imza anahtari ilk derlemede olusur. Guncelleme kurabilmek icin ayni anahtar gerekir; dosyayi sakla, paylasma.
if not exist mordpi.keystore keytool -genkeypair -keystore mordpi.keystore -storepass mordpi-yerel -alias mordpi -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=MorDPI" || goto :hata
call "%BT%\apksigner.bat" sign --ks mordpi.keystore --ks-pass pass:mordpi-yerel --out MorDPI.apk build\hizali.apk || goto :hata
if exist MorDPI.apk.idsig del MorDPI.apk.idsig
rmdir /s /q build
echo MorDPI.apk hazir.
exit /b 0
:hata
echo Derleme basarisiz.
exit /b 1