# Offline translation experiment

Based on tinytranslate-live. TinyTranslate runs locally with downloaded language packs. This branch uses whole-text translate(), not stream(). Select source and target, download the pair and enable translation in Settings → Translation models. Restart floating captions to apply settings.

Show translation: Smooth compares successive whole translations and displays their common word prefix for the current line; Fast displays the latest whole draft. Previous lines are translated first. Smooth is an experimental heuristic, not model-level incremental decoding; it can delay or omit unstable words until the line is promoted. The source must match the configured language. Threads and beam size remain configurable.

Inspired by LiveSub's Smooth/Fast setting; implementation uses TinyTranslate, not ML Kit or VoxNexus. Native translation calls cannot be interrupted mid-call; stale results are discarded. No streaming input/output API is used. Model download requires internet; translation runs offline after installation.
