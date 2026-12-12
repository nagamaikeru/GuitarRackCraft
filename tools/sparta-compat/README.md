# SPARTA Binauraliser compatibility experiment

Unofficial Windows x64 VST3 for testing GuitarRackCraft/Wine/FEX. Not a new GuitarRackCraft APK. Do not install alongside the official Binauraliser in the same rack/scan folder: the VST3 class ID is unchanged.

Sources: [SPARTA v1.8.2](https://github.com/leomccormack/SPARTA/tree/5c728f72e434d3e2ac78c517aeb17f767060b271), [Spatial Audio Framework](https://github.com/leomccormack/Spatial_Audio_Framework/tree/18fd5aba46e20787b51f28f7197a68506c965c07), [JUCE](https://github.com/juce-framework/JUCE/tree/29396c22c93392d6738e021b83196283d6e4d850), [OpenBLAS v0.3.30](https://github.com/OpenMathLib/OpenBLAS/tree/993fad6aebbce34a97d3f8c34d6d79d35b64cc48). Original licenses apply. Corresponding modified source and build recipe are in the separate workflow artifact.

Changes: static OpenBLAS CORE2, C LAPACK/LAPACKE, single-threaded with locking, no MKL/IPP, SAF SIMD or fast math. Embedded SOFA reader retained, optional NetCDF disabled (SAF default). OSC and DSP algorithms unchanged. Progress 60% = VBAP generation, 70% = compression, 80% = HRIR filterbank conversion, 90% = DFE. No claim of device compatibility or bit-identical output.

Use the entire .vst3 bundle. Remove previous SPARTA instance before testing. Start at 48 kHz with built-in HRIR. Export normal diagnostic JSON and note the progress bar if still stuck. Build script requires Windows, VS 2022 C++ tools, CMake, Git and tar.

Build repair: OpenBLAS v0.3.30 MSVC static library exports DllMain, conflicting with JUCE. The build recipe renames the two conditional definitions and callback references in memory.c without removing attach/detach logic. Before compiling SPARTA, link a small DLL with its own DllMain and run a CBLAS matrix multiplication and LAPACKE solve smoke test. This tests native Windows linkage and basic arithmetic, not Wine/FEX compatibility.

## Compatibility test 2: filterbank phase diagnostics
The first compatibility build reached 80% in the user's screenshot. Keep the same BLAS/KissFFT and DSP. The callback is local to the synchronous conversion (no global state, no audio callback instrumentation); existing callers keep the original public function. 80% allocation/entry, 81% reference afSTFT creation, 81.5% input copy, 82% forward transform, 83% destroy, 84% reference energy/allocation, 85% first direction creation, 85.5% copy, 86% forward, 87% destroy, 88% first direction energy/phase, 88.1–89.8% remaining directions, 89.9% conversion completed, 90% DFE, 95% magnitudes. Values indicate entry, not completion. No changes to SOFA, OSC, sample rate, filter equations or host. This is a diagnostic build, not a confirmed fix. Existing artifact remains usable. Source patch recipe included in source archive.
