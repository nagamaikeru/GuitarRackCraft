#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
python3 - "$tmp" <<'PY'
import struct as s, pathlib, sys
out=pathlib.Path(sys.argv[1])
def chunk(k,v): return k+s.pack('<I',len(v))+v+(b'\0' if len(v)%2 else b'')
def make(name,bits,fmt=1,ext=False,odd=False,ch=2,mask=3,nan=False):
    n=bits//8; rate=48000
    f=s.pack('<HHIIHH',65534 if ext else fmt,ch,rate,rate*ch*n,ch*n,bits)
    if ext: f+=s.pack('<HHII',22,bits,mask,fmt)+bytes.fromhex('00001000800000aa00389b71')
    values=[.5,0,0,-.5] if ch==2 else [0]*ch*2
    if nan: values[0]=float('nan')
    data=b''.join(s.pack('<f',v) if fmt==3 else int(v*(1<<(bits-1))).to_bytes(n,'little',signed=True) for v in values)
    body=b'WAVE'+(chunk(b'JUNK',b'abc') if odd else b'')+chunk(b'fmt ',f)+chunk(b'data',data)
    (out/name).write_bytes(b'RIFF'+s.pack('<I',len(body))+body)
make('pcm16.wav',16); make('pcm24.wav',24); make('pcm32.wav',32); make('float32.wav',32,3)
make('ext24.wav',24,ext=True); make('extfloat.wav',32,3,True); make('oddchunk.wav',16,odd=True)
make('surround.wav',16,ch=6); make('badmask.wav',24,ext=True,mask=12); make('nan.wav',32,3,nan=True)
(out/'truncated.wav').write_bytes((out/'pcm16.wav').read_bytes()[:-1]); (out/'badformat.wav').write_bytes(b'not a wave file')
PY
${CXX:-g++} -std=c++17 -Wall -Wextra -Werror -Itests/music/stubs -Iapp/src/main/cpp tests/music/test_music.cpp app/src/main/cpp/utils/WavIO.cpp -o "$tmp/test_music"
"$tmp/test_music" "$tmp"
${CXX:-g++} -std=c++17 -pthread -Itests/music/stubs -Iapp/src/main/cpp tests/music/test_routing.cpp app/src/main/cpp/engine/AudioEngine.cpp app/src/main/cpp/engine/AudioRecorder.cpp app/src/main/cpp/plugin/PluginChain.cpp app/src/main/cpp/utils/WavIO.cpp -o "$tmp/test_routing"
"$tmp/test_routing" "$tmp"
${CXX:-g++} -std=c++17 -Wall -Wextra -Werror -Ivsthost_lib/src/main/cpp tests/music/test_continuity.cpp -o "$tmp/test_continuity"
"$tmp/test_continuity"

${CXX:-g++} -std=c++17 -Wall -Wextra -Werror -Iapp/src/main/cpp tests/music/test_headphone.cpp -o "$tmp/test_headphone"
"$tmp/test_headphone"

# Installer bootstrap uses the real launcher against a local fake Wine binary.
${CXX:-g++} -std=c++20 -pthread -Itests/music/stubs -Ivsthost_lib/src/main/cpp tests/music/test_installer_boot.cpp vsthost_lib/src/main/cpp/launcher/WineHostProcess.cpp -ldl -o "$tmp/test_installer_boot"
"$tmp/test_installer_boot" "$tmp"
