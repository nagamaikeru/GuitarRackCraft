# 0.2.5 exclusive Shizuku routing (experimental)

References inspected: Loundess-PEQ-RootlessJamesDSP (GPL-3.0)
LoopbackAudioPolicy, LoopbackCaptureUserService, LoopbackCaptureClient and
ShellAttribution; Quve (GPL-3.0) AudioLoopbackUserService; Android Realtime
Voice Isolation (MIT) PrivilegedAudioPolicy; AOSP AudioService, AudioPolicy,
AudioPolicyMix and PlaybackActivityMonitor. New implementation is specific
to GRC's existing Float32 VST path and has no imported third-party source.

Exclusive beta uses a selected single UID and media/game/unknown usages;
a genuine shell context and MODIFY_AUDIO_ROUTING; no MediaProjection and no
DynamicsProcessing. No recording or network transmission, no capture policy
override, no all-app fallback. App manifest capture allowance and effective
active player capture policy are checked before registration and repeatedly
during processing. Pure loopback does not automatically enforce all public
capture restrictions, and framework snapshots are not atomic with routing;
this is an experimental path and not a guarantee of source eligibility.
Do not use on sources which prohibit capture. If identity/permissions cannot
be inspected the route fails closed. No attempt to override protected media.
Legacy screen sharing remains available. Android 12+ only for beta.

The original route is restored on stop, service death, lost output, queue
overflow, or failure. Output must open before the policy is registered.
Bluetooth disconnect stops beta capture; automatic resume is not implemented
yet. PCM transport uses synchronous bounded Binder callback and a fixed queue,
rather than an unbounded asynchronous Binder backlog. Both 44.1/48k and
PCM16/Float32 selectable, no silent sample-rate fallback.

Actual Motorola/Xiaomi support, original audio suppression, route cleanup,
capture permissions and track-switch behavior require physical tests.
The unit tests cover UID isolation and PCM block validation, not Android HAL.

## 0.2.6 shell context initialization

Device report GRC-diagnostics (12): two exclusive attempts stopped before policy registration, at shell context IllegalStateException. AOSP ContextImpl (android16-qpr2-release) inherits the container op-package when creating a derived package context. Check real shell package UID and routing permission first; if derived attribution differs, request an independent framework app context for the already verified shell package (no code-loading flags, no attribution-field rewriting, no permission bypass). Recheck identity and permissions before opening a policy. Log individual preflight stages. The device report did not distinguish the exact failed check, so this is a targeted compatibility fix, not a verified device resolution. All source capture checks remain unchanged.

## 0.2.7 remote submix compatibility

GRC-diagnostics (13) reports 3 failed exclusive route attempts; the two complete preflight sequences show verified shell identity and routing permission. All attempts used 48 kHz Float32, no PCM reached the rack. The previous broad route failure code did not distinguish registration from sink creation. AOSP's reference remote submix configuration uses 48 kHz stereo PCM16, as does the inspected Loundess-PEQ loopback example. Use that fixed compatibility baseline for the beta only; preserve the standard/legacy capture preferences and convert interleaved PCM16 to Float32 using the existing converter. This changes capture precision and does not establish the source's native rate. Report each route construction stage, min buffer result, policy registration return code and actual sink format/state. No change to UID scope, source permission checks or rollback policy. The caller owns cleanup of registered policies in finally. No retry that bypasses capture restrictions. Physical device success remains unverified.

## 0.2.8 explicit AudioRecord context

Device log (14) confirms both selected-source trials reached registerAudioPolicy result=0, then createAudioRecordSink returned state=0 while rate/channel/encoding matched. Neither delivered PCM. AOSP AudioPolicy.createAudioRecordSink constructs AudioRecord via its four-argument constructor; AudioRecord delegates to ActivityThread.currentApplication(), rather than the AudioPolicy context. That is a plausible attribution mismatch in a Shizuku user service, not proof of the device's native error. Use AudioRecord.Builder.setContext with the already verified shell package context, and the same registered mix address and stereo PCM16 format. Check the actual record/output-capture permissions before registration; fail closed if denied. No global address fallback, permission changes, source-policy overrides or new capture scope. Existing finally cleanup retains ownership of the policy and recorder. Actual device compatibility remains unverified.

## 0.2.9 experimental high-resolution exclusive capture

Preserve the 0.2.8 verified 48 kHz PCM16 default and the exact single-UID source/capture-permission policy. Separate exclusive-format preferences from legacy capture order. Add explicit 44.1/48/88.2/96/176.4/192 kHz Float32 options (Android API supports up to 192 kHz, with conversion as needed). Request the same selected rate for registered mix, sink, VST and output; reject initialization mismatches and never silently downgrade. User may explicitly return to verified PCM16. Android reference remote submix profiles may be restricted to PCM16/48 kHz or other limited formats; successful AudioRecord format alone is not evidence of native resolution. Log client/device recording configuration (if reported), playback configuration sample rates (if available, no package names), actual processing rate and counts of nonzero samples off the PCM16 grid before EQ/VST. Grid statistics are not effective-bit-depth proof: resampling, gain, dither can produce off-grid values. No changes to native renderer, source authorization, routing scope, automatic fallback or update system. Controlled test signals, actual path inspection and real hardware validation are still required.

## 0.2.10 output failure diagnostics (JSON schema 4)

Diagnostic (16) shows two 48 kHz PCM16 attempts: authorized policy/sink and nonzero input, 19 VST blocks / 9728 rendered frames, zero delivered frames and zero output callbacks, 80 producer waits, then generic IllegalStateException about 525 ms after processing began. A blocked output consumer and offer timeout are plausible, not proven. This release adds immediate numeric snapshots before/after beginLive, first wavPlay, first completed offer and before failure cleanup. Native fields 0–45 unchanged; appended 46–64: current Oboe state (-1 absent, -2 lock busy), reuse decision, state at reuse, open/start result (-9999 not attempted), stream generation, before/after error result (-9999 none), lifetime error count, lifetime callbacks, last callback age ms (-1 none), engine/serving/worker flags, input limit and render target (-1 lock busy), offer rejection code (0 none, 1 stale token, 2 unloaded, 3 EOF, 4 VST error), state before close and lifetime callbacks at open. Lifetime counters survive source reset; historical error fields are not necessarily from current stream. Oboe states/results use enum numeric values. Include app version in JSON. Log fixed exception stages and codes only. No audio samples, arbitrary exception messages, or new permissions. Add host test simulating stopped cached stream and stale token / error callbacks. This release does not change stream reuse, retry, playback, format negotiation, timeouts or capture authorization. Hardware verification required.

## 0.2.11 Wine host diagnostic summary (JSON schema 5)

SPARTA Binauraliser v1.8.2 shows a stuck initialization progress bar near 60% (SAF VBAP interpolation table or HRIR-to-filterbank conversion), and log (18) confirms nonzero capture and zero post-plugin signal while Android callbacks continue. A host worker exception is plausible, not established. Include a bounded structured summary of existing per-host logs at JSON export, with allowlisted exception codes, guest instruction addresses, worker termination, observed (not necessarily unhandled) exceptions, and setup results. Inspect up to 12 most recently modified host logs; scan at most 32 KiB head and 256 KiB tail per file and export up to 96 matching records, counts and omission markers. No raw lines, filenames, paths, registers, exception-object contents or audio. Mark file modification relative to diagnostic recording start; this is not exact event timing. Existing host logs are truncated at each launch and may contain previous runs; export before removing or restarting the stuck plugin. Absence of exception events cannot rule out deadlock, FEX errors not logged by host, or omitted middle records. No changes to processing, capture or exception handling. Parser regression tests added.
