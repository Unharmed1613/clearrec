# Sichern als Datei und in der eigenen Cloud

**Stand 30.12.2026:** 1.2 erscheint ohne Cloud-Backup und ohne Internet-Berechtigung (Entscheidung des Inhabers), nur mit Backup-Datei und Google-Backup. Der Code für die Cloud bleibt, wird aber nicht angeboten. Ohne `dataSync` läuft das Sichern und Wiederherstellen als gewöhnliche WorkManager-Arbeit, rund zehn Minuten am Stück. Nach drei Unterbrechungen gibt die App eine Backup-Datei auf, weil sie jedes Mal von vorn beginnt. Alles Folgende gilt für das Cloud-Backup ab einer späteren Version.

Bis 1.1 hatte die App keine Internet-Berechtigung. Für das **Cloud-Backup** bekommt sie eine (Entscheidung des Inhabers vom 24.12.2026): Koofr, Google Drive und Dropbox, direkt vom Handy, ohne eigenen Server. Ohne verbundene Cloud baut die App keine Verbindung auf.

- **Einfache Dateien statt Sammelarchiv in der Cloud.** Jede **Aufnahme** liegt dort als WAV im selben **Ordner**. So lädt die App nur Neues hoch, und man kommt auch ohne die App an alles heran. Gesichert heißt: Pfad und Größe stimmen überein.
- **Nur in eine Richtung.** Die App löscht in der Cloud nichts. Wer eine Aufnahme umbenennt oder verschiebt, hat sie dort danach doppelt. Das kostet Platz, verliert aber nichts. Sie überschreibt dort auch nichts: Liegt unter dem Namen schon eine Datei anderer Größe, kommt die neue mit einer Nummer dazu. Ob sie die zugeschnittene Fassung ist oder eine ganz andere Aufnahme, die den Namen einer gelöschten bekam, lässt sich nicht sicher sagen.
- **Wiederherstellen ergänzt nur.** Geschrieben wird in eine versteckte Datei, die ihren Namen erst bekommt, wenn sie vollständig ist. Hat eine andere Aufnahme den Namen, kommt eine Nummer dazu.
- **Nur der gewählte Speicherort zählt.** Ist er nicht erreichbar, steht sonst der Standardordner für ihn ein. Beim Sichern und Wiederherstellen nicht: Das meldet dann einen Fehler, sonst sähe ein leeres Backup vollständig aus.
- **Eine einzelne Aufnahme hält die anderen nicht auf.** Lässt sie sich nicht lesen oder nimmt die Cloud sie nicht an, fehlt sie, und die App sagt es. Kleine kommen zuerst dran.
- **Eine Backup-Datei wird nur in eine leere Datei geschrieben.** Wählt man eine vorhandene, bleibt sie unverändert.
- **So wenig Rechte wie möglich.** Dropbox: nur der App-Ordner. Google Drive: `drive.file`, also nur, was die App selbst angelegt hat. Koofr kennt keine Rechte für einzelne Ordner; die App benutzt dort nur `/clearrec` und sagt das vor dem Anmelden.
- **Anmeldung** im Browser (Koofr, Dropbox) oder über die Play-Dienste (Google). Tokens liegen verschlüsselt mit einem Schlüssel aus dem Android Keystore und in keinem Backup.
- **WorkManager.** Was man selbst startet, läuft als Vordergrunddienst (`dataSync`) auch bei geschlossener App. Die tägliche Sicherung darf das nicht und hat rund zehn Minuten; am nächsten Tag geht es mit dem Rest weiter. Eine einzelne Aufnahme, die länger braucht, schafft nur „Jetzt sichern“. Abbrechen beendet die tägliche Sicherung nur für heute.

Das **Google-Backup** enthält nur Einstellungen, denn Android erlaubt je App 25 MB, das sind rund fünf Minuten Aufnahme. Es ist anfangs aus. Der `BackupAgent` läuft ohne die übrige App, deshalb merkt sich eine Datei die Wahl. Nach dem Ausschalten sichert er einmal eine leere Datei, die bei Google die Einstellungen ersetzt.

## Considered Options

- **Über die Android-Dateiauswahl an die Cloud-Apps übergeben**: ohne Internet-Berechtigung, aber von Hand und jedes Mal alles. Bleibt mit der **Backup-Datei** möglich.
- **WebDAV für Koofr**: das App-Passwort öffnete ebenfalls alles und müsste von Hand kopiert werden.
- **Verschlüsseln**: die Dateien wären ohne die App unlesbar, und ein vergessenes Passwort hieße verlorene Aufnahmen.

## Consequences

Die App muss bei jedem Dienst angemeldet sein (`gradle.properties`). Fehlt ein Eintrag, bietet sie den Dienst nicht an. Datenschutzerklärung und Angaben im Play Store müssen Cloud und Google-Backup nennen, und die Play Console verlangt eine Begründung für den Dienst `dataSync`.

Koofr wird ohne PKCE und mit einem Geheimnis angebunden, das in der App steht. Eine andere App auf dem Handy, die dieselbe Rückadresse anmeldet, könnte die Anmeldung abfangen. Eine Rückadresse mit `https` auf einer eigenen Domain (App Link) würde das ausschließen.
