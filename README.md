# Theta Remote

Android-Fernbedienung für RICOH THETA S / SC (Open Spherical Camera API v2.0 / v2.1, automatisch erkannt).

Funktionen: Foto auslösen, Video starten/stoppen, Live-Vorschau (Fotomodus), Dateien auflisten und
nach `Bilder/Theta` bzw. `Filme/Theta` herunterladen.

## Benutzung
1. Kamera einschalten, WLAN-Taste drücken.
2. Handy mit dem WLAN `THETAXS12345678.OSC` verbinden (Passwort = die Ziffern, hier `12345678`).
   Die Frage von Android „Kein Internet – trotzdem verbunden bleiben?“ mit Ja beantworten.
3. App öffnen – verbindet automatisch (sonst „Verbinden“).

## Bauen
    $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
    .\gradlew.bat assembleDebug
APK: `app/build/outputs/apk/debug/app-debug.apk`

Hinweis: Theta S und SC speichern Videos als Dual-Fisheye; zum Zusammenfügen („Stitching“)
die RICOH-Desktop-App verwenden. Fotos werden schon in der Kamera zusammengefügt.

## Lizenz

MIT – siehe [LICENSE](LICENSE).
