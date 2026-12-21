# Aufnahmen als echte Dateien, Ordner als echte Ordner

Jede Aufnahme ist eine Datei im Speicherort, jeder Ordner ein echter Unterordner, der Name einer Aufnahme ist ihr Dateiname. Standard-Speicherort ist `Recordings/clearrec`, auf Android 8 bis 11 `Music/clearrec`, weil es den Ordner `Recordings` erst ab Android 12 gibt. Wählt man einen anderen Speicherort, greift die App über die Ordnerfreigabe des Systems (Storage Access Framework) darauf zu. So sehen Dateimanager und Sync-Dienste die Aufnahmen ohne Export, und sie überleben eine Neuinstallation der App.

## Considered Options

- **Tags statt Ordner**: mehrere Schlagwörter pro Aufnahme, aber nur in der App sichtbar. Verworfen vom Inhaber.
- **App-interner Speicher mit Datenbank**: einfacher zu bauen, aber die Aufnahmen wären für andere Apps unsichtbar und gingen beim Deinstallieren verloren.

## Consequences

Die Datei ist die Wahrheit. Was die App zusätzlich speichert (Wiedergabeposition, Wellenform-Vorschau), hängt an der Datei und geht verloren, wenn sie außerhalb der App umbenannt oder verschoben wird; das ist hingenommen. Die App muss mit Dateien leben, die andere Apps anlegen, löschen oder umbenennen. Wie sie den Standardort liest und schreibt (MediaStore, auf Android 8 und 9 mit Speicher-Berechtigung, oder Ordnerfreigabe), legt der Bauplan fest.
