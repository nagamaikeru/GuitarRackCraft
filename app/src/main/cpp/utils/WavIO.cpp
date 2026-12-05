/*
 * Copyright (C) 2026 Kamil Lulko <kamil.lulko@gmail.com>
 *
 * This file is part of Guitar RackCraft.
 *
 * Guitar RackCraft is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Guitar RackCraft is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Guitar RackCraft. If not, see <https://www.gnu.org/licenses/>.
 */

#include "WavIO.h"
#include <android/log.h>
#include <algorithm>
#include <cstring>
#include <cmath>
#include <fstream>

#define LOG_TAG "WavIO"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace guitarrackcraft {

bool readWavFile(const std::string& path,
                 std::vector<float>& samples,
                 uint32_t& sampleRate,
                 uint32_t& numChannels) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    if (!file) return false;
    const auto size = file.tellg();
    if (size < std::streamoff(12)) return false;
    const uint64_t fileSize = static_cast<uint64_t>(size);
    file.seekg(0);
    auto u16 = [](const uint8_t* p) -> uint16_t {
        return uint16_t(p[0]) | (uint16_t(p[1]) << 8);
    };
    auto u32 = [](const uint8_t* p) -> uint32_t {
        return uint32_t(p[0]) | (uint32_t(p[1]) << 8) |
               (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
    };
    uint8_t riff[12];
    if (!file.read(reinterpret_cast<char*>(riff), 12) ||
        std::memcmp(riff, "RIFF", 4) || std::memcmp(riff+8, "WAVE", 4)) return false;
    const uint64_t end = 8ULL + u32(riff+4);
    if (end > fileSize || end < 12) return false;
    uint16_t fmt = 0, channels = 0, bits = 0, align = 0;
    uint32_t rate = 0;
    uint64_t dataOffset = 0;
    uint32_t dataSize = 0;
    bool haveFmt = false;
    for (uint64_t offset = 12; offset + 8 <= end;) {
        uint8_t h[8];
        file.seekg(static_cast<std::streamoff>(offset));
        if (!file.read(reinterpret_cast<char*>(h), 8)) return false;
        const uint32_t len = u32(h+4);
        const uint64_t body = offset + 8;
        const uint64_t next = body + len + (len & 1U);
        if (next > end) return false;
        if (!std::memcmp(h,"fmt ",4) && !haveFmt) {
            uint8_t f[40]{};
            if (len < 16 || !file.read(reinterpret_cast<char*>(f), std::min<uint32_t>(len,40))) return false;
            fmt = u16(f); channels = u16(f+2); rate = u32(f+4);
            align = u16(f+12); bits = u16(f+14);
            if (fmt == 0xfffe) {
                const uint8_t guidTail[12] = {0,0,0x10,0,0x80,0,0,0xaa,0,0x38,0x9b,0x71};
                if (len < 40 || u16(f+16) < 22 || 18U + u16(f+16) > len ||
                    !u16(f+18) || u16(f+18) > bits || std::memcmp(f+28,guidTail,12)) return false;
                const uint32_t sub = u32(f+24);
                if (sub != 1 && sub != 3) return false;
                fmt = static_cast<uint16_t>(sub);
                const uint32_t mask = u32(f+20);
                if (channels == 2 && mask != 0 && mask != 3) return false;
            }
            haveFmt = true;
        } else if (!std::memcmp(h,"data",4) && !dataOffset) {
            dataOffset = body; dataSize = len;
        }
        offset = next;
        if (haveFmt && dataOffset) break;
    }
    if (!haveFmt || !dataOffset || !rate || rate > 768000 || (channels != 1 && channels != 2) ||
        !((fmt == 1 && (bits == 16 || bits == 24 || bits == 32)) || (fmt == 3 && bits == 32)) ||
        align != channels * (bits / 8) || !dataSize || dataSize % align) return false;
    const size_t bytesPerSample = bits / 8;
    const size_t count = dataSize / bytesPerSample;
    if (count > kMaxWavSamples) return false;
    file.seekg(static_cast<std::streamoff>(dataOffset));
    std::vector<float> decoded(count);
    // Decode in bounded chunks rather than allocating another full-size raw buffer.
    std::vector<uint8_t> raw(4096 * bytesPerSample);
    for (size_t base = 0; base < count;) {
        const size_t n = std::min<size_t>(4096, count - base);
        if (!file.read(reinterpret_cast<char*>(raw.data()), n * bytesPerSample)) return false;
        for (size_t i=0; i<n; ++i) {
            const uint8_t* p = raw.data()+i*bytesPerSample;
            if (fmt == 3) {
                const uint32_t v = u32(p);
                float x;
                std::memcpy(&x, &v, sizeof(x));
                if (!std::isfinite(x)) return false;
                decoded[base+i] = x;
            } else {
                uint32_t v = bits == 16 ? u16(p) : bits == 24 ?
                    (uint32_t(p[0]) | (uint32_t(p[1])<<8) | (uint32_t(p[2])<<16)) : u32(p);
                const int64_t full = int64_t(1) << bits;
                const int64_t sign = full / 2;
                const int64_t signedValue = v >= sign ? int64_t(v) - full : int64_t(v);
                decoded[base+i] = static_cast<float>(double(signedValue)/double(sign));
            }
        }
        base += n;
    }
    samples.swap(decoded);
    sampleRate = rate;
    numChannels = channels;
    return true;
}

bool writeWavFile(const std::string& path,
                  const std::vector<float>& samples,
                  uint32_t sampleRate,
                  uint32_t numChannels) {
    std::ofstream file(path, std::ios::binary);
    if (!file.is_open()) {
        LOGE("Cannot create file: %s", path.c_str());
        return false;
    }

    uint16_t bitsPerSample = 16;
    uint32_t dataSize = static_cast<uint32_t>(samples.size() * (bitsPerSample / 8));
    uint32_t fileSize = 36 + dataSize;

    WavHeader header;
    std::memcpy(header.riff, "RIFF", 4);
    header.fileSize = fileSize - 8;
    std::memcpy(header.wave, "WAVE", 4);
    std::memcpy(header.fmt, "fmt ", 4);
    header.fmtSize = 16;
    header.audioFormat = 1;
    header.numChannels = static_cast<uint16_t>(numChannels);
    header.sampleRate = sampleRate;
    header.byteRate = sampleRate * numChannels * bitsPerSample / 8;
    header.blockAlign = static_cast<uint16_t>(numChannels * bitsPerSample / 8);
    header.bitsPerSample = bitsPerSample;
    std::memcpy(header.data, "data", 4);
    header.dataSize = dataSize;

    file.write(reinterpret_cast<const char*>(&header), sizeof(WavHeader));

    std::vector<int16_t> intSamples(samples.size());
    for (size_t i = 0; i < samples.size(); ++i) {
        float clamped = std::max(-1.0f, std::min(1.0f, samples[i]));
        intSamples[i] = static_cast<int16_t>(clamped * 32767.0f);
    }

    file.write(reinterpret_cast<const char*>(intSamples.data()), dataSize);

    return true;
}

} // namespace guitarrackcraft
