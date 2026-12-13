#!/usr/bin/env python3
"""Writes the launcher's icons (launcher/app/src/main/res/drawable/ic_*.xml) as VectorDrawables.

They are the 24x24 line icons of the old web page (white, 1.9 stroke, round caps), tinted at run time.
Circles are two arcs, rounded rectangles are paths. Run from anywhere; rewrites every ic_*.xml.
"""
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "launcher/app/src/main/res/drawable"
W = "#FFFFFFFF"


def circle(cx, cy, r):
    return f"M{cx - r},{cy}a{r},{r} 0 1,0 {2 * r},0a{r},{r} 0 1,0 {-2 * r},0z"


def rrect(x, y, w, h, r):
    return (f"M{x + r},{y}h{w - 2 * r}a{r},{r} 0 0 1 {r},{r}v{h - 2 * r}a{r},{r} 0 0 1 {-r},{r}"
            f"h{-(w - 2 * r)}a{r},{r} 0 0 1 {-r},{-r}v{-(h - 2 * r)}a{r},{r} 0 0 1 {r},{-r}z")


def stroke(d, width=1.9, alpha=1.0):
    a = f' android:strokeAlpha="{alpha}"' if alpha != 1.0 else ""
    return (f'    <path android:pathData="{d}" android:strokeColor="{W}" android:strokeWidth="{width}"'
            f'{a} android:strokeLineCap="round" android:strokeLineJoin="round"/>\n')


def fill(d):
    return f'    <path android:pathData="{d}" android:fillColor="{W}"/>\n'


def vector(body, rotate=0):
    head = ('<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            '    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">\n')
    if rotate:
        body = f'    <group android:rotation="{rotate}" android:pivotX="12" android:pivotY="12">\n{body}    </group>\n'
    return head + body + "</vector>\n"


PHONE = "M6.5 3.5h3l1.5 4.5-2 1.5a12 12 0 0 0 5.5 5.5l1.5-2 4.5 1.5v3a2 2 0 0 1-2 2A16 16 0 0 1 4.5 5.5a2 2 0 0 1 2-2z"
SPEAKER = "M4 9.5h3.5L12 5.5v13l-4.5-4H4z"
WIFI = ["M12 20h.01", "M9.4 16.4a4 4 0 0 1 5.2 0", "M6 12.8a9 9 0 0 1 12 0", "M2.5 9a14 14 0 0 1 19 0"]

icons = {
    "car": stroke("M5 13l2-5.5A2 2 0 0 1 8.9 6h6.2a2 2 0 0 1 1.9 1.5L19 13M4 13h16v4a1 1 0 0 1-1 1h-1v-2H6v2H5a1 1 0 0 1-1-1v-4z")
           + stroke(circle(7.5, 15.5, 1)) + stroke(circle(16.5, 15.5, 1)),
    "radio": stroke("M4 9h16v10a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V9zM6 9l11-4.5") + stroke(circle(9, 14.5, 2.2))
             + stroke("M14 13h3.5M14 16h3.5"),
    "music": stroke("M9 18V5.5l10-2V16") + stroke(circle(6.5, 18, 2.5)) + stroke(circle(16.5, 16, 2.5)),
    "video": stroke(rrect(3, 5.5, 18, 13, 2.5)) + fill("M10.2 9.5l5 2.5-5 2.5z"),
    "sliders": stroke("M4 7.5h10M18 7.5h2M4 16.5h2M10 16.5h10") + stroke(circle(16, 7.5, 2)) + stroke(circle(8, 16.5, 2)),
    "apps": "".join(stroke(rrect(x, y, 6, 6, 1.5)) for x, y in ((4.5, 4.5), (13.5, 4.5), (4.5, 13.5), (13.5, 13.5))),
    "chevron": stroke("M9.5 6.5l5.5 5.5-5.5 5.5"),
    "chevron_left": stroke("M15 6l-6 6 6 6"),
    "chevron_right": stroke("M9 6l6 6-6 6"),
    "chevron_down": stroke("M7 10l5 5 5-5"),
    "fuel": stroke("M4 20V5a2 2 0 0 1 2-2h6a2 2 0 0 1 2 2v15M3 20h12M6 7h6v4H6zM14 10h2a2 2 0 0 1 2 2v4a1.5 1.5 0 0 0 3 0V8l-3-3", 1.8),
    "prev": fill("M6 6v12h2V6H6zm3.5 6l8.5 6V6l-8.5 6z"),
    "next": fill("M16 6v12h2V6h-2zM6 18l8.5-6L6 6v12z"),
    "play": fill("M8 5v14l11-7z"),
    "pause": fill("M7 5h3.5v14H7zm6.5 0H17v14h-3.5z"),
    "seek_down": fill("M11 18V6l-8.5 6L11 18zm9 0V6l-8.5 6L20 18z"),
    "seek_up": fill("M4 18l8.5-6L4 6v12zm9 0l8.5-6L13 6v12z"),
    "more": fill(circle(5, 12, 1.7)) + fill(circle(12, 12, 1.7)) + fill(circle(19, 12, 1.7)),
    "note": stroke("M9 18V5.5l10-2V16", 1.8) + stroke(circle(6.5, 18, 2.5), 1.8) + stroke(circle(16.5, 16, 2.5), 1.8),
    "phone": fill(PHONE),
    "person": stroke(circle(12, 8, 4), 1.5) + stroke("M4 21a8 8 0 0 1 16 0", 1.5),
    "mic": stroke("M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0zM5 11a7 7 0 0 0 14 0M12 18v3"),
    "mic_off": stroke("M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0zM5 11a7 7 0 0 0 14 0M12 18v3") + stroke("M4 3l16 18"),
    "keypad": stroke("M6 5h.01M12 5h.01M18 5h.01M6 10h.01M12 10h.01M18 10h.01M6 15h.01M12 15h.01M18 15h.01M12 20h.01", 2.8),
    "handset": stroke(rrect(7, 3, 10, 18, 2)) + stroke("M11 18h2"),
    "minimise": stroke("M5 15h4v4M19 9h-4V5M9 15l-5 5M15 9l5-5"),
    "vol_0": stroke(SPEAKER) + stroke("m15.5 9.5 5 5m0-5-5 5"),
    "vol_1": stroke(SPEAKER) + stroke("M15.5 9.5a3.5 3.5 0 0 1 0 5"),
    "vol_2": stroke(SPEAKER) + stroke("M15.5 9.5a3.5 3.5 0 0 1 0 5") + stroke("M18 7a7 7 0 0 1 0 10"),
    "guide": stroke("m12 3 7 17-7-4-7 4z"),
}
for n in range(1, 5):
    icons[f"wifi_{n}"] = "".join(stroke(d, 2.1, 1.0 if i < n else 0.24) for i, d in enumerate(WIFI))

OUT.mkdir(parents=True, exist_ok=True)
for name, body in icons.items():
    (OUT / f"ic_{name}.xml").write_text(vector(body))
(OUT / "ic_hangup.xml").write_text(vector(fill(PHONE), rotate=135))
print(len(icons) + 1, "icons")
