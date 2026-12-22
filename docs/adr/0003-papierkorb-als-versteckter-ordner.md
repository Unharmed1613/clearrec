# Papierkorb als versteckter Ordner im Speicherort

Gelöschte Aufnahmen wandern in den versteckten Ordner `.trash` im Speicherort und bleiben dort 30 Tage, dann löscht die App sie endgültig. Verschieben innerhalb desselben Speicherorts geht sofort, auch bei Aufnahmen von mehreren hundert MB (ADR 0001).

## Considered Options

- **Papierkorb im app-internen Speicher**: Sync-Dienste sähen ihn nicht, aber jede gelöschte WAV müsste kopiert werden, bräuchte kurz doppelten Platz und ginge beim Deinstallieren verloren.
- **Papierkorb von Android (MediaStore `IS_TRASHED`)**: erst ab Android 11 und nur im Standardort, nicht in einem selbst gewählten Speicherort.

## Consequences

Sync-Dienste und Dateimanager, die versteckte Ordner zeigen, sehen den Papierkorb. Der Punkt im Namen hält Musik-Apps fern. Wo Android es zulässt, legt die App zusätzlich eine `.nomedia`-Datei hinein; im Standardort lehnt Android 16 das ab. Der ursprüngliche Ort und der Zeitpunkt des Löschens müssen festgehalten werden, damit Zurückholen und die 30-Tage-Frist funktionieren.

Fehlen diese Angaben, etwa nach einer Neuinstallation, oder gehören sie zu einer anderen Datei gleichen Namens, beginnen die 30 Tage, sobald die App die Datei zum ersten Mal im Papierkorb sieht, und Zurückholen legt sie direkt in den Speicherort. Auch nach einem Wechsel des Speicherorts beginnen die 30 Tage neu, denn beide Orte können derselbe Ordner sein. Das Änderungsdatum taugt dafür nicht: Es nennt den Tag der Aufnahme, und eine alte Aufnahme wäre sofort endgültig weg. Im Standardort sieht die App den Papierkorb einer früheren Installation gar nicht, auch nicht mit Leseberechtigung. Er bleibt liegen, bis man den Ordner in der Ordnerauswahl des Systems wählt.
