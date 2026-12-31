// Tutorial files are private to the data directory. Only a committed database
// row makes a file reachable, never the original filename or a URL-supplied path.
import { randomBytes } from 'node:crypto';
import { constants, createWriteStream, unlinkSync } from 'node:fs';
import { mkdir, open, unlink } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { RequestError } from './request-auth.js';
import { parseRange } from './releases.js';
import { nowIso } from './util.js';

export const VIDEO_LIMIT = 200 * 1024 * 1024;
const directory = cfg => join(dirname(cfg.dbPath), 'videos');
const filePath = (cfg, key) => {
  if (!/^[0-9a-f]{32}$/.test(key)) throw new Error('Invalid video key');
  return join(directory(cfg), key + '.mp4');
};

export function listVideos(db) {
  return db.prepare('SELECT id, title, size, created_at FROM tutorial_videos ORDER BY id DESC').all();
}

function cleanTitle(value) {
  const title = typeof value === 'string' ? value.trim() : '';
  if (!title || title.length > 120 || /[\x00-\x1f\x7f]/.test(title))
    throw new RequestError(400, 'اكتب عنوانًا للفيديو من 1 إلى 120 حرفًا');
  return title;
}

// Inspect MP4 boxes without buffering media data or depending on a video
// converter. Require a video track, not merely an .mp4 extension or audio.
async function checkMp4(path, size) {
  const file = await open(path, 'r');
  const bad = () => { throw new RequestError(415, 'اختر ملف فيديو MP4 صالحًا'); };
  let boxes = 0, media = false, video = false;
  const header = Buffer.alloc(20);
  async function scan(start, end, parent) {
    for (let pos = start; pos < end;) {
      if (++boxes > 4096 || end - pos < 8) bad();
      const { bytesRead } = await file.read(header, 0, 20, pos);
      if (bytesRead < 8) bad();
      const type = header.toString('latin1', 4, 8);
      let length = header.readUInt32BE(0), offset = 8;
      if (length === 1) {
        if (bytesRead < 16) bad();
        length = Number(header.readBigUInt64BE(8));
        offset = 16;
      } else if (!length) length = end - pos;
      if (length < offset || length > end - pos) bad();
      if (pos === 0 && (type !== 'ftyp' || length < offset + 8)) bad();
      if (parent === '' && type === 'mdat' && length > offset) media = true;
      if (parent === 'mdia' && type === 'hdlr' && length >= offset + 12) {
        const result = await file.read(header, 0, 4, pos + offset + 8);
        if (result.bytesRead === 4 && header.toString('latin1', 0, 4) === 'vide') video = true;
      }
      if ((parent === '' && type === 'moov') || (parent === 'moov' && type === 'trak') ||
          (parent === 'trak' && type === 'mdia')) await scan(pos + offset, pos + length, type);
      pos += length;
    }
  }
  try {
    await scan(0, size, '');
    if (!media || !video) bad();
  } finally { await file.close(); }
}

function change(db, action) {
  db.exec('BEGIN IMMEDIATE');
  try {
    const result = action();
    db.exec('COMMIT');
    return result;
  } catch (error) { db.exec('ROLLBACK'); throw error; }
}

export async function uploadVideo(req, db, cfg, authorize, log) {
  if (req.headers['content-type']?.split(';')[0].trim().toLowerCase() !== 'video/mp4')
    throw new RequestError(415, 'صيغة الفيديو المطلوبة MP4');
  let value;
  try { value = decodeURIComponent(req.headers['x-video-title'] || ''); }
  catch { throw new RequestError(400, 'عنوان الفيديو غير صالح'); }
  const title = cleanTitle(value);
  const limit = cfg.videoMaxBytes ?? VIDEO_LIMIT;
  const tooLarge = () => { throw new RequestError(413, 'حجم الفيديو أكبر من الحد المسموح'); };
  if (Number(req.headers['content-length']) > limit) tooLarge();
  const key = randomBytes(16).toString('hex');
  const path = filePath(cfg, key);
  await mkdir(directory(cfg), { recursive: true, mode: 0o700 });
  let size = 0;
  try {
    // Do not destroy the request socket when the byte limit is exceeded.
    async function* chunks() {
      for await (const chunk of req.iterator({ destroyOnReturn: false })) {
        size += chunk.length;
        if (size > limit) tooLarge();
        yield chunk;
      }
    }
    await pipeline(chunks(), createWriteStream(path, { flags: 'wx', mode: 0o600 }));
    if (!req.complete || !size) throw new RequestError(400, 'لم يكتمل رفع الفيديو');
    await checkMp4(path, size);
    authorize(); // the owner may have logged out during a long upload
    return change(db, () => {
      const { lastInsertRowid: id } = db.prepare(
        'INSERT INTO tutorial_videos(title, file_key, size, created_at) VALUES (?, ?, ?, ?)'
      ).run(title, key, size, nowIso());
      log('video.upload', String(id));
      return { id, title, size };
    });
  } catch (error) {
    if (error.code !== 'EEXIST') await unlink(path).catch(() => {});
    if (error.code === 'ENOSPC') throw new RequestError(507, 'لا توجد مساحة كافية على الخادم');
    throw error;
  }
}

export function renameVideo(db, id, value, log) {
  const title = cleanTitle(value);
  change(db, () => {
    if (!db.prepare('UPDATE tutorial_videos SET title=? WHERE id=?').run(title, id).changes)
      throw new RequestError(404, 'الفيديو غير موجود');
    log('video.rename', String(id));
  });
}

export function deleteVideo(db, cfg, id, log) {
  change(db, () => {
    const row = db.prepare('DELETE FROM tutorial_videos WHERE id=? RETURNING file_key').get(id);
    if (!row) throw new RequestError(404, 'الفيديو غير موجود');
    log('video.delete', String(id));
    try { unlinkSync(filePath(cfg, row.file_key)); }
    catch (error) { if (error.code !== 'ENOENT') throw error; }
  });
}

export async function streamVideo(req, res, db, cfg, id) {
  const row = db.prepare('SELECT file_key, size FROM tutorial_videos WHERE id=?').get(id);
  if (!row) throw new RequestError(404, 'Video not found');
  let file;
  try {
    file = await open(filePath(cfg, row.file_key), constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    const info = await file.stat();
    if (!info.isFile() || info.size !== row.size) throw new RequestError(404, 'Video unavailable');
    const etag = '"' + row.file_key + '"';
    const headers = {
      'Content-Type': 'video/mp4', 'X-Content-Type-Options': 'nosniff',
      'Accept-Ranges': 'bytes', 'Cache-Control': 'no-cache', ETag: etag,
    };
    const range = !req.headers['if-range'] || req.headers['if-range'] === etag
      ? parseRange(req.headers.range, row.size) : null;
    if (range?.invalid) {
      res.writeHead(416, { ...headers, 'Content-Range': 'bytes */' + row.size, 'Content-Length': 0 });
      return res.end();
    }
    const { start, end } = range || { start: 0, end: row.size - 1 };
    headers['Content-Length'] = end - start + 1;
    if (range) headers['Content-Range'] = 'bytes ' + start + '-' + end + '/' + row.size;
    res.writeHead(range ? 206 : 200, headers);
    if (req.method === 'HEAD') return res.end();
    await pipeline(file.createReadStream({ start, end, autoClose: false }), res);
  } catch (error) {
    if (res.headersSent) { res.destroy(); return; } // includes seeking or closing the player
    if (['ENOENT', 'ELOOP'].includes(error.code)) throw new RequestError(404, 'Video unavailable');
    throw error;
  } finally { await file?.close(); }
}
