@echo off
rem Builds "Transcribe Helper.exe" next to server.js with the C# compiler that ships with Windows (.NET Framework 4.8).
rem It must stay in that folder: it runs server.js from its own directory.
cd /d "%~dp0"
"%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:winexe /optimize+ ^
  /out:"..\Transcribe Helper.exe" /r:System.Windows.Forms.dll /r:System.Drawing.dll TranscribeHelper.cs
