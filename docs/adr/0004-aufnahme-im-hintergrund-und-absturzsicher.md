# Aufnahme im Hintergrund und absturzsicher

Die laufende Aufnahme läuft in einem Vordergrund-Dienst (Typ `microphone`) mit Benachrichtigung, die Laufzeit, Pause und Stopp zeigt. Der Ton wird fortlaufend in die WAV-Datei im Speicherort geschrieben, nicht erst beim Stopp. Endet eine Aufnahme ohne Stopp, trägt die App beim nächsten Start die Längenangaben im WAV-Kopf nach. Die Aufnahme ist dann bis kurz vor dem Abbruch vollständig.

## Considered Options

- **Ton im Speicher sammeln und beim Stopp schreiben**: einfacher, aber bei einem Absturz ist alles weg.
- **Aufnahme nur im Vordergrund**: Android würde das Mikrofon beim Sperren des Bildschirms abschalten; für ein Diktiergerät unbrauchbar.

## Consequences

Die App braucht die Berechtigungen für Mikrofon, Vordergrund-Dienst (Mikrofon) und ab Android 13 für Benachrichtigungen. Sie muss beim Start nach unterbrochenen Aufnahmen suchen. Wie oft gepuffert und geschrieben wird, bestimmt, wie viel bei einem Abbruch fehlt; der Bauplan legt das fest.
