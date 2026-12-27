# Thumbnails (`.zofle-thumbs/`), version 1

Small preview pictures of cloud files, kept in the same root (bucket) as the files, so every device and every app
that uses this library can draw a tile without downloading the original. Machine-readable constants:
[`thumbnails.json`](thumbnails.json). Name fixtures: [`../fixtures/thumbnails/names.json`](../fixtures/thumbnails/names.json),
checked by `python conformance/thumbnails.py`.

The words MUST, SHOULD and MAY are used as in RFC 2119.

## 1. Where they live and how they are named

A thumbnail belongs to one file, identified by its **key** (the path inside the root, exactly as the listing returns
it) and its **size** in bytes. The name is computed from those two alone, so a device that has only the listing can
find the thumbnail with one GET, and a device that uploads a file can name its thumbnail before the upload ends.

```
digest = SHA-256( "zofle-thumb-v1" + LF + key as UTF-8 bytes + LF + size as decimal ASCII )
hex    = lowercase hex of digest (64 characters)
name   = ".zofle-thumbs/v1/" + hex[0:2] + "/" + hex + ".jpg"
```

- LF is the single byte `0x0A`. The size has no sign, no leading zeros and no separators (`0`, `1234567`).
- The key is used byte for byte: no Unicode normalization, no case folding, no trimming of slashes or spaces.
  `café.jpg` written with a composed `é` (NFC, `c3 a9`) and with `e` + combining accent (NFD, `65 cc 81`) are two
  different keys in S3 and get two different thumbnails. Use the key from the listing, never one rebuilt from a local
  file name.
- The thumbnail folder is always at the top of the root, also when an app works inside a sub-folder of the root.
  The key in the name is the full key from the top of the root (`photos/2026/beach.jpg`, not `beach.jpg`).
- The two hex characters after `v1/` spread the names over 256 folders for stores that keep folders on disk.
- Folder entries (keys ending in `/`) and reserved keys (section 5) never get a thumbnail. A file of size 0 gets none.
- A same-size replacement made by another tool keeps the old name and can show the old picture until it is
  refreshed (section 4, "stale"). Replacements made by an app that follows this spec always rewrite the thumbnail.

## 2. The picture

- JPEG, baseline, 8-bit sRGB, 4:2:0 chroma. Every device and browser decodes it and every platform can write it
  without extra code.
- The long side is **400 px**, the short side keeps the aspect ratio (rounded, at least 1 px). Sources smaller than
  that keep their size: never upscale.
- Orientation is applied to the pixels (an EXIF-rotated phone photo is upright in the thumbnail). The thumbnail
  carries no EXIF, XMP, ICC profile, GPS or maker notes: only the pixels and the metadata segment of section 3.
- Writers start at quality 80. A result above 96 KiB (`writer_max_bytes`) is written again at a lower quality (70,
  60, 50), then at 320 px. The target is at most 40 KiB; section 7 has the measured sizes.
- Readers MUST ignore a thumbnail above 256 KiB (`reader_max_bytes`) or one that does not decode, and show the type
  icon instead.
- What gets a thumbnail is up to the device that makes it: pictures (JPEG, PNG, HEIC/HEIF, WebP, GIF first frame,
  RAW when the platform decodes it), videos (one frame), PDFs (first page) and audio with embedded cover art are the
  usual ones. Video frame: the one at min(1 s, half the length); a writer MAY take a later frame when that one is
  nearly black.

## 3. Metadata inside the thumbnail

Facts about the source travel inside the JPEG, so they survive packed uploads, copies and providers that drop or
limit object metadata. One COM segment (marker `0xFF 0xFE`) placed before the first SOS: right after the APP0 (JFIF)
segment when there is one, else right after SOI. Its payload is the bytes `zofle-thumb` + `0x00`, then a UTF-8 JSON
object of at most 1024 bytes:

```json
{"v":1,"kind":"image","size":3481234,"w":4032,"h":3024,"taken":"2026-07-14T18:02:11+02:00"}
```

| Field | Type | Meaning |
|---|---|---|
| `v` | integer, required | `1` |
| `kind` | string, required | `image`, `video`, `audio`, `pdf` or `other` |
| `size` | integer, required | source size in bytes; equal to the size in the name |
| `w`, `h` | integer | source width and height in pixels, after orientation |
| `duration_ms` | integer | video or audio length |
| `taken` | string | date taken, `YYYY-MM-DDTHH:MM:SS`, with `Z` or `+HH:MM` when the offset is known |
| `pages` | integer | PDF page count |

Readers ignore unknown fields and a `v` they do not know (the picture still shows). A thumbnail with no segment, or
one that does not parse, still shows; the facts are then unknown. A `size` that differs from the listed size means the
thumbnail is not for this file: ignore it.

The object itself is uploaded with `Content-Type: image/jpeg` and needs no object metadata.

## 4. Keeping thumbnails in step

| When the app... | it also... |
|---|---|
| uploads a file | uploads the thumbnail after the file's upload completed (file first, so a thumbnail never points at nothing). In a packed upload the thumbnail goes in the same pack, under its thumbnail name, after the file. |
| replaces a file | always rewrites the thumbnail; when the size changed, deletes the thumbnail of the old size. |
| deletes a file | deletes the thumbnail after the file. A missing thumbnail is not an error. |
| moves or renames a file (copy, then delete) | after the copy succeeded, copies the thumbnail to the name for the new key (same size); after the source was deleted, deletes the old thumbnail. No thumbnail: nothing to do. A folder move does this per file. |
| copies a file | copies the thumbnail to the name for the new key. |

- A failed thumbnail step never fails the user's action and is not shown as an error. A thumbnail left behind is
  harmless: nothing lists it, and it is named after a key + size that no longer exist.
- **First view.** Files put there by other tools have no thumbnail. When a tile is shown, a device that already has
  the original (it just downloaded or opened it, or it holds a local copy) or can fetch it cheaply (a picture up to
  20 MiB) MAY make the thumbnail and upload it for the other devices. Larger files and videos keep the type icon
  until the person opens them. Never download a whole folder or root just to make thumbnails.
- **View-only.** On a view-only share, with a read-only key, or after a thumbnail write was refused (permission
  denied), a device never writes thumbnails to that root; it reads the ones there and keeps what it makes in its own
  local cache only. One refusal marks the root view-only for the session: no retries.
- **Stale.** A device MAY make a thumbnail again (when it may write) when the thumbnail's Last-Modified is more than
  one hour older than the file's.
- **Missing.** A thumbnail that is not there (404) shows the type icon. Remember the miss: ask again after the file's
  size or modified time changed, or after 24 hours, not on every scroll.
- **Clean-up.** An app MAY remove thumbnails that no listed file maps to, only on a root it may write, only after a
  complete listing of that root. Never required.

## 5. Hidden from lists, search and counts

Keys whose first path segment starts with `.zofle-` are reserved for app data (`.zofle-thumbs/`, and others such as
an upload inbox). Apps MUST leave them out of every list, search result, file and folder count, folder size, "folder
is empty" check, select-all, download-all and move-all, and recent-files list. A delimiter listing of the top of the
root returns `.zofle-thumbs/` as a folder: hide it too. They never get thumbnails. A reserved key is detected on the
key itself, before any decoding: first segment = everything before the first `/` (the whole key when there is none).

The storage a provider reports for a root includes the thumbnails; app totals of the person's files do not.

## 6. Local cache

Each device keeps downloaded and self-made thumbnails in a size-limited local cache (default 200 MiB, least recently
used goes first), keyed by thumbnail name + the file's modified time from the listing, so a replacement of the same
size is fetched again. The cache is disposable: lost = fetched again. Requests for thumbnails are signed like any
other request; signed links and authorization headers are never logged or shown.

## 7. Measured sizes

See [thumbnails-sizes.md](thumbnails-sizes.md).
