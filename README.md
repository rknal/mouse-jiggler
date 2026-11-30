# Mouse Jiggler

Android-App, die dein Handy per Bluetooth als **Maus** an einen Computer hängt und in einstellbaren Abständen kleine Mausbewegungen sendet, damit der Rechner nicht in den Standby geht. Auf dem Computer ist keine Software nötig. Er sieht nur eine normale Bluetooth-Maus.

## Funktionen

- Verbindung per **Bluetooth HID** (Handy erscheint als „Mouse Jiggler“)
- Läuft als **Vordergrund-Service** weiter, auch bei ausgeschaltetem Display
- Verbindet sich automatisch wieder mit dem zuletzt verwendeten Computer
- Einstellbar, Änderungen gelten sofort:
  - **Muster:** Hin und her, Quadrat, Kreis, Zufall, Scrollrad
  - **Intervall:** 1–300 s, optional ±40 % zufällig variiert
  - **Distanz:** 1–100 px
  - **Schritte und Pause pro Schritt:** für flüssige oder ruckartige Bewegung
  - **Auto-Stopp:** nach X Minuten (bis 8 h)
  - **Zeitplan:** nur zwischen bestimmten Uhrzeiten aktiv (auch über Mitternacht)
- Die Maus landet nach jeder Bewegung wieder exakt an der Startposition

## Benutzung

1. APK installieren und die Berechtigungen erlauben (Bluetooth, Benachrichtigungen).
2. **Neuer Computer:** In der App „Sichtbar machen“ tippen, dann am PC in den Bluetooth-Einstellungen „Mouse Jiggler“ hinzufügen.
   **Schon gekoppelt:** Gerät in der Liste antippen.
3. Wenn oben „Verbunden“ steht: **Starten**.

## Bauen

**GitHub Actions:** Jeder Push auf `main` baut die APK. Du findest sie unter *Actions → letzter Lauf → Artifacts → mouse-jiggler-debug*.

**Lokal:** Projekt in Android Studio öffnen oder

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Hinweise

- Benötigt **Android 9 (API 28)** oder neuer. Dort gibt es die `BluetoothHidDevice`-API.
- Manche Hersteller-ROMs (v. a. einzelne Samsung- und Xiaomi-Versionen) haben das HID-Device-Profil eingeschränkt oder defekt. Dann zeigt die App eine Fehlermeldung.
- Wenn der Akku-Sparmodus die App beendet, schließe sie in den Akku-Einstellungen von der Optimierung aus.
- Beachte, dass der Einsatz auf Firmenrechnern gegen Unternehmensrichtlinien verstoßen kann.

## Projektstruktur

| Datei | Aufgabe |
|---|---|
| `bt/HidController.kt` | Bluetooth-HID-Profil, Maus-Descriptor, Verbindungen |
| `service/JigglerService.kt` | Vordergrund-Service mit Hauptschleife, Zeitplan, Auto-Stopp |
| `service/MovePlanner.kt` | Wegpunkte der Bewegungsmuster |
| `JigglerSettings.kt` | Einstellungen und Speicherung |
| `MainActivity.kt` | Oberfläche (Jetpack Compose) |
