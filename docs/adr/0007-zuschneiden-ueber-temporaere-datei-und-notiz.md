# Zuschneiden über eine temporäre Datei und eine Notiz

Beim Ersetzen darf zu keinem Zeitpunkt die einzige Kopie verloren gehen, auch wenn der Prozess mittendrin endet. Der **Speicherort** kann ein Ordner sein, dessen Anbieter kein atomares Ersetzen kennt, Namen abändert oder beim Umbenennen die Adresse behält. Darum schreibt das **Zuschneiden** immer in eine versteckte temporäre Datei, und eine Notiz im privaten Speicher der App hält fest, wie weit es ist:

1. Notiz mit zufälliger Kennung anlegen, erst danach die temporäre Datei `.<Name> <Kennung>.tmp.wav`.
2. Schreiben, synchronisieren, schließen, Größe und Header prüfen.
3. Beim Ersetzen: in der Notiz festhalten, dass die temporäre Datei vollständig ist und das Original ersetzt. Erst dann das Original löschen.
4. Die temporäre Datei umbenennen, die Notiz löschen.

Beim Start und wenn die App in den Vordergrund kommt, werden übrig gebliebene Notizen abgearbeitet. Ist das Original weg und die temporäre Datei laut Notiz vollständig, bekommt sie dessen Namen. In jedem anderen Fall bleibt das Original und die temporäre Datei wird gelöscht. Dasselbe passiert sofort, wenn ein Schritt fehlschlägt. Gefunden wird die temporäre Datei nur über die Kennung, fremde versteckte Dateien bleiben deshalb unberührt.

## Considered Options

- **Nur am Dateinamen erkennen**: braucht keine Notiz, könnte aber fremde Dateien treffen und nicht sagen, ob die Datei vollständig ist und ob das Original fehlen darf.
- **Original erst umbenennen, dann löschen**: ein Schritt mehr, und nach einem Absturz wären zwei versteckte Dateien zu deuten.

## Consequences

Während des Schreibens braucht das Zuschneiden Platz für beide Dateien. Der Speicherort ist nur beim Anfangen und beim Austauschen gesperrt, eine Aufnahme kann also jederzeit starten. Löscht jemand die App-Daten genau zwischen Löschen und Umbenennen, bleibt die Aufnahme als versteckte Datei liegen; der alte Name ist darin noch lesbar.
