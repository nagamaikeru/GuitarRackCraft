# SPARTA Binauraliser compatibility experiment

Unofficial Windows x64 VST3 for testing GuitarRackCraft/Wine/FEX. Not a new GuitarRackCraft APK. Do not install alongside the official Binauraliser in the same rack/scan folder: the VST3 class ID is unchanged.

Sources: [SPARTA v1.8.2](https://github.com/leomccormack/SPARTA/tree/5c728f72e434d3e2ac78c517aeb17f767060b271), [Spatial Audio Framework](https://github.com/leomccormack/Spatial_Audio_Framework/tree/18fd5aba46e20787b51f28f7197a68506c965c07), [JUCE](https://github.com/juce-framework/JUCE/tree/29396c22c93392d6738e021b83196283d6e4d850), [OpenBLAS v0.3.30](https://github.com/OpenMathLib/OpenBLAS/tree/993fad6aebbce34a97d3f8c34d6d79d35b64cc48). Original licenses apply. Corresponding modified source and build recipe are in the separate workflow artifact.

Changes: static OpenBLAS CORE2, C LAPACK/LAPACKE, single-threaded with locking, no MKL/IPP, SAF SIMD or fast math. Embedded SOFA reader retained, optional NetCDF disabled (SAF default). OSC and DSP algorithms unchanged. Progress 60% = VBAP generation, 70% = compression, 80% = HRIR filterbank conversion, 90% = DFE. No claim of device compatibility or bit-identical output.

Use the entire .vst3 bundle. Remove previous SPARTA instance before testing. Start at 48 kHz with built-in HRIR. Export normal diagnostic JSON and note the progress bar if still stuck. Build script requires Windows, VS 2022 C++ tools, CMake, Git and tar.

Build repair: OpenBLAS v0.3.30 MSVC static library exports DllMain, conflicting with JUCE. The build recipe renames the two conditional definitions and callback references in memory.c without removing attach/detach logic. Before compiling SPARTA, link a small DLL with its own DllMain and run a CBLAS matrix multiplication and LAPACKE solve smoke test. This tests native Windows linkage and basic arithmetic, not Wine/FEX compatibility.
