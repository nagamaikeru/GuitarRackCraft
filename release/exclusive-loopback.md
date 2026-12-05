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
