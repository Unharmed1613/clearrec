# clearrec

Ein schlichtes Diktiergerät für Android: **Aufnahmen** machen, anhören und in **Ordnern** im **Speicherort** ablegen. Begriffe auf Deutsch, in Klammern der Name im Code.

## Aufnehmen

**Aufnahme** (`Recording`):
Eine WAV-Datei im **Speicherort**, die mit Record begonnen und mit Stopp abgeschlossen wurde. Die Datei ist die Wahrheit; was die App sonst über sie weiß (z. B. **Wiedergabeposition**), ist Zusatz.
_Avoid_: Memo, Datei, Clip, Track

**Laufende Aufnahme** (`ActiveRecording`):
Eine **Aufnahme** zwischen Record und Stopp, auch wenn sie gerade **pausiert** ist. Es gibt höchstens eine.
_Avoid_: Session

**Pausieren** (`pause`):
Die **laufende Aufnahme** anhalten, ohne sie abzuschließen; Fortsetzen schreibt in dieselbe Datei weiter.
_Avoid_: Stoppen (Stopp schließt die Aufnahme ab)

**Pegel** (`Level`):
Wie laut das Mikrofon gerade aufnimmt, live angezeigt während der **laufenden Aufnahme**.
_Avoid_: Lautstärke (das ist die Wiedergabe)

**Automatischer Name** (`defaultName`):
Der Name, den jede **Aufnahme** beim Start bekommt, aus Datum und Uhrzeit, z. B. `2026-12-20 14-32`. Der Name ist der Dateiname ohne Endung.

**Unterbrochene Aufnahme** (`InterruptedRecording`):
Eine **laufende Aufnahme**, die ohne Stopp endete (Absturz, Akku leer, vom System beendet). Die App repariert sie beim nächsten Start zu einer normalen **Aufnahme**.
_Avoid_: kaputte Aufnahme, Wiederherstellung

## Anhören

**Wiedergabeposition** (`playbackPosition`):
Die Stelle, an der man eine **Aufnahme** zuletzt verlassen hat; dort spielt sie beim nächsten Mal weiter.

**Wellenform** (`Waveform`):
Das Bild des Lautstärkeverlaufs einer **Aufnahme**. Antippen springt an diese Stelle; beim **Zuschneiden** markiert man darin Anfang und Ende.

**Zuschneiden** (`trim`):
Anfang und Ende einer **Aufnahme** abschneiden. Das Ergebnis wird entweder als Kopie eine neue Aufnahme oder es ersetzt das Original endgültig, ohne **Papierkorb**.
_Avoid_: Schneiden, Bearbeiten, Zerlegen (Zerlegen teilt in zwei, kommt später)

## Ordnen

**Speicherort** (`StorageLocation`):
Der Ordner, in dem alle **Aufnahmen** und **Ordner** liegen. Standard ist `Recordings/clearrec` (vor Android 12 `Music/clearrec`); man kann einen anderen wählen.
_Avoid_: Bibliothek, Archiv

**Ordner** (`Folder`):
Ein echter Unterordner im **Speicherort**. Eine **Aufnahme** liegt in genau einem Ordner oder direkt im Speicherort.
_Avoid_: Tag, Kategorie, Album

**Papierkorb** (`Trash`):
Der versteckte Ordner `.trash` im **Speicherort**. Gelöschte **Aufnahmen** liegen dort 30 Tage, dann löscht die App sie endgültig. Zurückholen legt sie an ihren alten Ort.
_Avoid_: gelöscht, Archiv

**Teilen** (`share`):
Eine **Aufnahme** über das Android-Teilen-Menü an eine andere App geben. clearrec selbst sendet nichts.
_Avoid_: Export, Senden, Hochladen

## Später

**Marke** (`Marker`):
Eine Zeitstelle, die man während der **laufenden Aufnahme** setzt, um später dorthin zu springen. Noch nicht in Version 1.0.
_Avoid_: Lesezeichen, Kapitel
