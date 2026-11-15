// Reads what the store needs from an APK stored in R2, without loading the whole file:
// a few range reads find the zip's central directory; AndroidManifest.xml (binary XML) gives the package,
// version, SDK levels, features and permissions; resources.arsc turns @string / @mipmap references into the
// app's real name and icon file.

const ATTR = {
  label: 0x01010001,
  icon: 0x01010002,
  name: 0x01010003,
  drawable: 0x01010199,
  minSdkVersion: 0x0101020c,
  versionCode: 0x0101021b,
  versionName: 0x0101021c,
  targetSdkVersion: 0x01010270,
  required: 0x0101028e,
  roundIcon: 0x0101052c,
};

const TYPE = { REFERENCE: 0x01, STRING: 0x03, INT_FIRST: 0x10, INT_LAST: 0x1f, COLOR_FIRST: 0x1c, COLOR_LAST: 0x1f };
const MAX_ICON_BYTES = 1024 * 1024;

export const KNOWN_ABIS = ['arm64-v8a', 'armeabi-v7a', 'x86_64', 'x86'];
export const PLATFORMS = ['phone', 'tv', 'wear', 'auto'];

const u16 = (b, o) => b[o] | (b[o + 1] << 8);
const u32 = (b, o) => (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16) | (b[o + 3] << 24)) >>> 0;

async function range(bucket, key, offset, length) {
  const obj = await bucket.get(key, { range: { offset, length } });
  if (!obj) throw new Error('APK not found in storage');
  return new Uint8Array(await obj.arrayBuffer());
}

async function inflateRaw(bytes) {
  const stream = new Blob([bytes]).stream().pipeThrough(new DecompressionStream('deflate-raw'));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}

/** The APK's zip directory: name → {method, compSize, size, local}. */
async function openZip(bucket, key, size) {
  const tailLen = Math.min(size, 65557);
  const tail = await range(bucket, key, size - tailLen, tailLen);
  let eocd = -1;
  for (let i = tail.length - 22; i >= 0; i--) {
    if (u32(tail, i) === 0x06054b50) { eocd = i; break; }
  }
  if (eocd < 0) throw new Error('Not a valid APK (no zip directory found)');
  const cd = await range(bucket, key, u32(tail, eocd + 16), u32(tail, eocd + 12));
  const dec = new TextDecoder();
  const entries = new Map();
  for (let p = 0; p + 46 <= cd.length && u32(cd, p) === 0x02014b50;) {
    const nameLen = u16(cd, p + 28);
    entries.set(dec.decode(cd.subarray(p + 46, p + 46 + nameLen)), {
      method: u16(cd, p + 10), compSize: u32(cd, p + 20), size: u32(cd, p + 24), local: u32(cd, p + 42),
    });
    p += 46 + nameLen + u16(cd, p + 30) + u16(cd, p + 32);
  }
  return {
    names: [...entries.keys()],
    entry: (name) => entries.get(name),
    async read(name) {
      const e = entries.get(name);
      if (!e) return null;
      const lh = await range(bucket, key, e.local, 30);
      const data = await range(bucket, key, e.local + 30 + u16(lh, 26) + u16(lh, 28), e.compSize);
      if (e.method === 0) return data;
      if (e.method === 8) return inflateRaw(data);
      throw new Error(`Unsupported compression method ${e.method}`);
    },
  };
}

function readStringPool(b, start) {
  const headerSize = u16(b, start + 2);
  const count = u32(b, start + 8);
  const flags = u32(b, start + 16);
  const stringsStart = u32(b, start + 20);
  const utf8 = (flags & 0x100) !== 0;
  const dec = new TextDecoder();
  const strings = new Array(count);
  for (let i = 0; i < count; i++) {
    let p = start + stringsStart + u32(b, start + headerSize + i * 4);
    if (utf8) {
      p += (b[p] & 0x80) ? 2 : 1; // character count
      let len = b[p];
      if (len & 0x80) { len = ((len & 0x7f) << 8) | b[p + 1]; p += 2; } else p += 1;
      strings[i] = dec.decode(b.subarray(p, p + len));
    } else {
      let len = u16(b, p);
      if (len & 0x8000) { len = ((len & 0x7fff) << 16) | u16(b, p + 2); p += 4; } else p += 2;
      let s = '';
      for (let j = 0; j < len; j++) s += String.fromCharCode(u16(b, p + j * 2));
      strings[i] = s;
    }
  }
  return strings;
}

/** Walks Android binary XML and returns its elements with their attributes. */
function parseAxml(b) {
  if (u16(b, 0) !== 0x0003) throw new Error('Not Android binary XML');
  let strings = [];
  let resIds = [];
  const elements = [];
  let p = u16(b, 2);
  while (p + 8 <= b.length) {
    const type = u16(b, p);
    const size = u32(b, p + 4);
    if (size < 8) break;
    if (type === 0x0001) strings = readStringPool(b, p);
    else if (type === 0x0180) resIds = Array.from({ length: (size - 8) / 4 }, (_, i) => u32(b, p + 8 + i * 4));
    else if (type === 0x0102) {
      const ext = p + 16;
      const attrStart = u16(b, ext + 8);
      const attrSize = u16(b, ext + 10) || 20;
      const attrs = [];
      for (let i = 0; i < u16(b, ext + 12); i++) {
        const a = ext + attrStart + i * attrSize;
        const nameIdx = u32(b, a + 4);
        const raw = u32(b, a + 8);
        const dataType = b[a + 15];
        const data = u32(b, a + 16);
        attrs.push({
          name: strings[nameIdx], resId: resIds[nameIdx], dataType, data,
          str: raw !== 0xffffffff ? strings[raw] : (dataType === TYPE.STRING ? strings[data] : undefined),
          int: dataType >= TYPE.INT_FIRST && dataType <= TYPE.INT_LAST ? data : undefined,
        });
      }
      elements.push({ tag: strings[u32(b, ext + 4)], attrs });
    } else if (type === 0x0103) {
      // End of an element: kept (without a tag) so nesting can be rebuilt, e.g. vector <group>s.
      elements.push({ end: strings[u32(b, p + 16 + 4)], attrs: [] });
    }
    p += size;
  }
  return elements;
}

const attr = (el, name, id) => el.attrs.find((a) => a.name === name || (id && a.resId === id));

/** Parses resources.arsc into resource id → [{ density, language, dataType, data }], plus its string pool. */
function parseArsc(b) {
  if (u16(b, 0) !== 0x0002) return null;
  const values = new Map();
  let globalStrings = [];
  let p = u16(b, 2);
  while (p + 8 <= b.length) {
    const type = u16(b, p);
    const size = u32(b, p + 4);
    if (size < 8) break;
    if (type === 0x0001) globalStrings = readStringPool(b, p);
    else if (type === 0x0200) {
      const pkgId = u32(b, p + 8);
      const end = p + size;
      let q = p + u16(b, p + 2);
      while (q + 8 <= end) {
        const t = u16(b, q);
        const tSize = u32(b, q + 4);
        if (tSize < 8) break;
        if (t === 0x0201) readTypeChunk(b, q, pkgId, values);
        q += tSize;
      }
    }
    p += size;
  }
  return { values, strings: globalStrings };
}

function readTypeChunk(b, q, pkgId, values) {
  const hs = u16(b, q + 2);
  const typeId = b[q + 8];
  const flags = b[q + 9];
  const count = u32(b, q + 12);
  const entriesStart = u32(b, q + 16);
  const config = q + 20;
  const language = u16(b, config + 8);
  const density = u16(b, config + 14);
  const offsets = q + hs;
  const sparse = flags & 0x01;
  const offset16 = flags & 0x02;
  const add = (index, offset) => {
    const e = q + entriesStart + offset;
    const eFlags = u16(b, e + 2);
    let dataType;
    let data;
    if (eFlags & 0x0008) { // compact entry: data type in the high byte of flags
      dataType = eFlags >> 8;
      data = u32(b, e + 4);
    } else {
      if (eFlags & 0x0001) return; // complex (bag) entry: not needed here
      const v = e + u16(b, e);
      dataType = b[v + 3];
      data = u32(b, v + 4);
    }
    const id = ((pkgId & 0xff) << 24) | (typeId << 16) | index;
    let list = values.get(id >>> 0);
    if (!list) values.set(id >>> 0, (list = []));
    list.push({ density, language, dataType, data });
  };
  for (let i = 0; i < count; i++) {
    if (sparse) {
      add(u16(b, offsets + i * 4), u16(b, offsets + i * 4 + 2) * 4);
    } else if (offset16) {
      const o = u16(b, offsets + i * 2);
      if (o !== 0xffff) add(i, o * 4);
    } else {
      const o = u32(b, offsets + i * 4);
      if (o !== 0xffffffff) add(i, o);
    }
  }
}

/** The resource's default-language string, following references. */
function resolveString(res, id, depth = 0) {
  const list = res?.values.get(id >>> 0);
  if (!list || depth > 5) return undefined;
  const pick = list.find((v) => v.language === 0) || list[0];
  if (pick.dataType === TYPE.STRING) return res.strings[pick.data];
  if (pick.dataType === TYPE.REFERENCE) return resolveString(res, pick.data, depth + 1);
  return undefined;
}

/** Every file a drawable / mipmap resource points to, with its screen density. */
function resolveFiles(res, id, depth = 0) {
  const list = res?.values.get(id >>> 0);
  if (!list || depth > 5) return [];
  return list.flatMap((v) => {
    if (v.dataType === TYPE.STRING) return [{ path: res.strings[v.data], density: v.density }];
    if (v.dataType === TYPE.REFERENCE) return resolveFiles(res, v.data, depth + 1);
    return [];
  });
}

function resolveColor(res, id, depth = 0) {
  const list = res?.values.get(id >>> 0);
  if (!list || depth > 5) return null;
  const pick = list.find((v) => v.language === 0) || list[0];
  if (pick.dataType >= TYPE.COLOR_FIRST && pick.dataType <= TYPE.COLOR_LAST) return pick.data;
  if (pick.dataType === TYPE.REFERENCE) return resolveColor(res, pick.data, depth + 1);
  return null;
}

const isBitmap = (p) => /\.(png|webp|jpe?g)$/i.test(p);
const contentType = (p) => /\.webp$/i.test(p) ? 'image/webp' : /\.jpe?g$/i.test(p) ? 'image/jpeg' : 'image/png';
// 0 = default, 0xfffe = anydpi, 0xffff = nodpi: rank them below real densities.
const densityRank = (d) => (d === 0xfffe || d === 0xffff ? 1 : d);

/** The highest-density bitmap among [files], read from the APK. */
async function bestBitmap(zip, files) {
  const bitmaps = files.filter((f) => isBitmap(f.path) && zip.entry(f.path))
    .sort((a, b) => densityRank(b.density) - densityRank(a.density));
  for (const f of bitmaps) {
    if (zip.entry(f.path).size > MAX_ICON_BYTES) continue;
    const bytes = await zip.read(f.path);
    if (bytes) return { bytes, contentType: contentType(f.path) };
  }
  return null;
}

// ---- VectorDrawable → SVG -------------------------------------------------------------------------------

const VATTR = {
  width: 0x01010159, height: 0x01010155, viewportWidth: 0x01010402, viewportHeight: 0x01010403,
  fillColor: 0x01010404, pathData: 0x01010405, strokeColor: 0x01010406, strokeWidth: 0x01010407,
  strokeLineCap: 0x0101040b, strokeLineJoin: 0x0101040c, strokeMiterLimit: 0x0101040d,
  rotation: 0x01010326, pivotX: 0x010101b5, pivotY: 0x010101b6, scaleX: 0x01010324, scaleY: 0x01010325,
  translateX: 0x010103fa, translateY: 0x010103fb, alpha: 0x0101031f, fillAlpha: 0x010104cc, strokeAlpha: 0x010104cb,
  fillType: 0x0101051e,
};
const f32 = (bits) => { const dv = new DataView(new ArrayBuffer(4)); dv.setUint32(0, bits); return dv.getFloat32(0); };
// Android complex dimension (dp etc.) → number; only the magnitude matters here.
const dim = (data) => ((data & 0xffffff00) >> 8) * [1, 1 / 128, 1 / 32768, 1 / 8388608][(data >> 4) & 3];
const num = (a) => !a ? undefined : a.dataType === 0x04 ? f32(a.data) : a.dataType === 0x05 ? dim(a.data)
  : a.int !== undefined ? a.int : a.str !== undefined ? parseFloat(a.str) : undefined;
const xmlEsc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&apos;' }[c]));
const safePath = (s) => (typeof s === 'string' && /^[0-9MmLlHhVvCcSsQqTtAaZzEe.,\s+-]*$/.test(s) ? s : null);

/** ARGB int → "#rrggbb" plus opacity 0..1. */
const argb = (c) => ({ hex: '#' + (c & 0xffffff).toString(16).padStart(6, '0'), alpha: ((c >>> 24) & 0xff) / 255 });

function colorOf(res, a) {
  if (!a) return null;
  if (a.dataType >= TYPE.COLOR_FIRST && a.dataType <= TYPE.COLOR_LAST) return argb(a.data);
  if (a.dataType === TYPE.REFERENCE) { const c = resolveColor(res, a.data); return c == null ? null : argb(c); }
  if (a.str && /^#[0-9a-f]{3,8}$/i.test(a.str)) {
    let h = a.str.slice(1);
    if (h.length <= 4) h = [...h].map((x) => x + x).join('');
    const v = parseInt(h, 16);
    return h.length === 8 ? argb(v) : argb(0xff000000 | v);
  }
  return null; // theme attributes, gradients, colour state lists: not drawn
}

/** Converts a parsed <vector> to SVG markup sized to its viewport; null when it isn't a vector. */
function vectorToSvgInner(elements, res) {
  const root = elements.find((e) => e.tag);
  if (root?.tag !== 'vector') return null;
  const vw = num(attr(root, 'viewportWidth', VATTR.viewportWidth)) || 24;
  const vh = num(attr(root, 'viewportHeight', VATTR.viewportHeight)) || 24;
  let out = '';
  for (const e of elements.slice(elements.indexOf(root) + 1)) {
    if (e.end === 'group') { out += '</g>'; continue; }
    if (e.end) continue;
    const g = (n) => attr(e, n, VATTR[n]);
    if (e.tag === 'group') {
      const tx = num(g('translateX')) || 0, ty = num(g('translateY')) || 0;
      const px = num(g('pivotX')) || 0, py = num(g('pivotY')) || 0;
      const sx = num(g('scaleX')) ?? 1, sy = num(g('scaleY')) ?? 1, rot = num(g('rotation')) || 0;
      // Android order: translate, then rotate and scale around the pivot.
      out += `<g transform="translate(${tx + px} ${ty + py}) rotate(${rot}) scale(${sx} ${sy}) translate(${-px} ${-py})">`;
    } else if (e.tag === 'path') {
      const d = safePath(g('pathData')?.str);
      if (!d) continue;
      const fill = colorOf(res, g('fillColor'));
      const stroke = colorOf(res, g('strokeColor'));
      const fa = (num(g('fillAlpha')) ?? 1) * (fill?.alpha ?? 1);
      const sa = (num(g('strokeAlpha')) ?? 1) * (stroke?.alpha ?? 1);
      const caps = ['butt', 'round', 'square'];
      const joins = ['miter', 'round', 'bevel'];
      let p = `<path d="${xmlEsc(d)}" fill="${fill ? fill.hex : 'none'}"`;
      if (fill && fa < 1) p += ` fill-opacity="${fa.toFixed(3)}"`;
      if (g('fillType')?.int === 1 || g('fillType')?.str === 'evenOdd') p += ' fill-rule="evenodd"';
      if (stroke) {
        p += ` stroke="${stroke.hex}" stroke-width="${num(g('strokeWidth')) || 0}"`;
        if (sa < 1) p += ` stroke-opacity="${sa.toFixed(3)}"`;
        const cap = g('strokeLineCap')?.int; if (cap !== undefined && caps[cap]) p += ` stroke-linecap="${caps[cap]}"`;
        const join = g('strokeLineJoin')?.int; if (join !== undefined && joins[join]) p += ` stroke-linejoin="${joins[join]}"`;
      }
      out += p + '/>';
    }
    // <clip-path> and gradients are rare in launcher icons and are skipped.
  }
  return { vw, vh, body: out };
}

async function drawableToSvgLayer(zip, res, id, size) {
  // A colour, a bitmap or a vector, scaled to size×size.
  const c = resolveColor(res, id);
  if (c != null) { const { hex, alpha } = argb(c); return `<rect width="${size}" height="${size}" fill="${hex}"${alpha < 1 ? ` fill-opacity="${alpha}"` : ''}/>`; }
  for (const f of resolveFiles(res, id).filter((x) => /\.xml$/i.test(x.path))) {
    const bytes = await zip.read(f.path);
    if (!bytes) continue;
    let els;
    try { els = parseAxml(bytes); } catch { continue; }
    const v = vectorToSvgInner(els, res);
    if (v) return `<svg x="0" y="0" width="${size}" height="${size}" viewBox="0 0 ${v.vw} ${v.vh}" preserveAspectRatio="none">${v.body}</svg>`;
  }
  return null;
}

/**
 * The launcher icon: a bitmap when the APK has one; for an adaptive icon, its foreground bitmap plus background
 * colour; otherwise an SVG converted from the vector drawings (adaptive icons are cropped to their visible area).
 */
async function extractIcon(zip, res, iconIds) {
  for (const id of iconIds) {
    if (!id) continue;
    const files = resolveFiles(res, id);
    const direct = await bestBitmap(zip, files);
    if (direct) return { ...direct, background: null, adaptive: false };
    for (const xml of files.filter((f) => /\.xml$/i.test(f.path))) {
      const bytes = await zip.read(xml.path);
      if (!bytes) continue;
      let elements;
      try { elements = parseAxml(bytes); } catch { continue; }
      const top = elements.find((e) => e.tag)?.tag;
      if (top === 'vector') {
        const v = vectorToSvgInner(elements, res);
        if (v) return svgIcon(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${v.vw} ${v.vh}">${v.body}</svg>`);
      }
      if (top !== 'adaptive-icon') continue;
      const ref = (tag) => {
        const a = elements.find((e) => e.tag === tag);
        const d = a && attr(a, 'drawable', ATTR.drawable);
        return d && d.dataType === TYPE.REFERENCE ? d.data : null;
      };
      const fgId = ref('foreground');
      const bgId = ref('background');
      const fgBitmap = fgId ? await bestBitmap(zip, resolveFiles(res, fgId)) : null;
      if (fgBitmap) return { ...fgBitmap, background: bgId ? resolveColor(res, bgId) : null, adaptive: true };
      // Vector layers: draw both on the 108×108 adaptive canvas and keep the visible 72×72 middle.
      const bg = bgId ? await drawableToSvgLayer(zip, res, bgId, 108) : null;
      const fg = fgId ? await drawableToSvgLayer(zip, res, fgId, 108) : null;
      if (fg) return svgIcon(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="18 18 72 72">${bg || ''}${fg}</svg>`);
    }
  }
  return null;
}

const svgIcon = (svg) => ({ bytes: new TextEncoder().encode(svg), contentType: 'image/svg+xml', background: null, adaptive: false });

/**
 * Which devices the APK targets, from its <uses-feature> entries:
 * TV needs android.software.leanback, Wear android.hardware.type.watch, Auto android.hardware.type.automotive.
 * A feature marked required="false" means it also runs on phones.
 */
function platformsFrom(features) {
  const map = {
    'android.software.leanback': 'tv',
    'android.hardware.type.watch': 'wear',
    'android.hardware.type.automotive': 'auto',
  };
  const required = features.filter((f) => f.required && map[f.name]).map((f) => map[f.name]);
  if (required.length) return [...new Set(required)];
  const optional = features.filter((f) => !f.required && map[f.name]).map((f) => map[f.name]);
  return ['phone', ...new Set(optional)];
}

export async function readApkInfo(bucket, key, size) {
  const zip = await openZip(bucket, key, size);
  const manifestBytes = await zip.read('AndroidManifest.xml');
  if (!manifestBytes) throw new Error('The file has no AndroidManifest.xml. Is it an APK?');
  let elements;
  try { elements = parseAxml(manifestBytes); } catch { throw new Error('AndroidManifest.xml is not binary XML'); }

  const manifest = elements.find((e) => e.tag === 'manifest');
  const app = elements.find((e) => e.tag === 'application');
  const usesSdk = elements.find((e) => e.tag === 'uses-sdk');
  const info = {
    packageName: manifest && attr(manifest, 'package')?.str,
    versionCode: manifest && (attr(manifest, 'versionCode', ATTR.versionCode)?.int ?? Number(attr(manifest, 'versionCode', ATTR.versionCode)?.str)),
    versionName: manifest && (attr(manifest, 'versionName', ATTR.versionName)?.str ?? attr(manifest, 'versionName', ATTR.versionName)?.int?.toString()),
    minSdk: usesSdk ? (attr(usesSdk, 'minSdkVersion', ATTR.minSdkVersion)?.int ?? null) : null,
    targetSdk: usesSdk ? (attr(usesSdk, 'targetSdkVersion', ATTR.targetSdkVersion)?.int ?? null) : null,
    permissions: [...new Set(elements.filter((e) => e.tag === 'uses-permission' || e.tag === 'uses-permission-sdk-23')
      .map((e) => attr(e, 'name', ATTR.name)?.str).filter(Boolean))].sort(),
    features: elements.filter((e) => e.tag === 'uses-feature').map((e) => {
      const r = attr(e, 'required', ATTR.required);
      return { name: attr(e, 'name', ATTR.name)?.str, required: r ? (r.int === undefined ? r.str !== 'false' : r.int !== 0) : true };
    }).filter((f) => f.name),
  };
  if (!info.packageName) throw new Error('Could not read the package name from the APK');
  if (!Number.isFinite(info.versionCode)) throw new Error('Could not read the version code from the APK');

  // Native code lives in lib/<abi>/; an APK without it runs on every CPU (abis = []).
  const abis = new Set();
  for (const n of zip.names) {
    const m = n.match(/^lib\/([^/]+)\/[^/]+\.so$/);
    if (m) abis.add(m[1]);
  }
  info.abis = [...abis].sort((a, b) => KNOWN_ABIS.indexOf(a) - KNOWN_ABIS.indexOf(b));
  info.platforms = platformsFrom(info.features);

  // Name and icon: the manifest usually points into resources.arsc.
  let res = null;
  try {
    const arsc = await zip.read('resources.arsc');
    if (arsc) res = parseArsc(arsc);
  } catch { res = null; }
  const label = app && attr(app, 'label', ATTR.label);
  if (label?.dataType === TYPE.REFERENCE) info.label = resolveString(res, label.data);
  else if (label?.str) info.label = label.str;
  try {
    const iconRef = (n, id) => { const a = app && attr(app, n, id); return a?.dataType === TYPE.REFERENCE ? a.data : null; };
    info.icon = await extractIcon(zip, res, [iconRef('icon', ATTR.icon), iconRef('roundIcon', ATTR.roundIcon)]);
  } catch { info.icon = null; }
  return info;
}

// For local debugging.
export const _debug = { openZip, parseArsc, parseAxml, resolveFiles, attr, ATTR, TYPE };
