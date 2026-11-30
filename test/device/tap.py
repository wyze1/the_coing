"""tap.py UI.xml  -> prints 'x y label' for the best wallpaper-picker button to press, or nothing."""
import re, sys
import xml.etree.ElementTree as ET

# Earlier = preferred. The "where" dialog choice beats the first "Set wallpaper" button.
WANT = ["home screen and lock screen", "home screen and lock screens", "home and lock screens", "home and lock screen", "home & lock screens", "home and lock",
        "set wallpaper", "apply", "set"]
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit(0)
best = None
for n in root.iter("node"):
    label = (n.get("text") or n.get("content-desc") or "").strip()
    if not label:
        continue
    low = label.lower()
    for rank, w in enumerate(WANT):
        if low == w or (len(w) > 3 and low.startswith(w)):
            m = re.findall(r"\d+", n.get("bounds", ""))
            if len(m) == 4 and (best is None or rank < best[0]):
                x1, y1, x2, y2 = map(int, m)
                best = (rank, (x1 + x2) // 2, (y1 + y2) // 2, label)
            break
if best:
    print(best[1], best[2], best[3].replace(" ", "_"))
