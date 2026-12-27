"""Thumbnails kept beside the files (spec/thumbnails.md, version 1): their names, which keys are reserved, the picture
size and the staleness rule. Pure functions; making and decoding the picture is the app's job.
"""
import hashlib

VERSION = 1
FOLDER = ".zofle-thumbs/"
RESERVED_PREFIX = ".zofle-"
CONTENT_TYPE = "image/jpeg"
LONG_SIDE_PX = 400
SMALL_LONG_SIDE_PX = 320
QUALITY_START = 80
QUALITY_STEPS = (80, 70, 60, 50)
TARGET_MAX_BYTES = 40 * 1024
WRITER_MAX_BYTES = 96 * 1024
READER_MAX_BYTES = 256 * 1024
MAX_META_BYTES = 1024
FIRST_VIEW_MAX_SOURCE_BYTES = 20 * 1024 * 1024
STALE_AFTER_SECONDS = 3600
MISSING_RETRY_SECONDS = 86400
LOCAL_CACHE_DEFAULT_BYTES = 200 * 1024 * 1024


def name(key, size):
    """The thumbnail's key for the file `key` (exactly as listed, no normalization) of `size` bytes."""
    if isinstance(size, bool) or not isinstance(size, int) or size < 0:
        raise ValueError("size must be a non-negative integer")
    digest = hashlib.sha256(b"zofle-thumb-v1\n" + key.encode("utf-8") + b"\n" + str(size).encode("ascii")).hexdigest()
    return f"{FOLDER}v{VERSION}/{digest[:2]}/{digest}.jpg"


def is_reserved(key):
    """App data (first path segment starts with `.zofle-`): never listed, searched, counted or thumbnailed."""
    return key.split("/", 1)[0].startswith(RESERVED_PREFIX)


def eligible(key, size):
    """Whether the file may have a thumbnail: not a folder entry, not reserved, not empty."""
    return size > 0 and key != "" and not key.endswith("/") and not is_reserved(key)


def visible(items):
    """`items` (CloudStore item dicts) without reserved keys: use on every list, search result and count."""
    return [i for i in items if not is_reserved(i["path"])]


def name_for(item):
    """The thumbnail of a CloudStore item dict, or None when it can have none."""
    size = item.get("size")
    if item.get("kind") != "file" or size is None or not eligible(item["path"], size): return None
    return name(item["path"], size)


def scaled_size(width, height, long_side=LONG_SIDE_PX):
    """Pixel size for a width x height source (after orientation): long side `long_side`, never upscaled."""
    if width <= 0 or height <= 0: raise ValueError("size must be positive")
    longest = max(width, height)
    if longest <= long_side: return width, height
    scale = long_side / longest
    w = long_side if width >= height else max(1, int(width * scale + 0.5))
    h = long_side if height > width else max(1, int(height * scale + 0.5))
    return w, h


def is_stale(thumb_modified, file_modified):
    """Whether a thumbnail written at `thumb_modified` may be made again for a file modified at `file_modified`
    (both epoch seconds): it is more than an hour older."""
    return file_modified - thumb_modified > STALE_AFTER_SECONDS
