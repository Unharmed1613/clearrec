# Aufnahmen als echte Dateien, Ordner als echte Ordner

Jede Aufnahme ist eine Datei im Speicherort, jeder Ordner ein echter Unterordner, der Name einer Aufnahme ist ihr Dateiname. Standard-Speicherort ist `Recordings/clearrec`, auf Android 8 bis 11 `Music/clearrec`, weil es den Ordner `Recordings` erst ab Android 12 gibt. Wurde das Gerät von Android 11 aktualisiert und gibt es nur `Music/clearrec`, bleibt es dabei, sonst wäre die Liste nach dem Update leer. Wählt man einen anderen Speicherort, greift die App über die Ordnerfreigabe des Systems (Storage Access Framework) darauf zu. So sehen Dateimanager und Sync-Dienste die Aufnahmen ohne Export, und sie überleben eine Neuinstallation der App.

## Considered Options

- **Tags statt Ordner**: mehrere Schlagwörter pro Aufnahme, aber nur in der App sichtbar. Verworfen vom Inhaber.
- **App-interner Speicher mit Datenbank**: einfacher zu bauen, aber die Aufnahmen wären für andere Apps unsichtbar und gingen beim Deinstallieren verloren.
- **MediaStore für den Standardort**: der von Android empfohlene Weg. Im Test machte er aus `.trash` den sichtbaren Ordner `_.trash`, konnte keine leeren Ordner anlegen, und nach dem Umbenennen verlor die App den Zugriff auf ihre eigene Datei. Verworfen.

## Consequences

Die Datei ist die Wahrheit. Was die App zusätzlich speichert (Wiedergabeposition, Wellenform-Vorschau), hängt an der Datei und geht verloren, wenn sie außerhalb der App umbenannt oder verschoben wird; das ist hingenommen. Die App muss mit Dateien leben, die andere Apps anlegen, löschen oder umbenennen.

Den Standardort liest und schreibt die App auf allen Android-Versionen über direkten Dateizugriff. Bis Android 10 braucht sie dafür die Speicher-Berechtigung (auf Android 10 mit `requestLegacyExternalStorage`), ab Android 11 für eigene Dateien keine. Erprobt ist das auf Android 16; für die Versionen davor stützt es sich auf die Dokumentation. Beim Verschieben und Umbenennen überschreibt der direkte Zugriff eine vorhandene Datei stillschweigend, deshalb prüft die App den Zielnamen vorher.

Nach einer Neuinstallation gehören die alten Aufnahmen für Android niemandem mehr. Mit der Leseberechtigung kann die App sie anzeigen und abspielen, aber nicht umbenennen, verschieben oder löschen. Wählt man den Ordner einmal in der Ordnerauswahl des Systems, geht wieder alles.
