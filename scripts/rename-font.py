#!/usr/bin/env python3
"""Rename the subset face so it is not 'Noto Sans SC'.

THE SIL OPEN FONT LICENSE REQUIRES THIS. Noto Sans SC carries
`Reserved Font Name 'Source'`, and OFL 1.1 says a MODIFIED version must not be
distributed under the reserved name. Shipping a subset still called "Noto Sans SC"
would be a licence violation, so every name record that identifies the font is
rewritten here, before it is bundled.

usage: rename-font.py <font> <family-name>
"""
import sys
from fontTools.ttLib import TTFont

path, family = sys.argv[1], sys.argv[2]
f = TTFont(path)
n = f["name"]

# Drop every identifying record for the given IDs, in every platform/encoding,
# so no stale "Noto"/"Source" string survives anywhere in the table.
for rec in list(n.names):
    if rec.nameID in (1, 3, 4, 6, 16, 17, 18, 20, 21, 22, 25):
        n.removeNames(nameID=rec.nameID)

# Then set the ones a font must have, in Windows Unicode English (3,1,0x409).
n.setName(family, 1, 3, 1, 0x409)                    # family
n.setName("Regular", 2, 3, 1, 0x409)                  # subfamily
n.setName(family + " Regular", 4, 3, 1, 0x409)        # full name
n.setName(family.replace(" ", "") + "-Regular", 6, 3, 1, 0x409)  # postscript
n.setName("Version 1.000", 5, 3, 1, 0x409)            # version
n.setName("grog", 8, 3, 1, 0x409)                     # manufacturer
n.setName("grog text subset — SIL Open Font License 1.1", 10, 3, 1, 0x409)

# The licence has to travel with the font, in the font's own name table too.
n.setName(
    "This font is a SUBSET of Noto Sans SC, cut to the characters grog's "
    "transcripts actually use. It is renamed, as the SIL Open Font License "
    "requires of a modified version, and is licensed under that licence "
    "(SIL OFL 1.1) — see OFL.txt beside it.",
    13, 3, 1, 0x409,
)
n.setName("http://scripts.sil.org/OFL", 14, 3, 1, 0x409)

f.save(path)
print(f"renamed {path} -> {family!r}")
