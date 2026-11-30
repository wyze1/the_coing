"""Makes the test pictures: GIFs and a video whose colors the checks look for."""
import subprocess, sys
from pathlib import Path
from PIL import Image

out = Path(sys.argv[1]); out.mkdir(parents=True, exist_ok=True)

def gif(name, colors, size=(240, 427)):
    frames = [Image.new("RGB", size, c) for c in colors]
    frames[0].save(out / name, save_all=True, append_images=frames[1:], duration=400, loop=0)

gif("home.gif", [(255, 0, 255), (0, 255, 255)])   # magenta / cyan
gif("lock.gif", [(255, 255, 0), (0, 255, 0)])     # yellow / green
# orange then purple, 2 s each, looping video
subprocess.run([
    "ffmpeg", "-y", "-loglevel", "error",
    "-f", "lavfi", "-i", "color=c=0xFF8000:s=480x854:d=2:r=30",
    "-f", "lavfi", "-i", "color=c=0x8000FF:s=480x854:d=2:r=30",
    "-filter_complex", "[0][1]concat=n=2:v=1",
    "-c:v", "libx264", "-pix_fmt", "yuv420p", str(out / "home.mp4"),
], check=True)
print("media ready")
