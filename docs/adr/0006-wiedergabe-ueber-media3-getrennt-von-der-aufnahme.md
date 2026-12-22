# Wiedergabe über Media3, nie während einer Aufnahme

Aufnahmen spielt ein Media3-Dienst (`MediaSessionService` mit ExoPlayer) ab. Er liefert Benachrichtigung, Sperrbildschirm und Kopfhörertasten und läuft weiter, wenn die App zu ist, aber nur, solange etwas spielt. Während einer laufenden Aufnahme spielt nichts, vom Start bis zum fertigen Speichern, weil das Mikrofon es mit aufnehmen würde. Eine startende Aufnahme hält die Wiedergabe an, und bis sie fertig ist, bietet die Medienkarte kein Abspielen an; danach geht sie nicht von selbst weiter.

Der Player kennt eine Aufnahme nur über eine zufällige Kennung und fragt erst beim Öffnen, wo die Datei gerade liegt. Deshalb läuft die Wiedergabe beim Umbenennen und Verschieben weiter, die Wiedergabeposition landet nie unter der alten Adresse, und andere Apps sehen keinen Pfad.

## Considered Options

- **`MediaPlayer` von Android**: keine zusätzliche Bibliothek, aber Benachrichtigung, Tasten und Audiofokus müssten selbst gebaut werden.

## Consequences

Media3 bringt die Berechtigung `ACCESS_NETWORK_STATE` mit; das Manifest entfernt sie, weil die App nichts mit dem Netz zu tun haben soll. Nach jedem Media3-Update ist das fertige Manifest darauf zu prüfen. Bekannt und hingenommen ist die exportierte Activity `androidx.media3.session.BluetoothValidationActivity`: Sie verlangt `BLUETOOTH_PRIVILEGED`, das nur Apps des Systems haben. Der Dienst muss für das System erreichbar sein (`exported`). Steuern dürfen ihn nur die App selbst, das System und Apps, denen der Nutzer die Mediensteuerung erlaubt hat, und auch die nur mit Wiedergabe, Pause und Springen.
