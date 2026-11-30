"""check.py SHOT.png EXPECT  -> exit 0 if the wallpaper's colors fill enough of the screen."""
import json, sys
from PIL import Image

EXPECT = {
    "home_gif": [(255, 0, 255), (0, 255, 255)],
    "lock_gif": [(255, 255, 0), (0, 255, 0)],
    "video": [(255, 128, 0), (128, 0, 255)],
}
path, want = sys.argv[1], sys.argv[2]
im = Image.open(path).convert("RGB")
w, h = im.size
# middle of the screen, away from the status bar, clock, dock and search bar
box = im.crop((int(w * 0.1), int(h * 0.3), int(w * 0.9), int(h * 0.7)))
px = list(box.get_flattened_data() if hasattr(box, "get_flattened_data") else box.getdata())[::7]
def near(p, c, tol=70): return max(abs(p[i] - c[i]) for i in range(3)) <= tol
hits = sum(1 for p in px if any(near(p, c) for c in EXPECT[want]))
black = sum(1 for p in px if max(p) < 25)
ratio = hits / len(px)
ok = ratio >= 0.35
print(json.dumps({"shot": path, "expect": want, "match": round(ratio, 3),
                  "black": round(black / len(px), 3), "ok": ok}))
sys.exit(0 if ok else 1)
