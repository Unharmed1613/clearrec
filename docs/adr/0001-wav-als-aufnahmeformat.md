# WAV als Aufnahmeformat

Aufnahmen werden als unkomprimiertes WAV (PCM) gespeichert, aufgenommen mit `AudioRecord`. Der Inhaber will verlustfreie Dateien, die jede App öffnen kann. WAV lässt sich außerdem Stück für Stück anhängen, ohne Container, der erst beim Stopp fertig wird. Das trägt Pause und Fortsetzen, die Absturzsicherheit (ADR 0004) und das Zuschneiden ohne Neukodierung. Abtastrate und Bittiefe legt der Bauplan fest, bis „Aufnahmequalität wählen“ kommt (Vorschlag: 44,1 kHz, 16 Bit, mono).

## Considered Options

- **M4A/AAC mit `MediaRecorder`**: etwa ein Zehntel der Größe und überall abspielbar. Verworfen vom Inhaber zugunsten verlustfreier Dateien. Dazu kommt: Eine abgebrochene M4A-Datei ist ohne fertigen Index meist unlesbar.
- **Opus/OGG**: sehr klein und gut für Sprache, aber auf iPhone und Windows weniger verbreitet.

## Consequences

Eine Minute Aufnahme braucht etwa 5 MB, eine Stunde etwa 300 MB. Der WAV-Kopf mit den Längenangaben muss beim Stopp und bei einer unterbrochenen Aufnahme nachgetragen werden. Teilen und Sync übertragen große Dateien.
