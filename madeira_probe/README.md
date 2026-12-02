# Madeira VST3 Probe 0.1.0

Experimental Windows x64 executable for Madeira 0.2.0. Uses the GuitarRackCraft pinned VST3 SDK and its build script. No changes to the Android app or Madeira IPA are required.

## Test

1. Copy the artifact folder into Madeira's wine/drive_c/MadeiraVST.
2. Launch madeira_vst3_probe.exe with launch argument --self-test first. The process exits immediately by design. Read probe.log in the same folder.
3. Install your legitimately licensed Windows VST3 via its installer. The probe auto-detects a single HPL-named bundle under C:\Program Files\Common Files\VST3. Otherwise create a UTF-8 plugin.txt next to the executable containing one Windows path to the actual .vst3 bundle.
4. Run again without --self-test. Share probe.log (not pairing files or license secrets).

PROBE_OK means module, factory, component, initialization and IAudioProcessor are accessible. It does NOT prove licensing, GUI or audio processing. No audio processing or fallback is implemented in this milestone. Logs flush on each step; if the process crashes, the last stage should remain on disk.

Build uses GPL-3.0-or-later GuitarRackCraft host conventions; respect SDK licensing. No commercial plugin is bundled.


## v0.1.1 diagnostic update
Before component creation, establish the Win32 thread message queue and offer the standard IPluginFactory3 host context when supported. `exception.log` records access violations if Wine delivers them to the Windows exception observer; an empty file does not exclude a crash. The observer always continues exception search, never bypasses faults. DSP and licensing remain unverified.
