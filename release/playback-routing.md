# Playback routing reliability / 0.2.4

The 0.2.3 device log contained a final 936 ms gap for session 141273,
then 21 seconds of nonzero delivered PCM and VST differences, yet the
listener reported original-only audio. Android's standard public playback
capture creates a LOOP_BACK|RENDER mix; it is not an exclusive output
replacement. Effect control/gain readback alone cannot prove acoustic mute.

This version invalidates old listener confirmations when a player disappears
or its PIID, device IDs or known format change, and checks the Oboe-reported
output device against the selected route while playback runs. It retains
critical event records independently of the periodic sample ring. It does
not claim to solve acoustic muting on Motorola or guarantee acoustic output.
The reported Oboe device is not a physical measurement.

Future exclusive routing evaluation must be limited to a consenting test
source, respect Android capture restrictions and user consent, avoid
unrelated apps, and restore routes on stop, failure, or service death.
AOSP AudioPolicy supports privileged routing; the shell manifest declares
MODIFY_AUDIO_ROUTING. Availability and behavior on Motorola are unverified.
Do not replace the public MediaProjection capture with an unrestricted
privileged capture path.

Acceptance gates before calling this fixed: original absent, processed
audio clearly audible, gain changes effective, repeated track/video switches,
seek/pause/resume, Bluetooth reconnection, background playback, and stop
restores original audio. CI covers software invariants, not these acoustic
conditions. Do not label a session restart as an acoustic success.
