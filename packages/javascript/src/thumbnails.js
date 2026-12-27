// Thumbnails kept beside the files (spec/thumbnails.md, version 1): their names, which keys are reserved, the picture
// size and the staleness rule. Pure functions; making and decoding the picture is the app's job.
import { createHash } from 'node:crypto';

export const VERSION = 1;
export const FOLDER = '.zofle-thumbs/';
export const RESERVED_PREFIX = '.zofle-';
export const CONTENT_TYPE = 'image/jpeg';
export const LONG_SIDE_PX = 400;
export const SMALL_LONG_SIDE_PX = 320;
export const QUALITY_START = 80;
export const QUALITY_STEPS = Object.freeze([80, 70, 60, 50]);
export const TARGET_MAX_BYTES = 40 * 1024;
export const WRITER_MAX_BYTES = 96 * 1024;
export const READER_MAX_BYTES = 256 * 1024;
export const MAX_META_BYTES = 1024;
export const FIRST_VIEW_MAX_SOURCE_BYTES = 20 * 1024 * 1024;
export const STALE_AFTER_MS = 3_600_000;
export const MISSING_RETRY_MS = 86_400_000;
export const LOCAL_CACHE_DEFAULT_BYTES = 200 * 1024 * 1024;

/** The thumbnail's key for the file `key` (exactly as listed, no normalization) of `size` bytes. */
export function name(key, size) {
  if (!Number.isSafeInteger(size) || size < 0) throw new RangeError('size must be a non-negative integer');
  const hex = createHash('sha256').update('zofle-thumb-v1\n').update(Buffer.from(key, 'utf8')).update(`\n${size}`).digest('hex');
  return `${FOLDER}v${VERSION}/${hex.slice(0, 2)}/${hex}.jpg`;
}

/** App data (first path segment starts with `.zofle-`): never listed, searched, counted or thumbnailed. */
export const isReserved = (key) => key.split('/', 1)[0].startsWith(RESERVED_PREFIX);

/** Whether the file may have a thumbnail: not a folder entry, not reserved, not empty. */
export const eligible = (key, size) => size > 0 && key !== '' && !key.endsWith('/') && !isReserved(key);

/** `items` (CloudStore items) without reserved keys: use on every list, search result and count. */
export const visible = (items) => items.filter((i) => !isReserved(i.path));

/** The thumbnail of a CloudStore item, or null when it can have none. */
export function nameFor(item) {
  if (item.kind !== 'file' || item.size == null || !eligible(item.path, item.size)) return null;
  return name(item.path, item.size);
}

/** Pixel size for a width x height source (after orientation): long side `longSide`, never upscaled. */
export function scaledSize(width, height, longSide = LONG_SIDE_PX) {
  if (!(width > 0 && height > 0)) throw new RangeError('size must be positive');
  const long = Math.max(width, height);
  if (long <= longSide) return [width, height];
  const scale = longSide / long;
  return [width >= height ? longSide : Math.max(1, Math.round(width * scale)), height > width ? longSide : Math.max(1, Math.round(height * scale))];
}

/** Whether a thumbnail written at `thumbModified` may be made again for a file modified at `fileModified`
 *  (Date, ISO string or epoch ms): it is more than an hour older. */
export const isStale = (thumbModified, fileModified) => new Date(fileModified) - new Date(thumbModified) > STALE_AFTER_MS;
