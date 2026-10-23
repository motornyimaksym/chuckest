# Image fixtures provenance (P15, F044)

All fixtures in this directory were generated for this repository by
`python3` + Pillow 12.1.1 (PIL) on 2026-10-22, committed in the same commit as
this file. They are synthetic test inputs — no external images, no personal data.

| File | Purpose | Generator output | Size (bytes) | SHA-256 (first 16 hex) |
| --- | --- | --- | --- | --- |
| `alpha-grid.png` | F045 transparency: 4 opaque colored quarters + 4 fully transparent quarters (64x64 RGBA) | `Image.new("RGBA", (64,64))` + rectangles | 223 | ff93e5a785126fe1 |
| `opaque-red.png` | F044 opaque PNG baseline (64x64 RGB) | `Image.new("RGB", (64,64), (200,30,30))` | 155 | b4fb98390ce0c3a0 |
| `photo.jpg` | F044 JPEG baseline (320x240, vertical gradient) | per-row line draws | 3426 | 1fba441aa14ee588 |
| `pattern.webp` | F044 supported WebP (64x64 RGBA, lossless) | per-pixel checks | 456 | 578b5716b73f7f88 |
| `tiny.png` | F044 tiny image (2x2 RGB) | `Image.new("RGB", (2,2))` | 79 | 391bd6997c169f75 |
| `large.png` | F044 large dimensions (4096x4096) — must be downscaled by the bounded decoder | 4096x4096 mostly-blank PNG | 58640 | 246a9750b4d271de |
| `corrupted.png` | F044 undecodable bytes — must fall back, not crash | 64 non-image bytes (0x00, 0x25, …) | 64 | 17ff3615c8f2285b |

Verification commands (run from repo root):

```bash
python3 - <<'EOF'
from PIL import Image
import hashlib, os
for f in sorted(os.listdir("chuckest/src/androidTest/assets/images")):
    if not f.endswith((".png", ".jpg", ".webp")): continue
    p = os.path.join("chuckest/src/androidTest/assets/images", f)
    im = Image.open(p); im.load()
    print(f, im.format, im.size, im.mode, len(open(p,'rb').read()))
EOF
```
