# System audio input (planned, not implemented)

Goal: optional stereo playback input from other Android apps, including Apple Music and YouTube where their playback capture policy permits it. Preserve existing local WAV mode. This branch is separate from the ongoing music-stereo APK build.

## Design
- Obtain explicit user consent via MediaProjection and use AudioPlaybackCaptureConfiguration with AudioRecord (stereo PCM). Respect source capture policy, do not activate the physical microphone, and exclude this host UID from capture.
- Feed captured L/R PCM into a bounded stereo ring buffer and the existing VST processing chain. Handle sample-rate negotiation/resampling, discontinuities and XRuns.
- A capture API copies playback; it does not replace original output. Investigate supported source-output routing/suppression and verify only processed audio is audible before advertising live playback. Do not circumvent capture restrictions. Fail safely when routing cannot be established.
- Use a foreground service with explicit start/stop, notification and projection-revocation handling. No audio saving by default. Stop on disconnect or failure; restore normal audio routing.
- Account for video/audio sync and host CPU load. Prevent feedback and avoid applying binauralization twice.

## Acceptance tests
1. Verify baseline music-stereo WAV APK and independent L/R playback.
2. Verify current Apple Music and YouTube app capture on actual device separately, starting with permitted stereo content.
3. Confirm HPL input/output meters and gain change. Confirm unprocessed sound is not audible alongside processed sound.
4. Check channel separation, XRuns, latency, background lifecycle, wired/Bluetooth routes, permission revocation, and video sync. No support claim for blocked content.
5. Build a separate experimental APK only after implementation and testing.

## References
- https://developer.android.com/media/platform/av-capture
- https://github.com/timschneeb/RootlessJamesDSP (reported compatibility; evaluate supported routing approach and GPL obligations before reuse).
