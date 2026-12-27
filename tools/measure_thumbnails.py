"""Thumbnail bytes per spec/thumbnails.md: long side 400, orientation applied, baseline JPEG 4:2:0, no EXIF.

    python tools/measure_thumbnails.py SOURCE_DIR OUT_DIR   (needs Pillow; files named v* or w* count as video frames)
"""
import io, json, sys, statistics, pathlib
from PIL import Image, ImageOps
src = pathlib.Path(sys.argv[1]); out = pathlib.Path(sys.argv[2])
def thumb(im, side=400, q=80, fmt="JPEG"):
    im = ImageOps.exif_transpose(im).convert("RGB")
    w, h = im.size; s = min(1.0, side / max(w, h))
    im = im.resize((max(1, round(w * s)), max(1, round(h * s))), Image.LANCZOS)
    b = io.BytesIO()
    if fmt == "JPEG": im.save(b, "JPEG", quality=q, subsampling=2, optimize=False, progressive=False)
    else: im.save(b, "WEBP", quality=q, method=4)
    return b.getvalue(), im.size
rows = []
for f in sorted(src.glob("*")):
    if f.suffix.lower() not in (".jpg", ".png"): continue
    with Image.open(f) as im:
        sw, sh = ImageOps.exif_transpose(im).size
        r = {"file": f.name, "kind": "video frame" if f.name[0] in "vw" else "photo", "src_bytes": f.stat().st_size, "src_wh": [sw, sh]}
        for q in (70, 80, 85):
            data, wh = thumb(im, q=q); r[f"jpg{q}"] = len(data); r["wh"] = wh
            if q == 80: (out / (f.stem + "-q80.jpg")).write_bytes(data)
        r["webp75"] = len(thumb(im, q=75, fmt="WEBP")[0])
        rows.append(r)
json.dump(rows, open(out / "sizes.json", "w"), indent=1)
for kind in ("photo", "video frame"):
    rs = [r for r in rows if r["kind"] == kind]
    if not rs: continue
    print(f"## {kind}: {len(rs)}")
    for k in ("jpg70", "jpg80", "jpg85", "webp75"):
        v = sorted(r[k] for r in rs)
        print(f"{k}: min {v[0]/1024:.1f} KiB, median {statistics.median(v)/1024:.1f}, mean {statistics.mean(v)/1024:.1f}, max {v[-1]/1024:.1f}")
for r in rows: print(r["file"], r["kind"], r["src_wh"], r["src_bytes"], r["wh"], r["jpg80"])
