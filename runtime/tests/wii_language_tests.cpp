#include "kartpad/system/wii_language.h"
#include <iostream>

int main() {
    using namespace KartPad::System;
    unsigned failures = 0;
    auto check = [&](bool value, const char *message) {
        if (!value) { std::cerr << message << '\n'; ++failures; }
    };
    check(WiiLanguageFromCode("en") == 1, "English is 1");
    check(WiiLanguageFromCode("de") == 2, "German is 2");
    check(WiiLanguageFromCode("fr") == 3, "French is 3");
    check(WiiLanguageFromCode("es") == 4, "Spanish is 4");
    check(WiiLanguageFromCode("it") == 5, "Italian is 5");
    check(WiiLanguageFromCode("FR") == 3, "upper case is accepted");
    check(WiiLanguageFromCode("") == 1 && WiiLanguageFromCode("xx") == 1 && WiiLanguageFromCode("fra") == 1,
          "unknown codes fall back to English");
    unsetenv(kLanguageEnvironment);
    check(WiiLanguageFromEnvironment() == 1, "English without the setting");
    setenv(kLanguageEnvironment, "fr", 1);
    check(WiiLanguageFromEnvironment() == 3, "environment selects French");
    setenv(kLanguageEnvironment, "ja", 1);
    check(WiiLanguageFromEnvironment() == 1, "a language the game lacks falls back to English");
    unsetenv(kLanguageEnvironment);
    return failures ? 1 : 0;
}
