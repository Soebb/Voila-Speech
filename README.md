# Voilà Speech

Offline-Spracherkennung für Android: nativ in Kotlin mit **Material 3 Expressive**, Erkennung in **Rust**.
Keine Cloud, kein Konto, kein Tracking. Nach dem einmaligen Download eines Sprachpakets braucht die
Erkennung kein Netz mehr.

[<img src="docs/website.svg" alt="Voilà Speech direkt im Browser ausprobieren" height="60">](https://alphamiro9.github.io/voila/de/)
[<img src="docs/get-it-on-zapstore.svg" alt="Voilà Speech im Zapstore" height="60">](https://zapstore.dev/apps/app.voilaspeech)

- **Sprach-Tastatur (IME):** Voilà Speech hört sofort zu und schreibt live ins Textfeld. Löschen (halten wiederholt,
  nach links wischen markiert wortweise) und Enter, ohne dass das Zuhören endet; Enter halten öffnet die Emoji-Auswahl. Die Sprache
  lässt sich direkt in der Tastatur wählen; die Tastatur-Taste bringt dich zurück zur vorherigen Tastatur.
- **„Spracheingabe anfordern“** (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`): Ein Sheet gleitet über die App,
  hört zu, beendet sich selbst, wenn du fertig bist, und gibt den Text zurück.
- **System-Spracherkennung** (`SpeechRecognizer` / `RecognitionService`) für Apps, die die Plattform-API nutzen.
  Auf Systemen ohne eigene „Spracheingabe“-Auswahl (z. B. Android 16 auf dem Volla Phone) ist Voilà Speech als
  **Assistent-App** wählbar; die Assistent-Geste startet dann das Diktieren in die Zwischenablage.
  Übernimmt das System den Erkenner dabei nicht, lässt er sich per ADB setzen:
  `adb shell settings put secure voice_recognition_service app.voilaspeech/.recognizer.VoilaRecognitionService`
- **Schnelleinstellungen-Kachel** „Diktieren“: überall sprechen, der Text landet in der Zwischenablage.
- **Sprachen** wie in einer Sprachauswahl: jede Sprache einzeln, „Herunterladen“ / „Auswählen“, oder
  „Automatisch erkennen“ unter allen heruntergeladenen Sprachen. Mit Suche.
- **Wörterbuch:** eigene Wörter (Namen, Fachwörter), die die Erkennung bevorzugt, wenn etwas ähnlich klingt. Wer ein Wort
  mit der normalen Tastatur verbessert, kann es danach in der Sprach-Tastatur direkt übernehmen.
- **Aufnahme in Text:** Sprachnachrichten, Aufnahmen und Videos teilen oder auswählen und lesen; Videos spielen mit
  Untertiteln, die sich als SRT-Datei speichern lassen.
- **Live-Untertitel:** Schnelleinstellungen-Kachel, die in einem kleinen Fenster mitschreibt, was andere Apps abspielen
  (nur Apps, die das Mitschneiden erlauben).
- **Updates:** Die Sprachpakete werden automatisch aktuell gehalten (Standard: monatlich, nur im WLAN; einstellbar).
  Jedes neue Modell wird geprüft und nur übernommen, wenn die App es laden kann.
- **App-Updates** kommen aus der Quelle der Installation: F-Droid und Zapstore öffnen sich mit der App-Seite. Von GitHub
  installiert, lädt die App die neue Version auf Tippen selbst, prüft sie (SHA-256, Schlüssel) und installiert sie.
- Fordert eine App eine Sprache an, die nicht heruntergeladen ist, erscheint ein Hinweis mit Download statt
  eines stillen Wechsels zu einer anderen Sprache.
- Neue Sprachpakete von tinyasr erscheinen nach der nächsten Update-Suche von selbst in der Sprachenliste.
- Oberfläche in allen 73 Sprachen der Modelle (Kurdisch als Kurmandschi und Sorani).

## Architektur

```
app/ (Kotlin, Jetpack Compose, Material 3 Expressive)
├─ ime/VoiceImeService        Sprach-Tastatur, Live-Text als Composing-Text, Zurück zur Tastatur
├─ recognizer/RecognizeActivity   ACTION_RECOGNIZE_SPEECH-Overlay
├─ recognizer/VoilaRecognitionService  System-SpeechRecognizer
├─ engine/Recognizer, MicRecorder     AudioRecord-Thread (URGENT_AUDIO) → JNI → Rust
├─ models/ModelRepository     fortsetzbare Downloads, Prüfung, Installation
└─ ui/voice/VoiceOrb          morphende MaterialShapes, reagiert auf die Stimme
rust/voila-core (Rust)
├─ engine.rs   Sessions auf Worker-Thread, warmer Modell-Cache, Sprachwechsel mit Re-Dekodierung
├─ lid.rs      Spracherkennung mit tinylid (Teil von tinyasr), eigener Thread
├─ install.rs  git-blob-SHA-1-Prüfung und gunzip, atomar
└─ jni_api.rs  JNI-Oberfläche (JSON rein/raus, short[] PCM)
```

Erkennung: [tinyasr](https://github.com/dkaraush/tinyasr) (Zipformer2-Transducer, Silero VAD, Satzende-Kopf,
Zeichensetzung, Absätze). Jede Modelldatei wird per git-Blob-Hash geprüft: Sie wird nur akzeptiert, wenn sie Byte für Byte der Datei im
tinyasr-Repository entspricht (zunächst ein festgelegter Commit, danach der neueste, den die Update-Prüfung findet).

## Berechtigungen

`RECORD_AUDIO` (nur während des Diktierens), `INTERNET` (nur für Download und Update der Sprachpakete und der App von
GitHub, nur HTTPS; aus F-Droid installiert, fragt die App dort nach neuen Versionen), `ACCESS_NETWORK_STATE` (damit
automatische Updates auf WLAN warten) und `REQUEST_INSTALL_PACKAGES` (damit die App sich auf Wunsch selbst aktualisiert,
wenn sie nicht aus einem Store stammt). Kein Backup, keine Analytics.
Einziger Hintergrundjob ist die Update-Prüfung, abschaltbar in den Einstellungen.

## Bauen

Voraussetzungen: JDK 21, Android SDK (Platform 37.2), NDK `30.0.16248370`, Rust über https://rustup.rs. Version und Targets stehen in
`rust-toolchain.toml` und installieren sich beim ersten Build selbst.

```
./gradlew :app:assembleDebug
```

Debug-Builds werden auf jedem Rechner und in der CI mit demselben Schlüssel (`keystore/debug.keystore`) signiert,
damit ein neuer Build ohne Deinstallation über den alten passt. Für Release-Builds mit eigenem Schlüssel eine
`keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) im Projektordner anlegen; sie wird nie
committet.

## Mitarbeit und Releases

Änderungen laufen über Pull Requests; `main` nimmt sie erst an, wenn die CI (Rust: Format, Clippy, Tests; Android:
Build, Lint, Unit-Tests) grün ist. Ein Tag `vX.Y.Z` baut, signiert und veröffentlicht das Release automatisch
(`.github/workflows/release.yml`), die Release-Notes kommen aus [`CHANGELOG.md`](CHANGELOG.md).

Gradle baut den Rust-Kern automatisch (`cargoBuild`, ohne cargo-ndk, 16-KB-Seiten-Alignment).
ABIs über `voila.abis` in `gradle.properties`. Nur Kotlin bauen: `-Pvoila.skipRust=true`.

Rust-Tests und Ende-zu-Ende-Test am Desktop:

```
cd rust/voila-core
cargo test --lib
cargo run --release --example stream_wav -- config.json audio.wav --realtime
```

## Unterstützen

Voilà Speech ist kostenlos. Wer die Entwicklung unterstützen möchte:
[Buy Me a Coffee](https://buymeacoffee.com/alphamiro) oder Lightning an `m.g@cake.cash`.

## Lizenz

GPL-3.0-or-later, wie tinyasr und seine Modelle. Modelle trainiert u. a. auf YODAS v3 (CC BY 3.0),
VAD: Silero VAD (MIT).


### Floating subtitles (test)

Start Captions from the app or Quick Settings tile. Allow “Display over other apps”, microphone access and Android's screen/audio capture consent. The draggable subtitle window appears over other apps; drag its top bar to move it and use × or the tile to stop. Android may block capture for protected content. This feature displays recognized speech only; translation is not included.


## TinyTranslate live-caption experiment

In Settings → Live translation → Translation models, choose the spoken and target languages, download the direction's packs, and enable translation. Restart floating captions after changing the setting. The recognizer still detects the spoken language; translation runs only when it matches the selected source. Otherwise the overlay waits for matching speech. Disable translation to show the original transcript.

The native translator streams cumulative, revisable output for each current subtitle line. A new recognition hypothesis replaces the old stream; the previous line is retained where possible. Translation runs off the main thread. Rapid hypotheses are conflated: the scheduler waits for a configurable quiet interval (Stream interval: 150, 200, 250, 300, 350, 450 or 600 ms; default 250), up to the greater of 500 ms or twice the interval per burst, while keeping at least 250 ms between stream starts. Obsolete results are discarded. This is batching, not incremental input to the native translator; a new stream still uses a complete hypothesis. The previous line takes priority when its translation is missing. The recognizer does not expose a final flag, so explicit final-sentence priority is not available. In Translation models, choose Threads (1–8, default 2) and Beam size (1–4, default 1); restart floating captions to apply changes. Lower beam sizes generally favor speed. These settings are experimental. The source and target packs are shared between directions; deleting language packs removes them for all directions. Model downloads require a network connection; translation itself runs offline. This is an experimental implementation and requires device testing.




## Offline translation experiment

This branch uses Fast output streaming: the current line is displayed as cumulative native stream results arrive, without waiting for stable prefixes or a complete translation. The previous line is translated first when needed. The input is still a complete recognition hypothesis, not incremental native input. Threads and beam settings remain available in Translation models; there is no Smooth mode. Restart floating captions after changing settings. Compare with the tinytranslate-offline branch for whole-text translation.


## Experimental TinyTranslate source integration

This branch pins the `tinytranslate-android` Git submodule to the `experimental-incremental-translation` branch commit `4693b6471f55f2458eba78774f6cd4d9dfe7eeb4` and uses its local Android bridge module instead of the Maven Central artifact. The experimental `IncrementalTranslationSession` API is therefore available to the app. The live-caption flow now uses this session API.

The native static libraries are built from the submodule's Rust source before the Android Gradle build. On Linux, macOS or WSL, install Android NDK `27.2.12479018`, then run:

```bash
ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018" bash tinytranslate-android/scripts/build-android-native.sh
./gradlew :app:assembleDebug
```

Automatic push builds are disabled for this branch. Manual workflow dispatch remains available. The app's existing Rust speech-recognition core remains separate.

## Incremental session experiment

Live recognition snapshots are submitted to `IncrementalTranslationSession` after the configured debounce (default 250 ms). New input cancels the obsolete revision; cumulative results replace the current caption, with generation checks before publication. Previous captions are translated separately and cached. The session API currently starts a fresh native stream for each revision; it does not yet reuse encoder/decoder state across revisions. The recognizer does not expose a final marker, so no artificial finish event is sent. Settings and overlay behavior remain unchanged. Device testing and a manual build are still required.

Cumulative snapshots replace the caption, including any revised suffix. Identical consecutive outputs are suppressed. The library's stablePrefix is best-effort within a revision, so it is not permanently committed or carried across revisions. The session closes on shutdown; native decoding is cooperatively cancelled. Device testing is required to verify shutdown during an active decode.
