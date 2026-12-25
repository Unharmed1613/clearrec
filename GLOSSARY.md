# clearrec

Ein schlichtes Diktiergerät für Android: **Aufnahmen** machen, anhören und in **Ordnern** im **Speicherort** ablegen. Begriffe auf Deutsch, in Klammern der Name im Code.

## Aufnehmen

**Aufnahme** (`Recording`):
Eine WAV-Datei im **Speicherort**, die mit Record begonnen und mit Stopp abgeschlossen wurde. Die Datei ist die Wahrheit; was die App sonst über sie weiß (z. B. **Wiedergabeposition**), ist Zusatz.
_Avoid_: Memo, Datei, Clip, Track

**Laufende Aufnahme** (`RecorderState`):
Eine **Aufnahme** zwischen Record und Stopp, auch wenn sie gerade **pausiert** ist. Es gibt höchstens eine.
_Avoid_: Session

**Pausieren** (`pause`):
Die **laufende Aufnahme** anhalten, ohne sie abzuschließen; Fortsetzen schreibt in dieselbe Datei weiter. Beginnt ein Anruf, pausiert die App von selbst; fortgesetzt wird immer von Hand.
_Avoid_: Stoppen (Stopp schließt die Aufnahme ab)

**Pegel** (`Level`):
Wie laut das Mikrofon gerade aufnimmt, live angezeigt während der **laufenden Aufnahme**.
_Avoid_: Lautstärke (das ist die Wiedergabe)

**Stille** (`quiet`):
Bei der **laufenden Aufnahme** kommt seit einer Weile kein Ton an, und Android nennt keinen Grund dafür. Stumm (`silenced`) heißt dagegen: Android gibt der App keinen Ton, weil eine andere App oder ein Anruf das Mikrofon hat oder der Mikrofonzugriff ausgeschaltet ist.
_Avoid_: stumm (das ist der andere Fall), leise

**Automatischer Name** (`defaultName`):
Der Name, den jede **Aufnahme** beim Start bekommt, aus Datum und Uhrzeit, z. B. `2026-12-20 14-32`. Der Name ist der Dateiname ohne Endung.

**Unterbrochene Aufnahme** (`interrupted`):
Eine **laufende Aufnahme**, die ohne Stopp endete (Absturz, Akku leer, vom System beendet). Die App repariert sie beim nächsten Start zu einer normalen **Aufnahme**. Es kann mehrere geben, zum Beispiel solange ihre Speicherkarte fehlt.
_Avoid_: kaputte Aufnahme, Wiederherstellung

**Notiz** (`Note`, `TrimNote`):
Eine kleine Datei im privaten Speicher der App über etwas, das noch nicht fertig ist: eine **laufende** oder **unterbrochene Aufnahme** (Inhalt: `ActiveRecording`) oder ein **Zuschneiden**. Bei einer Aufnahme nennt sie auch den Prozess, der aufnimmt; daran erkennt die App später, ob Android ihn beendet hat. Mit ihr macht die App nach einem Absturz weiter. Ihr erstes Byte ist die Version; eine Notiz mit neuerer Version bleibt unberührt.
_Avoid_: Marker, Log

## Anhören

**Wiedergabeposition** (`playbackPosition`):
Die Stelle, an der man eine **Aufnahme** zuletzt verlassen hat; dort spielt sie beim nächsten Mal weiter.

**Wellenform** (`Waveform`):
Das Bild des Lautstärkeverlaufs einer **Aufnahme**. Antippen springt an diese Stelle; beim **Zuschneiden** markiert man darin Anfang und Ende.

**Zuschneiden** (`trim`):
Anfang und Ende einer **Aufnahme** abschneiden. Das Ergebnis wird entweder als Kopie eine neue Aufnahme oder es ersetzt das Original endgültig, ohne **Papierkorb**.
_Avoid_: Schneiden, Bearbeiten, Zerlegen (Zerlegen teilt in zwei, kommt später)

**Temporäre Datei** (`temporary`):
Die versteckte Datei `.<Name> <Kennung>.tmp.wav`, in die das **Zuschneiden** schreibt, bevor sie ihren endgültigen Namen bekommt. Nach dem Löschen des Originals ist sie kurz die einzige Kopie.
_Avoid_: Zwischenspeicher, Cache

## Ordnen

**Speicherort** (`location`):
Der Ordner, in dem alle **Aufnahmen** und **Ordner** liegen. Standard ist `Recordings/clearrec` (vor Android 12 `Music/clearrec`, und danach auch, solange es nur diesen Ordner gibt); man kann einen anderen wählen.
_Avoid_: Bibliothek, Archiv

**Ordner** (`Folder`):
Ein echter Unterordner im **Speicherort**. Eine **Aufnahme** liegt in genau einem Ordner oder direkt im Speicherort.
_Avoid_: Tag, Kategorie, Album

**Papierkorb** (`Trash`):
Der versteckte Ordner `.trash` im **Speicherort**. Gelöschte **Aufnahmen** liegen dort 30 Tage, dann löscht die App sie endgültig. Zurückholen legt sie an ihren alten Ort und gibt ihr den alten Namen zurück, wenn er dort frei ist.
_Avoid_: gelöscht, Archiv

**Suche** (`query`):
Findet **Aufnahmen** nach ihrem Namen, im offenen **Ordner** und in allen darunter.
_Avoid_: Filter

**Auswahl** (`picked`):
Die in der Liste angehakten **Aufnahmen**, die man zusammen verschiebt, teilt oder löscht. Beim **Zuschneiden** heißt der gewählte Bereich im Code `TrimSelection`.
_Avoid_: Markierung

**Teilen** (`share`):
Eine oder mehrere **Aufnahmen** über das Android-Teilen-Menü an eine andere App geben, als Original oder als **kleine Kopie**. clearrec selbst sendet dabei nichts.
_Avoid_: Export, Senden, Hochladen

**Kleine Kopie** (`small`):
Eine M4A-Datei, die nur zum **Teilen** aus einer **Aufnahme** entsteht und nach einem Tag wieder gelöscht wird. Sie ist selbst keine Aufnahme und erscheint nicht in der Liste.
_Avoid_: Export, komprimierte Aufnahme

## Sichern

**Backup-Datei** (`BackupFile`):
Eine ZIP-Datei mit allen **Aufnahmen** in ihren **Ordnern**, dazu **Wiedergabepositionen** und Sortierung. Der **Papierkorb** ist nicht dabei.
_Avoid_: Archiv, Export (nur der Vorgang im Code heißt so)

**Cloud-Backup** (`CloudBackup`):
Die **Aufnahmen** als einzelne Dateien in der eigenen Cloud (Koofr, Google Drive oder Dropbox), höchstens einer zur Zeit. Es kommt nur dazu, was fehlt; in der Cloud löscht die App nie etwas.
_Avoid_: Sync (es geht nur in eine Richtung), Cloud-Speicher

**Google-Backup** (`GoogleBackup`):
Die Sicherung, die Android selbst im Google-Konto anlegt. Sie enthält nur Einstellungen. Nicht zu verwechseln mit dem **Cloud-Backup** in Google Drive.

**Wiederherstellen** (`restore`):
**Aufnahmen** aus einer **Backup-Datei** oder dem **Cloud-Backup** ergänzen, die im **Speicherort** fehlen. Vorhandene bleiben unberührt. Aus dem **Papierkorb** heißt es Zurückholen.

## Später

**Marke** (`Marker`):
Eine Zeitstelle, die man während der **laufenden Aufnahme** setzt, um später dorthin zu springen. Noch nicht in Version 1.0.
_Avoid_: Lesezeichen, Kapitel
