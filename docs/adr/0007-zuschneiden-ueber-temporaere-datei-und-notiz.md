# Zuschneiden über eine temporäre Datei und eine Notiz

Beim Ersetzen darf zu keinem Zeitpunkt die einzige Kopie verloren gehen, auch wenn der Prozess mittendrin endet. Der **Speicherort** kann ein Ordner sein, dessen Anbieter kein atomares Ersetzen kennt, Namen abändert oder beim Umbenennen die Adresse behält. Darum schreibt das **Zuschneiden** immer in eine versteckte temporäre Datei, und eine Notiz im privaten Speicher der App hält fest, wie weit es ist:

1. Notiz mit zufälliger Kennung anlegen, erst danach die temporäre Datei `.<Name> <Kennung>.tmp.wav`.
2. Schreiben, synchronisieren, schließen, Größe und Header prüfen.
3. Beim Ersetzen: in der Notiz festhalten, dass die temporäre Datei vollständig ist und das Original ersetzt. Erst dann das Original löschen und das Löschen in der Notiz vermerken.
4. Die temporäre Datei umbenennen, die Notiz löschen.

Kann der Anbieter nicht umbenennen, wird schon vor dem Schreiben abgelehnt.

Beim Start und wenn die App in den Vordergrund kommt, werden übrig gebliebene Notizen abgearbeitet, genauso sofort, wenn ein Schritt fehlschlägt. Ob ein Ersetzen geklappt hat, sagt nur, was danach auf dem Speicher liegt, nicht welcher Schritt einen Fehler gemeldet hat. Dabei gilt:

- Ist das Löschen des Originals vermerkt, wird die temporäre Datei nie mehr gelöscht. Sie bekommt den Namen des Originals. Lässt sich unter dessen Adresse noch oder wieder eine Datei öffnen, bekommt sie „ (2)“, denn manche Anbieter überschreiben beim Umbenennen ohne Rückfrage.
- Fehlt der Vermerk, wird die temporäre Datei nur gelöscht, wenn sich das Original über seine Adresse wirklich öffnen lässt und Größe und Datum stimmen. Die Dateiliste eines Anbieters reicht nicht, sie kann veraltet sein.
- Die Notiz verschwindet erst, wenn das Original oder der Ersatz wirklich da ist. Im Zweifel bleiben beide Dateien und die Notiz.
- Lässt sich die temporäre Datei nach dem Löschen nicht umbenennen, entsteht beim nächsten Aufräumen eine geprüfte Kopie unter dem richtigen Namen. Ihre Adresse steht vor dem Schreiben in der Notiz. Endet der Prozess dabei, wird genau diese Datei gelöscht, aber nur, wenn ihr Inhalt ein Anfang der temporären Datei ist.
- Ist die Notiz beschädigt, bekommt die temporäre Datei beim Aufräumen oder vor einer Änderung ihres Ordners einen sichtbaren Namen. Ob sie gebraucht wird, entscheidet dann der Mensch. Ist die Notiz nur gerade nicht lesbar oder stammt sie von einer neueren Version der App, bleibt sie, und die Änderung des Ordners wird abgelehnt.
- Lässt sich ein Ersetzen nicht abschließen, wird sein Ordner weder umbenannt noch gelöscht, auch wenn er leer aussieht. Damit niemand für immer festhängt, kann man das Zuschneiden nach einer Rückfrage aufgeben. Das entfernt nur die Notiz, nie eine Datei.

Gefunden wird die temporäre Datei nur über die Kennung oder ihre notierte Adresse, fremde versteckte Dateien bleiben deshalb unberührt.

Steht am bisherigen **Speicherort** noch ein Ersetzen aus, fragt die App vor einem Wechsel nach. Wer trotzdem wechselt, verliert nichts: Der Zugriff auf den alten Ordner wird erst zurückgegeben, wenn ihn weder ein Zuschneiden noch eine unterbrochene Aufnahme mehr braucht.

## Considered Options

- **Nur am Dateinamen erkennen**: braucht keine Notiz, könnte aber fremde Dateien treffen und nicht sagen, ob die Datei vollständig ist und ob das Original fehlen darf.
- **Original erst umbenennen, dann löschen**: ein Schritt mehr, und nach einem Absturz wären zwei versteckte Dateien zu deuten.

## Consequences

Während des Schreibens braucht das Zuschneiden Platz für beide Dateien. Der Speicherort ist nur beim Anfangen und beim Austauschen gesperrt, eine Aufnahme kann also jederzeit starten. Löscht jemand die App-Daten genau zwischen Löschen und Umbenennen, bleibt die Aufnahme als versteckte Datei liegen; der alte Name ist darin noch lesbar. Endet der Prozess genau zwischen dem Anlegen der Kopie, die das Umbenennen ersetzt, und dem Notieren ihrer Adresse, bleibt eine leere Datei liegen; die vollständige kommt beim nächsten Aufräumen daneben.
