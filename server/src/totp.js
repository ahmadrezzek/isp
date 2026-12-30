// RFC 6238 time-based one-time passwords (Google Authenticator compatible), HMAC-SHA1, 6 digits, 30 s step.
import { createHmac, randomBytes, timingSafeEqual } from 'node:crypto';

const ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';

export function base32Encode(buf) {
  let bits = 0, value = 0, out = '';
  for (const byte of buf) {
    value = (value << 8) | byte;
    bits += 8;
    while (bits >= 5) { out += ALPHABET[(value >>> (bits - 5)) & 31]; bits -= 5; }
  }
  if (bits > 0) out += ALPHABET[(value << (5 - bits)) & 31];
  return out;
}

export function base32Decode(str) {
  const clean = String(str).toUpperCase().replace(/=+$/, '').replace(/\s/g, '');
  let bits = 0, value = 0;
  const out = [];
  for (const ch of clean) {
    const idx = ALPHABET.indexOf(ch);
    if (idx < 0) throw new Error('invalid base32');
    value = (value << 5) | idx;
    bits += 5;
    if (bits >= 8) { out.push((value >>> (bits - 8)) & 0xff); bits -= 8; }
  }
  return Buffer.from(out);
}

export function newSecret() {
  return base32Encode(randomBytes(20));
}

export function totpAt(secret, timeMs, step = 30, digits = 6) {
  const counter = Math.floor(timeMs / 1000 / step);
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(counter));
  const hmac = createHmac('sha1', base32Decode(secret)).update(msg).digest();
  const offset = hmac[hmac.length - 1] & 0xf;
  const code = ((hmac[offset] & 0x7f) << 24) | (hmac[offset + 1] << 16) | (hmac[offset + 2] << 8) | hmac[offset + 3];
  return String(code % 10 ** digits).padStart(digits, '0');
}

/** Matching time step, or null. Replay prevention is persisted by the owner login handler. */
export function matchedTotpStep(secret,code,timeMs=Date.now()){
  const text=String(code??'').trim();
  if(!/^\d{6}$/.test(text))return null;
  const given=Buffer.from(text);
  let matched=null;
  for(const drift of [-30000,0,30000]){
    const t=timeMs+drift;
    if(t>=0&&timingSafeEqual(Buffer.from(totpAt(secret,t)),given))matched=Math.floor(t/30000);
  }
  return matched;
}

export function verifyTotp(secret,code,timeMs=Date.now()){
  return matchedTotpStep(secret,code,timeMs)!==null;
}

export function otpauthUri(secret, label, issuer = 'ARAM-TEK') {
  return `otpauth://totp/${encodeURIComponent(issuer)}:${encodeURIComponent(label)}?secret=${secret}&issuer=${encodeURIComponent(issuer)}&digits=6&period=30`;
}
