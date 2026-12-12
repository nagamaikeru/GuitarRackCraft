param([Parameter(Mandatory=$true)][string]$Root)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$Root = [IO.Path]::GetFullPath($Root)
$sp = Join-Path $Root 'sparta'
$ob = Join-Path $Root 'openblas'
$prefix = Join-Path $Root 'blas-install'
$out = Join-Path $Root 'output'
New-Item -ItemType Directory -Force $Root,$out | Out-Null

# Pin upstream and verify exact source and submodule commits.
git clone --depth 1 --branch v1.8.2 https://github.com/leomccormack/SPARTA.git $sp
if ((git -C $sp rev-parse HEAD) -ne '5c728f72e434d3e2ac78c517aeb17f767060b271') { throw 'Unexpected SPARTA commit' }
git -C $sp -c 'url.https://github.com/.insteadOf=git@github.com:' submodule update --init --recursive --depth 1
$saf = Join-Path $sp 'SDKs/Spatial_Audio_Framework'
if ((git -C $saf rev-parse HEAD) -ne '18fd5aba46e20787b51f28f7197a68506c965c07') { throw 'Unexpected SAF commit' }
if ((git -C (Join-Path $sp 'SDKs/JUCE') rev-parse HEAD) -ne '29396c22c93392d6738e021b83196283d6e4d850') { throw 'Unexpected JUCE commit' }
git clone --depth 1 --branch v0.3.30 https://github.com/OpenMathLib/OpenBLAS.git $ob
if ((git -C $ob rev-parse HEAD) -ne '993fad6aebbce34a97d3f8c34d6d79d35b64cc48') { throw 'Unexpected OpenBLAS commit' }

# Static OpenBLAS is embedded in a JUCE DLL. The upstream MSVC entry point
# collides with JUCE's DllMain. Rename only the OpenBLAS routine and its TLS
# callback references, preserving its attach/detach and cleanup behavior.
$memory = Join-Path $ob 'driver/others/memory.c'
$mem = Get-Content $memory -Raw
if ([regex]::Matches($mem,'\bBOOL APIENTRY DllMain\(').Count -ne 2) { throw 'Unexpected OpenBLAS entry point definitions' }
$mem = [regex]::Replace($mem,'\bDllMain\b','openblas_embedded_dll_main')
Set-Content -Path $memory -Value $mem -Encoding utf8
# Static, baseline x86-64 OpenBLAS, C LAPACK/LAPACKE, no Fortran runtime.
$blasargs = @(
  '-S', $ob, '-B', "$Root/blas-build", '-G', 'Visual Studio 17 2022', '-A', 'x64',
  "-DCMAKE_INSTALL_PREFIX=$prefix", '-DBUILD_SHARED_LIBS=OFF', '-DBUILD_STATIC_LIBS=ON',
  '-DTARGET=CORE2', '-DDYNAMIC_ARCH=OFF', '-DUSE_THREAD=OFF', '-DUSE_LOCKING=ON',
  '-DUSE_OPENMP=OFF', '-DNOFORTRAN=ON', '-DC_LAPACK=ON',
  '-DBUILD_WITHOUT_LAPACK=OFF', '-DBUILD_WITHOUT_LAPACKE=OFF',
  '-DNO_AVX=ON', '-DNO_AVX2=ON', '-DNO_AVX512=ON', '-DBUILD_TESTING=OFF'
)
cmake @blasargs
cmake --build "$Root/blas-build" --config Release --parallel 4
cmake --install "$Root/blas-build" --config Release
$lib = Get-ChildItem "$prefix/lib" -File | Where-Object { $_.Name -match '^(lib)?openblas.*\.lib$' } | Select-Object -First 1
if (!$lib) { throw 'OpenBLAS static library not found' }
# OpenBLAS v0.3.30 installs headers under include/openblas on MSVC.
$blasHeaders = @("$prefix/include/openblas", "$prefix/include") | Where-Object {
  (Test-Path "$_/cblas.h") -and (Test-Path "$_/lapacke.h")
} | Select-Object -First 1
if (!$blasHeaders) { throw 'OpenBLAS CBLAS/LAPACKE headers not found' }
Write-Host "Using OpenBLAS headers: $blasHeaders"

# Fail early on duplicate DLL entry points / missing BLAS or LAPACKE symbols,
# before the expensive SAF/JUCE/plugin build. A real DLL and executable check
# also exercise the linked library on the Windows runner (not Wine/FEX).
$probe = Join-Path $Root 'blas-probe'
New-Item -ItemType Directory -Force $probe | Out-Null
@'
cmake_minimum_required(VERSION 3.15)
project(blas_probe C)
add_library(blas_probe SHARED probe.c)
target_include_directories(blas_probe PRIVATE "${BLAS_HEADERS}")
target_link_libraries(blas_probe PRIVATE "${BLAS_LIB}")
# MSVC needs LAPACKE configuration for its native complex types.
target_compile_definitions(blas_probe PRIVATE HAVE_LAPACK_CONFIG_H)
add_executable(blas_check check.c)
target_link_libraries(blas_check PRIVATE blas_probe)
'@ | Set-Content "$probe/CMakeLists.txt" -Encoding utf8
@'
#include <windows.h>
#include <cblas.h>
#include <lapacke.h>
#include <math.h>
BOOL WINAPI DllMain(HINSTANCE h, DWORD reason, LPVOID reserved) { return TRUE; }
__declspec(dllexport) int check_blas(void) {
    float a = 2.0f, b = 3.0f, c = 0.0f;
    cblas_sgemm(CblasRowMajor,CblasNoTrans,CblasNoTrans,1,1,1,1.0f,&a,1,&b,1,0.0f,&c,1);
    float matrix = 2.0f, rhs = 8.0f;
    lapack_int pivot = 0;
    int result = LAPACKE_sgesv(LAPACK_ROW_MAJOR,1,1,&matrix,1,&pivot,&rhs,1);
    return (fabsf(c-6.0f)<1e-5f && result==0 && fabsf(rhs-4.0f)<1e-5f) ? 0 : 1;
}
'@ | Set-Content "$probe/probe.c" -Encoding utf8
@'
__declspec(dllimport) int check_blas(void);
int main(void) { return check_blas(); }
'@ | Set-Content "$probe/check.c" -Encoding utf8
cmake -S $probe -B "$Root/blas-probe-build" -G 'Visual Studio 17 2022' -A x64 "-DBLAS_HEADERS=$blasHeaders" "-DBLAS_LIB=$($lib.FullName)"
cmake --build "$Root/blas-probe-build" --config Release --parallel 4
& "$Root/blas-probe-build/Release/blas_check.exe"
Write-Host 'BLAS DLL link and numerical smoke test passed'

# Retain original class ID, SOFA reader, OSC and DSP.
$pluginCmake = Join-Path $sp 'audio_plugins/_SPARTA_binauraliser_/CMakeLists.txt'
$cm = Get-Content $pluginCmake -Raw
$cm = $cm -replace 'COPY_PLUGIN_AFTER_BUILD\s+TRUE','COPY_PLUGIN_AFTER_BUILD     FALSE'
Set-Content -Path $pluginCmake -Value $cm -Encoding utf8
$src = Join-Path $saf 'examples/src/binauraliser/binauraliser_internal.c'
$c = Get-Content $src -Raw
function Replace-Once([string]$s,[string]$old,[string]$new) {
  if ([regex]::Matches($s,[regex]::Escape($old)).Count -ne 1) { throw "Source mismatch: $old" }
  return $s.Replace($old,$new)
}
$c = Replace-Once $c '/* compress VBAP table (i.e. remove the zero elements) */' @'
/* compress VBAP table (i.e. remove the zero elements) */
    strcpy(pData->progressBarText,"Compressing interpolation table");
    pData->progressBar0_1 = 0.70f;
'@
$c = Replace-Once $c '/* convert hrirs to filterbank coefficients */' @'
/* convert hrirs to filterbank coefficients */
    strcpy(pData->progressBarText,"Converting HRIRs to filterbank");
'@
$old = [regex]::Escape('pData->progressBar0_1 = 0.6f;') + '\s+(?=pData->hrtf_fb = realloc1d)'
if ([regex]::Matches($c,$old).Count -ne 1) { throw 'Filterbank progress marker missing' }
$c = [regex]::Replace($c,$old,("pData->progressBar0_1 = 0.80f;" + [Environment]::NewLine + '    '))
Set-Content -Path $src -Value $c -Encoding utf8

# Each source anchor was checked against the pinned SAF revision.
# Apply only instrumentation; keep all original numerical operations.
$patches = Get-Content "$PSScriptRoot/filterbank-progress.json" -Raw | ConvertFrom-Json
foreach ($patch in $patches) {
  $target = Join-Path $saf $patch.path
  $body = (Get-Content $target -Raw).Replace([string][char]13+[string][char]10,[string][char]10)
  foreach ($edit in $patch.edits) {
    $body = Replace-Once $body $edit.old $edit.replacement
  }
  Set-Content -Path $target -Value $body -Encoding utf8
}

# GUI-only compatibility changes; preserve test 5 SAF/DSP patch recipe.
$guiPatches = Get-Content "$PSScriptRoot/gui-compat.json" -Raw | ConvertFrom-Json
foreach ($patch in $guiPatches) {
  $patchRoot = if ($patch.root -eq 'juce') { Join-Path $sp 'SDKs/JUCE' } else { $sp }
  $target = Join-Path $patchRoot $patch.path
  $body = (Get-Content $target -Raw).Replace([string][char]13+[string][char]10,[string][char]10)
  foreach ($edit in $patch.edits) {
    $body = Replace-Once $body $edit.old $edit.replacement
  }
  Set-Content -Path $target -Value $body -Encoding utf8
}

$cmargs = @(
  '-S', $sp, '-B', "$Root/sparta-build", '-G', 'Visual Studio 17 2022', '-A', 'x64',
  '-DBUILD_PLUGIN_FORMAT_VST2=OFF', '-DBUILD_PLUGIN_FORMAT_VST3=ON',
  '-DSAF_PERFORMANCE_LIB=SAF_USE_OPEN_BLAS_AND_LAPACKE',
  "-DOPENBLAS_LIBRARY=$($lib.FullName)", "-DLAPACKE_LIBRARY=$($lib.FullName)",
  "-DOPENBLAS_HEADER_PATH=$blasHeaders", "-DLAPACKE_HEADER_PATH=$blasHeaders",
  '-DSAF_ENABLE_SOFA_READER_MODULE=ON', '-DSAF_ENABLE_NETCDF=OFF',
  '-DSAF_USE_INTEL_IPP=OFF', '-DSAF_USE_FFTW=OFF', '-DSAF_ENABLE_SIMD=OFF',
  '-DSAF_USE_FAST_MATH_FLAG=OFF', '-DSAF_BUILD_TESTS=OFF', '-DBUILD_SHARED_LIBS=OFF'
)
cmake @cmargs
cmake --build "$Root/sparta-build" --config Release --target sparta_binauraliser_VST3 --parallel 4
$bundle = Get-ChildItem "$Root/sparta-build" -Directory -Recurse -Filter 'sparta_binauraliser.vst3' | Select-Object -First 1
if (!$bundle) { throw 'VST3 bundle not found' }
$pe = Get-ChildItem $bundle.FullName -File -Recurse -Filter '*.vst3' | Select-Object -First 1
if (!$pe) { throw 'VST3 binary missing' }
$bytes = [IO.File]::ReadAllBytes($pe.FullName)
$offset = [BitConverter]::ToInt32($bytes,60)
if ($bytes[0] -ne 77 -or $bytes[1] -ne 90 -or [BitConverter]::ToUInt32($bytes,$offset) -ne 0x4550 -or [BitConverter]::ToUInt16($bytes,$offset+4) -ne 0x8664) { throw 'Not a Windows x64 PE' }
Copy-Item $bundle.FullName $out -Recurse
Copy-Item "$PSScriptRoot/README.md" $out
Get-FileHash $pe.FullName -Algorithm SHA256 | Select-Object Algorithm,Hash | ConvertTo-Json | Set-Content "$out/binary-sha256.json"
Copy-Item "$PSScriptRoot/build.ps1","$PSScriptRoot/README.md","$PSScriptRoot/filterbank-progress.json","$PSScriptRoot/gui-compat.json" $Root
tar -czf "$Root/source.tar.gz" --exclude=.git -C $Root sparta openblas build.ps1 README.md filterbank-progress.json gui-compat.json
