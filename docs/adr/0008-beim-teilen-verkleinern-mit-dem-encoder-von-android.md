# Beim Teilen verkleinern mit dem Encoder von Android

**Aufnahmen** bleiben WAV (ADR 0001), sind zum Verschicken aber oft zu groß: Eine Stunde hat rund 318 MB. Beim **Teilen** fragt die App deshalb, ob das Original oder eine kleine Kopie gemeint ist. Die kleine Kopie ist M4A mit AAC LC und 64 kbit/s je Kanal, bei einer Stunde rund 29 MB. Sie entsteht mit `MediaCodec` und `MediaMuxer` von Android. Die Aufnahme selbst wird dabei nur gelesen.

- Die Kopien liegen in `cacheDir/shared`, nicht im **Speicherort**, und jede in einem eigenen Ordner, damit gleiche Namen aus verschiedenen **Ordnern** nicht zusammenstoßen. Gelöscht werden sie erst nach 24 Stunden, beim Start der App oder vor dem nächsten Teilen. Direkt nach dem Teilen geht das nicht, weil die andere App die Datei vielleicht erst später liest.
- Geteilt wird alles oder nichts. Bei einem Fehler oder Abbruch verschwinden alle Kopien dieses Teilens.
- Gelesen wird ohne die Sperre der Änderungen, denn eine Stunde dauert Minuten. Eine geöffnete Datei bleibt lesbar, auch wenn sie inzwischen umbenannt oder gelöscht wird. Endet sie früher als erwartet, gilt das als Fehler, damit niemand unbemerkt eine halbe Aufnahme verschickt.
- Das Teilen-Menü öffnet sich nur, wenn die App im Vordergrund ist. Aus dem Hintergrund ließe Android es nicht zu.

Im Hintergrund hält Android die App nach etwa einer Minute an, im Vordergrund geht es weiter. Danach ist der Encoder unbrauchbar: Er meldet einen Fehler, antwortet nie wieder oder lässt stillschweigend Töne aus. Darum ersetzt ihn die App nach jeder solchen Unterbrechung. Der neue beginnt einige Pakete vor der Stelle, bis zu der geschrieben wurde, und was es schon gibt, wird verworfen. So entsteht weder eine Lücke noch eine Wiederholung.

Ob etwas fehlt, zeigt nicht nur die Uhr, sondern auch das Ergebnis: Springt die Zeit eines Pakets, übernimmt ein neuer Encoder, bevor es geschrieben wird. Am Ende muss es mindestens so viele Pakete geben, wie die Aufnahme braucht. Sonst scheitert das Verkleinern, und nichts wird geteilt. Kleine Verluste lassen sich so nicht erkennen: rund 70 ms ganz am Anfang, ein einzelnes Paket vor dem abschließenden und was in zu groben Zeitangaben des Encoders untergeht.

## Considered Options

- **Eigene Encoder-Bibliothek (LAME, FFmpeg)**: auch MP3 möglich, aber eine große Abhängigkeit für etwas, das Android schon kann.
- **Media3 Transformer**: nimmt viel Arbeit ab, wäre aber eine weitere Bibliothek.
- **Gleich in M4A aufnehmen**: dann wäre nichts zu verkleinern, aber die Gründe für WAV gelten weiter.
- **Vordergrunddienst fürs Verkleinern**: liefe auch im Hintergrund durch, bräuchte aber eine weitere Berechtigung und eine Benachrichtigung.

## Consequences

Verkleinern lässt sich nur, was jeder Encoder von Android annehmen muss: 16 Bit, ein oder zwei Kanäle, 8 bis 48 kHz. Eigene Aufnahmen passen immer. Bei anderen Dateien rät die App, das Original zu teilen. Wer die App während des Verkleinerns ganz schließt, bricht es ab.
