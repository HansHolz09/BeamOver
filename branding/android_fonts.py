#!/usr/bin/env python3
"""Makes the two fonts in androidApp/src/main/res/font from the full variable fonts of Google Fonts (SIL OFL 1.1).

  curl -Lo flex.ttf 'https://raw.githubusercontent.com/google/fonts/main/ofl/googlesansflex/GoogleSansFlex%5BROND,opsz,slnt,wdth,wght%5D.ttf'
  curl -Lo sans.ttf 'https://raw.githubusercontent.com/google/fonts/main/ofl/googlesans/GoogleSans%5BGRAD,opsz,wght%5D.ttf'
  pip install fonttools && python3 branding/android_fonts.py flex.ttf sans.ttf

Only the letters BeamOver's languages need (and Vietnamese, for device names) and the weights 400 to 700 stay in:
about 80 KB in the APK instead of 9 MB.
"""
import sys
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

OUT = "androidApp/src/main/res/font/"
LATIN = [*range(0x20, 0x7F), *range(0xA0, 0x180), 0x192, 0x1A0, 0x1A1, 0x1AF, 0x1B0, *range(0x218, 0x21C), *range(0x300, 0x330),
         *range(0x1EA0, 0x1EFA), *range(0x2010, 0x2040), 0x20AC, 0x2122, *range(0x2190, 0x2194), 0x2212, 0x2248, 0x2260, 0x2264, 0x2265]
CYRILLIC = [*range(0x400, 0x460), 0x490, 0x491, 0x20B4, 0x20BD, 0x2116]


def make(source, target, letters, axes, features):
    font = TTFont(source)
    options = subset.Options()
    options.layout_features = features
    options.name_IDs = [0, 1, 2, 3, 4, 5, 6, 13, 14]  # copyright and license stay in the file, as the OFL asks
    options.name_languages = [0x409]
    options.hinting = False
    options.notdef_outline = True
    options.drop_tables += ["DSIG", "STAT"]
    subsetter = subset.Subsetter(options)
    subsetter.populate(unicodes=letters)
    subsetter.subset(font)
    instancer.instantiateVariableFont(font, axes).save(OUT + target)


make(sys.argv[1], "google_sans_flex_rounded.ttf", LATIN, {"opsz": 24, "wdth": 100, "slnt": 0, "ROND": 100, "wght": (400, 700)},
     ["kern", "liga", "calt", "ccmp", "locl", "mark", "mkmk", "tnum"])
make(sys.argv[2], "google_sans_cyrillic.ttf", CYRILLIC, {"GRAD": 0, "opsz": 18, "wght": (400, 700)}, ["kern", "ccmp", "locl", "mark"])
