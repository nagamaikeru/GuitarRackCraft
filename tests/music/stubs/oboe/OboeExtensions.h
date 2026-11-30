#pragma once
#include "Oboe.h"
namespace oboe { struct OboeExtensions {
    static void setMMapEnabled(bool) {}
    static bool isMMapSupported() { return false; }
    static bool isMMapEnabled() { return false; }
    static bool isMMapUsed(AudioStream*) { return false; }
}; }
