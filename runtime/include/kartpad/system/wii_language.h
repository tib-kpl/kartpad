#pragma once

// The Wii console language (SYSCONF IPL.LNG).
//
// Mario Kart Wii (PAL) carries English, German, French, Spanish and Italian text and
// picks one from SCGetLanguage. KartPad has no SYSCONF, so the game always started
// in English. The app sets KARTPAD_LANGUAGE (two-letter code) before the runtime
// starts; this header turns it into the value the SDK returns. Values are the SDK's
// SC_LANG_* constants. English is the answer when the setting is missing or unknown.

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string_view>

namespace KartPad::System {

inline constexpr char kLanguageEnvironment[] = "KARTPAD_LANGUAGE";

struct WiiLanguage {
    const char* code;
    uint32_t value;
};

// The languages the PAL game ships with, in the SDK's numbering.
inline constexpr WiiLanguage kWiiLanguages[] = {
    {"en", 1},
    {"de", 2},
    {"fr", 3},
    {"es", 4},
    {"it", 5},
};

inline constexpr uint32_t kDefaultWiiLanguage = 1;

inline uint32_t WiiLanguageFromCode(std::string_view code) {
    for (const WiiLanguage& language : kWiiLanguages) {
        if (code.size() == 2 && (code[0] | 0x20) == language.code[0] && (code[1] | 0x20) == language.code[1]) {
            return language.value;
        }
    }
    return kDefaultWiiLanguage;
}

inline uint32_t WiiLanguageFromEnvironment() {
    const char* value = std::getenv(kLanguageEnvironment);
    return value == nullptr ? kDefaultWiiLanguage : WiiLanguageFromCode(value);
}

}  // namespace KartPad::System
