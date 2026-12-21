@echo off
rem Compila MidiNewlineFixer.jar (Java 8+) e, se disponibile jpackage (JDK 17+), dist\MidiNewlineFixer\MidiNewlineFixer.exe
cd /d "%~dp0"
if exist build rmdir /s /q build
mkdir build\classes
javac -encoding UTF-8 --release 8 -d build\classes *.java || exit /b 1
if exist assets\icon-16.png (
    mkdir build\classes\assets
    copy /y assets\icon-*.png build\classes\assets\ >nul
)
jar cfe MidiNewlineFixer.jar MidiNewlineFixer -C build\classes . || exit /b 1
rmdir /s /q build
echo MidiNewlineFixer.jar compilato.

where jpackage >nul 2>&1
if errorlevel 1 (
    echo jpackage non trovato nel PATH: salto la creazione dell'exe Windows.
    exit /b 0
)

if exist dist rmdir /s /q dist
mkdir build\input
copy /y MidiNewlineFixer.jar build\input\ >nul
set ICON_OPT=
if exist assets\icon.ico set ICON_OPT=--icon assets\icon.ico
jpackage --type app-image ^
    --name MidiNewlineFixer ^
    --app-version 1.0.0 ^
    --input build\input ^
    --main-jar MidiNewlineFixer.jar ^
    --main-class MidiNewlineFixer ^
    --dest dist ^
    %ICON_OPT% ^
    --add-modules java.desktop || exit /b 1
rmdir /s /q build
echo dist\MidiNewlineFixer\MidiNewlineFixer.exe compilato.
