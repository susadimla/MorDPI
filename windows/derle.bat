@echo off
rem Kaynaktan MorDPI.exe uretir. Ek kurulum gerekmez, Windows'un kendi derleyicisini kullanir.
setlocal
cd /d "%~dp0"
set FW=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319
"%FW%\csc.exe" /nologo /target:winexe /platform:anycpu /optimize+ /codepage:65001 /out:MorDPI.exe ^
  /win32icon:src\mordpi.ico /win32manifest:src\app.manifest /resource:src\MainWindow.xaml,MainWindow.xaml ^
  /r:"%FW%\WPF\PresentationFramework.dll" /r:"%FW%\WPF\PresentationCore.dll" /r:"%FW%\WPF\WindowsBase.dll" ^
  /r:"%FW%\System.Xaml.dll" /r:"%FW%\System.Net.Http.dll" /r:System.Windows.Forms.dll /r:System.Drawing.dll ^
  src\*.cs
if errorlevel 1 (echo Derleme basarisiz. & exit /b 1)
echo MorDPI.exe hazir.
