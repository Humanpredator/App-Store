// Private app store backend. Every route sits behind Cloudflare Access; the Worker itself has no auth.
//   Admin page:       GET  /                the admin web page
//   Phone app:        GET  /api/apps        published apps, every published version (the phone picks a compatible one).
//                                           Headers X-Device-Model / -Manufacturer / -Sdk / -Abis: the phone is remembered,
//                                           and apps limited to other phones are left out.
//                     GET  /apk/<id>        download one version's APK
//                     GET  /icon/<package>  the app's logo (from its APK, or uploaded by hand)
//   Admin API:        GET  /api/admin/apps  everything, including unpublished uploads
//                     PUT  /api/admin/upload          body = APK bytes   → stored unpublished, details detected
//                     POST /api/admin/upload-url      {url}              → same, the Worker downloads the APK
//                     POST /api/admin/apps/<package>  {name, description, tags, support, isSupport, devices, group, variant}
//                     POST /api/admin/versions/<id>   {versionName, minSdk, abis, platforms, notes, published}
//                     PUT  /api/admin/apps/<package>/icon   body = image → custom logo
//                     DELETE /api/admin/apps/<package>/icon → back to the APK's own logo
//                     POST /api/admin/apps/<package>/reread → read name and logo again from the newest APK
//                     DELETE /api/admin/apps/<package>
//                     DELETE /api/admin/versions/<id>
import adminHtml from './admin.html';
import { readApkInfo, KNOWN_ABIS, PLATFORMS } from './apk.js';

const KEEP_VERSION_CODES = 3; // older version codes of an app (all their CPU variants) are deleted

const json = (data, status = 200) =>
  new Response(JSON.stringify(data), { status, headers: { 'content-type': 'application/json' } });

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

const asList = (v) => (Array.isArray(v) ? v : String(v ?? '').split(',')).map((s) => String(s).trim()).filter(Boolean);
const packages = (v) => asList(v).filter((s) => /^[A-Za-z0-9_.]+$/.test(s));
const tagsOf = (v) => [...new Set(asList(v).map((t) => t.slice(0, 30)))].slice(0, 12);
const abisOf = (v) => asList(v).filter((a) => KNOWN_ABIS.includes(a));
const platformsOf = (v) => {
  const p = asList(v).filter((x) => PLATFORMS.includes(x));
  return p.length ? p : ['phone'];
};
const parse = (s, fallback) => { try { return JSON.parse(s); } catch { return fallback; } };

function versionJson(v, origin) {
  return {
    id: v.id,
    versionCode: v.version_code,
    versionName: v.version_name,
    size: v.size,
    minSdk: v.min_sdk,
    targetSdk: v.target_sdk ?? null,
    permissions: parse(v.permissions, []),
    abis: parse(v.abis, []),
    platforms: parse(v.platforms, ['phone']),
    notes: v.notes || '',
    published: !!v.published,
    sourceUrl: v.source_url,
    createdAt: v.created_at,
    url: `${origin}/apk/${v.id}`,
  };
}

const sameModel = (a, b) => String(a).trim().toLowerCase() === String(b).trim().toLowerCase();

async function listApps(env, origin, admin, deviceModel) {
  const apps = (await env.DB.prepare('SELECT * FROM apps ORDER BY is_support, name COLLATE NOCASE').all()).results;
  const versions = (await env.DB.prepare(
    `SELECT * FROM versions ${admin ? '' : 'WHERE published = 1'} ORDER BY package, version_code DESC, id DESC`).all()).results;
  const byPkg = {};
  for (const v of versions) (byPkg[v.package] ||= []).push(versionJson(v, origin));
  const neededBy = {};
  for (const a of apps) for (const s of parse(a.support, [])) (neededBy[s] ||= []).push(a.package);
  return apps
    .map((a) => {
      const vs = byPkg[a.package] || [];
      return {
        package: a.package,
        name: a.name,
        description: a.description,
        tags: parse(a.tags, []),
        devices: parse(a.devices, []),
        // Variants: apps sharing a group show as one app on phones, with a picker by variant name.
        group: a.group_key || a.package,
        variant: a.variant || null,
        icon: a.icon_key ? {
          url: `${origin}/icon/${a.package}?v=${a.updated_at || 0}`,
          background: a.icon_bg == null ? null : '#' + (a.icon_bg >>> 0).toString(16).padStart(8, '0'),
          custom: !!a.icon_custom,
        } : null,
        support: parse(a.support, []),
        isSupport: !!a.is_support,
        neededBy: neededBy[a.package] || [],
        updatedAt: a.updated_at,
        latest: vs.find((v) => v.published) || vs[0] || null,
        versions: vs,
      };
    })
    // Phones only see apps with a published version, and only apps meant for them.
    .filter((a) => admin || (a.versions.length > 0 && (!a.devices.length || (deviceModel && a.devices.some((d) => sameModel(d, deviceModel))))));
}

/** Stores an APK in R2 as an unpublished version and records what the manifest says. */
async function ingest(env, body, sourceUrl) {
  const key = `apks/${crypto.randomUUID()}.apk`;
  const obj = await env.BUCKET.put(key, body, { httpMetadata: { contentType: 'application/vnd.android.package-archive' } });
  let info;
  try {
    info = await readApkInfo(env.BUCKET, key, obj.size);
  } catch (e) {
    await env.BUCKET.delete(key);
    throw new HttpError(400, e.message);
  }
  const now = Date.now();
  const pkg = info.packageName;
  const abis = JSON.stringify(info.abis);

  // The same version for the same CPU types uploaded again replaces the earlier file.
  const same = await env.DB.prepare('SELECT id, r2_key FROM versions WHERE package = ? AND version_code = ? AND abis = ?')
    .bind(pkg, info.versionCode, abis).first();
  if (same) {
    await env.BUCKET.delete(same.r2_key);
    await env.DB.prepare('DELETE FROM versions WHERE id = ?').bind(same.id).run();
  }

  const existing = await env.DB.prepare('SELECT * FROM apps WHERE package = ?').bind(pkg).first();
  // Each upload gets its own release notes; app details (description, tags...) carry over.
  const statements = [];
  if (!existing) {
    statements.push(env.DB.prepare(
      'INSERT INTO apps (package, name, description, support, is_support, tags, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)')
      .bind(pkg, info.label || pkg, '', '[]', 0, '[]', now));
  } else if (info.label && existing.name === pkg) {
    // An app first stored under its package name gets its real name now.
    statements.push(env.DB.prepare('UPDATE apps SET name = ? WHERE package = ?').bind(info.label, pkg));
  }
  statements.push(env.DB.prepare(`INSERT INTO versions
      (package, version_code, version_name, r2_key, size, min_sdk, target_sdk, permissions, abis, platforms, notes, published, source_url, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', 0, ?, ?)`)
    .bind(pkg, info.versionCode, info.versionName || String(info.versionCode), key, obj.size, info.minSdk ?? null,
      info.targetSdk ?? null, JSON.stringify(info.permissions), abis, JSON.stringify(info.platforms), sourceUrl ?? null, now));
  await env.DB.batch(statements);
  if (!existing?.icon_custom) await saveApkIcon(env, pkg, info.icon);
  const v = await env.DB.prepare('SELECT * FROM versions WHERE r2_key = ?').bind(key).first();
  return {
    isNewApp: !existing,
    app: { package: pkg, name: existing?.name || info.label || pkg },
    version: versionJson(v, ''),
    detected: {
      label: info.label || null, abis: info.abis, platforms: info.platforms, minSdk: info.minSdk ?? null,
      targetSdk: info.targetSdk ?? null, permissions: info.permissions.length, icon: !!info.icon,
    },
  };
}

/** Stores the logo read from an APK. */
async function saveApkIcon(env, pkg, icon) {
  if (!icon) return;
  const key = `icons/${pkg}`;
  await env.BUCKET.put(key, icon.bytes, { httpMetadata: { contentType: icon.contentType } });
  await env.DB.prepare('UPDATE apps SET icon_key = ?, icon_type = ?, icon_bg = ?, updated_at = ? WHERE package = ?')
    .bind(key, icon.contentType, icon.background, Date.now(), pkg).run();
}

/** Keeps the newest few version codes of an app (with all their CPU variants). */
async function prune(env, pkg) {
  const old = (await env.DB.prepare(
    `SELECT id, r2_key FROM versions WHERE package = ?1 AND version_code NOT IN
       (SELECT DISTINCT version_code FROM versions WHERE package = ?1 ORDER BY version_code DESC LIMIT ?2)`)
    .bind(pkg, KEEP_VERSION_CODES).all()).results;
  for (const v of old) {
    await env.BUCKET.delete(v.r2_key);
    await env.DB.prepare('DELETE FROM versions WHERE id = ?').bind(v.id).run();
  }
}

async function route(req, env, url) {
  const { pathname } = url;
  const m = (re) => pathname.match(re);
  let r;

  if (req.method === 'GET' && (pathname === '/' || pathname === '/admin' || pathname === '/index.html')) {
    return new Response(adminHtml, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
  }

  if (req.method === 'GET' && pathname === '/api/apps') {
    const model = (req.headers.get('x-device-model') || '').slice(0, 80).trim();
    if (model) {
      await env.DB.prepare(`INSERT INTO devices (model, manufacturer, sdk, abis, last_seen) VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(model) DO UPDATE SET manufacturer = excluded.manufacturer, sdk = excluded.sdk, abis = excluded.abis,
          last_seen = excluded.last_seen`)
        .bind(model, (req.headers.get('x-device-manufacturer') || '').slice(0, 80) || null,
          Number(req.headers.get('x-device-sdk')) || null, (req.headers.get('x-device-abis') || '').slice(0, 120) || null, Date.now())
        .run();
    }
    // ETag: a phone that already has this exact list gets a tiny 304 instead of the whole list again.
    const body = JSON.stringify({ apps: await listApps(env, url.origin, false, model || null) });
    const digest = await crypto.subtle.digest('SHA-1', new TextEncoder().encode(body));
    const etag = '"' + [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('') + '"';
    const cache = { etag, 'cache-control': 'private, no-cache', vary: 'X-Device-Model' };
    // Cloudflare turns the ETag weak (W/"…") when it compresses the response, so compare without the W/.
    const sent = (req.headers.get('if-none-match') || '').split(/\s*,\s*/).map((t) => t.replace(/^W\//, ''));
    if (sent.includes(etag)) return new Response(null, { status: 304, headers: cache });
    return new Response(body, { headers: { 'content-type': 'application/json', ...cache } });
  }

  if (req.method === 'GET' && (r = m(/^\/icon\/([A-Za-z0-9_.]+)$/))) {
    const a = await env.DB.prepare('SELECT icon_key, icon_type FROM apps WHERE package = ?').bind(r[1]).first();
    const obj = a?.icon_key ? await env.BUCKET.get(a.icon_key, { onlyIf: req.headers }) : null;
    if (!obj) throw new HttpError(404, 'No logo');
    // The logo URL carries ?v=<last change>, so a given URL never changes: phones keep it for 30 days.
    const iconHeaders = { etag: obj.httpEtag, 'cache-control': 'private, max-age=2592000, immutable' };
    if (!('body' in obj)) return new Response(null, { status: 304, headers: iconHeaders }); // If-None-Match matched
    return new Response(obj.body, {
      headers: {
        ...iconHeaders,
        'content-type': a.icon_type || 'image/png',
        // Logos (SVG included) are images only: nothing in them may run.
        'content-security-policy': "default-src 'none'; style-src 'unsafe-inline'; sandbox",
        'x-content-type-options': 'nosniff',
      },
    });
  }

  if (req.method === 'GET' && (r = m(/^\/apk\/(\d+)$/))) {
    const v = await env.DB.prepare('SELECT * FROM versions WHERE id = ?').bind(Number(r[1])).first();
    if (!v) throw new HttpError(404, 'No such version');
    const obj = await env.BUCKET.get(v.r2_key);
    if (!obj) throw new HttpError(404, 'File missing from storage');
    return new Response(obj.body, {
      headers: {
        'content-type': 'application/vnd.android.package-archive',
        'content-length': String(obj.size),
        'content-disposition': `attachment; filename="${v.package}-${v.version_code}.apk"`,
      },
    });
  }

  if (pathname.startsWith('/api/admin/')) {
    if (req.method === 'GET' && pathname === '/api/admin/apps') {
      const devices = (await env.DB.prepare('SELECT * FROM devices ORDER BY last_seen DESC').all()).results.map((d) => ({
        model: d.model, manufacturer: d.manufacturer, sdk: d.sdk, abis: d.abis, lastSeen: d.last_seen,
      }));
      return json({ apps: await listApps(env, url.origin, true), abis: KNOWN_ABIS, platforms: PLATFORMS, devices });
    }

    if (req.method === 'PUT' && pathname === '/api/admin/upload') {
      if (!req.body) throw new HttpError(400, 'Empty upload');
      return json(await ingest(env, req.body, null));
    }

    if (req.method === 'POST' && pathname === '/api/admin/upload-url') {
      const body = await req.json();
      let src;
      try { src = new URL(body.url); } catch { throw new HttpError(400, 'Invalid URL'); }
      if (src.protocol !== 'https:' && src.protocol !== 'http:') throw new HttpError(400, 'Only http(s) URLs');
      const res = await fetch(src.toString(), { redirect: 'follow', headers: { 'user-agent': 'private-app-store' } });
      if (!res.ok) throw new HttpError(400, `Download failed: HTTP ${res.status}`);
      // R2 needs a known length; buffer when the server doesn't send one.
      const payload = res.headers.get('content-length') ? res.body : await res.arrayBuffer();
      return json(await ingest(env, payload, src.toString()));
    }

    if (req.method === 'PUT' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/icon$/))) {
      const type = (req.headers.get('content-type') || '').split(';')[0];
      if (!['image/png', 'image/webp', 'image/jpeg'].includes(type)) throw new HttpError(400, 'Use a PNG, WebP or JPEG image');
      const bytes = await req.arrayBuffer();
      if (bytes.byteLength > 2 * 1024 * 1024) throw new HttpError(400, 'Logo is larger than 2 MB');
      const key = `icons/${r[1]}`;
      await env.BUCKET.put(key, bytes, { httpMetadata: { contentType: type } });
      await env.DB.prepare('UPDATE apps SET icon_key = ?, icon_type = ?, icon_bg = NULL, icon_custom = 1, updated_at = ? WHERE package = ?')
        .bind(key, type, Date.now(), r[1]).run();
      return json({ ok: true });
    }

    if ((req.method === 'DELETE' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/icon$/))) ||
        (req.method === 'POST' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/reread$/)))) {
      const pkg = r[1];
      const v = await env.DB.prepare('SELECT * FROM versions WHERE package = ? ORDER BY version_code DESC, id DESC LIMIT 1').bind(pkg).first();
      if (!v) throw new HttpError(404, 'No APK uploaded for this app');
      const head = await env.BUCKET.head(v.r2_key);
      if (!head) throw new HttpError(404, 'APK file missing from storage');
      const info = await readApkInfo(env.BUCKET, v.r2_key, head.size);
      const a = await env.DB.prepare('SELECT * FROM apps WHERE package = ?').bind(pkg).first();
      const resetLogo = req.method === 'DELETE';
      if (resetLogo || !a.icon_custom) {
        if (info.icon) {
          await env.DB.prepare('UPDATE apps SET icon_custom = 0 WHERE package = ?').bind(pkg).run();
          await saveApkIcon(env, pkg, info.icon);
        } else {
          await env.BUCKET.delete(`icons/${pkg}`);
          await env.DB.prepare('UPDATE apps SET icon_key = NULL, icon_type = NULL, icon_bg = NULL, icon_custom = 0, updated_at = ? WHERE package = ?')
            .bind(Date.now(), pkg).run();
        }
      }
      if (!resetLogo && info.label && a.name === pkg) {
        await env.DB.prepare('UPDATE apps SET name = ? WHERE package = ?').bind(info.label, pkg).run();
      }
      await env.DB.prepare('UPDATE versions SET target_sdk = ?, permissions = ? WHERE id = ?')
        .bind(info.targetSdk ?? null, JSON.stringify(info.permissions), v.id).run();
      return json({ ok: true, label: info.label || null, icon: !!info.icon });
    }

    if (req.method === 'POST' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)$/))) {
      const b = await req.json();
      const a = await env.DB.prepare('SELECT * FROM apps WHERE package = ?').bind(r[1]).first();
      if (!a) throw new HttpError(404, 'No such app');
      // "Variant of" another app: join that app's group (its own group key, or its package).
      let group = a.group_key;
      if (b.group !== undefined) {
        const target = b.group ? String(b.group).trim() : '';
        if (!target || target === r[1]) group = null;
        else {
          const t = await env.DB.prepare('SELECT package, group_key FROM apps WHERE package = ?').bind(target).first();
          if (!t) throw new HttpError(400, 'The app to group with does not exist');
          group = t.group_key || t.package;
          if (group === r[1]) group = null;
        }
      }
      await env.DB.prepare(
        'UPDATE apps SET name = ?, description = ?, tags = ?, devices = ?, support = ?, is_support = ?, group_key = ?, variant = ?, updated_at = ? WHERE package = ?')
        .bind(
          b.name?.trim() || a.name,
          b.description ?? a.description,
          b.tags !== undefined ? JSON.stringify(tagsOf(b.tags)) : a.tags,
          b.devices !== undefined ? JSON.stringify([...new Set(asList(b.devices).map((d) => d.slice(0, 80)))].slice(0, 20)) : a.devices,
          b.support !== undefined ? JSON.stringify(packages(b.support).filter((p) => p !== r[1])) : a.support,
          b.isSupport !== undefined ? (b.isSupport ? 1 : 0) : a.is_support,
          group,
          b.variant !== undefined ? (String(b.variant ?? '').trim().slice(0, 30) || null) : a.variant,
          Date.now(), r[1])
        .run();
      // An app that led a group and now joins another takes its variants along.
      if (group && group !== a.group_key) {
        await env.DB.prepare('UPDATE apps SET group_key = ? WHERE group_key = ?').bind(group, r[1]).run();
      }
      return json({ ok: true });
    }

    if (req.method === 'POST' && (r = m(/^\/api\/admin\/versions\/(\d+)$/))) {
      const b = await req.json();
      const v = await env.DB.prepare('SELECT * FROM versions WHERE id = ?').bind(Number(r[1])).first();
      if (!v) throw new HttpError(404, 'No such version');
      const minSdk = b.minSdk === undefined ? v.min_sdk : (b.minSdk === null || b.minSdk === '' ? null : Number(b.minSdk));
      await env.DB.prepare(
        'UPDATE versions SET version_name = ?, min_sdk = ?, abis = ?, platforms = ?, notes = ?, published = ? WHERE id = ?')
        .bind(
          b.versionName?.trim() || v.version_name,
          Number.isFinite(minSdk) ? minSdk : null,
          b.abis !== undefined ? JSON.stringify(abisOf(b.abis)) : v.abis,
          b.platforms !== undefined ? JSON.stringify(platformsOf(b.platforms)) : v.platforms,
          b.notes ?? v.notes,
          b.published !== undefined ? (b.published ? 1 : 0) : v.published,
          v.id)
        .run();
      if (b.published) {
        await env.DB.prepare('UPDATE apps SET updated_at = ? WHERE package = ?').bind(Date.now(), v.package).run();
        await prune(env, v.package);
      }
      return json({ ok: true });
    }

    if (req.method === 'DELETE' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)$/))) {
      const vs = (await env.DB.prepare('SELECT r2_key FROM versions WHERE package = ?').bind(r[1]).all()).results;
      for (const v of vs) await env.BUCKET.delete(v.r2_key);
      await env.BUCKET.delete(`icons/${r[1]}`);
      // Variants grouped under this app regroup under the first remaining one.
      const members = (await env.DB.prepare('SELECT package FROM apps WHERE group_key = ? ORDER BY package').bind(r[1]).all()).results;
      if (members.length) {
        const lead = members[0].package;
        await env.DB.prepare('UPDATE apps SET group_key = NULL WHERE package = ?').bind(lead).run();
        await env.DB.prepare('UPDATE apps SET group_key = ? WHERE group_key = ?').bind(lead, r[1]).run();
      }
      await env.DB.batch([
        env.DB.prepare('DELETE FROM versions WHERE package = ?').bind(r[1]),
        env.DB.prepare('DELETE FROM apps WHERE package = ?').bind(r[1]),
      ]);
      return json({ ok: true });
    }

    if (req.method === 'DELETE' && (r = m(/^\/api\/admin\/versions\/(\d+)$/))) {
      const v = await env.DB.prepare('SELECT * FROM versions WHERE id = ?').bind(Number(r[1])).first();
      if (!v) throw new HttpError(404, 'No such version');
      await env.BUCKET.delete(v.r2_key);
      await env.DB.prepare('DELETE FROM versions WHERE id = ?').bind(v.id).run();
      // A new app whose only upload is discarded goes away too.
      const left = await env.DB.prepare('SELECT COUNT(*) AS n FROM versions WHERE package = ?').bind(v.package).first();
      const app = await env.DB.prepare('SELECT * FROM apps WHERE package = ?').bind(v.package).first();
      const untouched = app && app.description === '' && app.tags === '[]' && app.support === '[]' && !app.is_support
        && app.devices === '[]' && !app.icon_custom;
      if (left.n === 0 && untouched) {
        await env.BUCKET.delete(`icons/${v.package}`);
        await env.DB.prepare('DELETE FROM apps WHERE package = ?').bind(v.package).run();
      }
      return json({ ok: true });
    }
  }

  throw new HttpError(404, 'Not found');
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    try {
      return await route(req, env, url);
    } catch (e) {
      const status = e instanceof HttpError ? e.status : 500;
      if (status === 500) console.error(e);
      return json({ error: e.message || String(e) }, status);
    }
  },
};
