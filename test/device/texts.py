"""texts.py UI.xml -> the visible texts on screen, for the test log."""
import sys
import xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
    t = [(n.get("text") or n.get("content-desc") or "").strip() for n in root.iter("node")]
    print(" | ".join(x for x in t if x)[:600])
except Exception as e:
    print(f"(no dump: {e})")
