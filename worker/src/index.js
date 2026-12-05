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
//                     POST /api/admin/apps/<package>/source {repo, pattern, autoPublish, prerelease} → follow GitHub releases
//                     POST /api/admin/apps/<package>/check  → look for a new release now
//   Cron trigger:     checks the apps that have been waiting longest for a new GitHub release
//                     POST /api/admin/apps/<package>  {name, description, tags, support, isSupport, devices, group, variant, info}
//                     POST /api/admin/apps/<package>/make-main → main app of its variant group
//                     POST /api/admin/versions/<id>   {versionName, minSdk, abis, platforms, notes, published}
//                     PUT  /api/admin/apps/<package>/icon   body = image → custom logo
//                     DELETE /api/admin/apps/<package>/icon → back to the APK's own logo
//                     POST /api/admin/apps/<package>/reread → read name and logo again from the newest APK
//                     DELETE /api/admin/apps/<package>
//                     DELETE /api/admin/versions/<id>
import adminHtml from './admin.html';
import { readApkInfo, KNOWN_ABIS, PLATFORMS } from './apk.js';
import { parseRepo, latestRelease, pickAssets, releaseKey } from './github.js';

const KEEP_VERSION_CODES = 3; // older version codes of an app (all their CPU variants) are deleted
const CHECKS_PER_RUN = 5; // apps looked at per scheduled run, to stay inside the Worker's limits

const json = (data, status = 200) =>
  new Response(JSON.stringify(data), { status, headers: { 'content-type': 'application/json' } });

class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

const asList = (v) => (Array.isArray(v) ? v : String(v ?? '').split(',')).map((s) => String(s).trim()).filter(Boolean);
const packages = (v) => asList(v).filter((s) => /^[A-Za-z0-9_.]+$/.test(s));
/**
 * Tag and variant names: Pascal case, words joined by "-".
 * "social media" → "Social-Media", "socialMedia" → "Social-Media", "MX player" → "MX-Player", "clone" → "Clone".
 */
function pascal(v) {
  const words = String(v ?? '').replace(/([a-z0-9])([A-Z])/g, '$1 $2').split(/[^A-Za-z0-9]+/).filter(Boolean);
  // A word written in capitals (an acronym like MX) stays as it is; others get a capital first letter.
  return words.map((x) => (x.length > 1 && x === x.toUpperCase() && /[A-Z]/.test(x) ? x : x[0].toUpperCase() + x.slice(1).toLowerCase()))
    .join('-').slice(0, 30);
}
const tagsOf = (v) => [...new Set(asList(v).map(pascal).filter(Boolean))].slice(0, 12);

/** Support details: notes and up to 10 links; only web, mail and phone links are kept. */
function infoOf(v) {
  const notes = String(v?.notes ?? '').slice(0, 2000);
  const links = (Array.isArray(v?.links) ? v.links : []).map((l) => ({
    label: String(l?.label ?? '').trim().slice(0, 40),
    url: String(l?.url ?? '').trim().slice(0, 500),
  })).filter((l) => /^(https?:\/\/|mailto:|tel:)/i.test(l.url)).map((l) => ({ ...l, label: l.label || l.url.replace(/^(https?:\/\/|mailto:|tel:)/i, '') })).slice(0, 10);
  return { notes, links };
}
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

/** May this phone see an app limited to [allowed]? Entries are registered device ids, or (older) model names. */
function deviceAllowed(allowed, viewer) {
  if (!allowed.length) return true;
  if (!viewer) return false;
  return allowed.some((d) => (viewer.id && d === viewer.id) || (viewer.model && sameModel(d, viewer.model)));
}

const deviceJson = (d) => ({
  id: d.id, name: d.name || null, model: d.model, manufacturer: d.manufacturer, sdk: d.sdk,
  abis: parse(d.abis, []), platform: d.platform || 'phone', details: parse(d.details, {}),
  appVersion: d.app_version, firstSeen: d.first_seen, lastSeen: d.last_seen,
});

async function listApps(env, origin, admin, viewer) {
  const apps = (await env.DB.prepare('SELECT * FROM apps ORDER BY is_support, name COLLATE NOCASE').all()).results;
  const versions = (await env.DB.prepare(
    `SELECT * FROM versions ${admin ? '' : 'WHERE published = 1'} ORDER BY package, version_code DESC, id DESC`).all()).results;
  const byPkg = {};
  for (const v of versions) (byPkg[v.package] ||= []).push(versionJson(v, origin));
  // Update sources are for the admin page only; phones don't need them.
  const sources = {};
  if (admin) for (const s of (await env.DB.prepare('SELECT * FROM sources').all()).results) sources[s.package] = sourceJson(s);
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
        info: infoOf(parse(a.info, {})),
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
        ...(admin ? { source: sources[a.package] || null } : {}),
      };
    })
    // Phones only see apps with a published version, and only apps meant for them.
    .filter((a) => admin || (a.versions.length > 0 && deviceAllowed(a.devices, viewer)));
}

const sourceJson = (s) => ({
  repo: s.repo, pattern: s.pattern, autoPublish: !!s.auto_publish, prerelease: !!s.prerelease,
  lastChecked: s.last_checked, lastStatus: s.last_status, ok: !!s.last_ok,
});

/** Downloads a file into something R2 can store. */
async function download(url) {
  const res = await fetch(url, { redirect: 'follow', headers: { 'user-agent': 'private-app-store' } });
  if (!res.ok) throw new HttpError(400, `Download failed: HTTP ${res.status}`);
  // R2 needs a known length; buffer when the server doesn't send one.
  return res.headers.get('content-length') ? res.body : await res.arrayBuffer();
}

/**
 * Stores an APK in R2 as an unpublished version and records what the manifest says.
 * [reject] may turn the APK down after it is read: it returns the reason, and nothing is kept.
 */
async function ingest(env, body, sourceUrl, reject) {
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
  const reason = reject && await reject(info, abis);
  if (reason) {
    await env.BUCKET.delete(key);
    return { skipped: reason };
  }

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

/**
 * Copies a followed app's newest GitHub release into the store, and publishes it if the app is set to.
 * Only the same package with a higher version code is taken, so nothing already stored is replaced.
 * [force] looks at the release again even if it was already handled ("Check now").
 */
async function checkSource(env, source, force = false) {
  const pkg = source.package;
  // Noted first: a check that dies half way must not stay at the front of the queue.
  await env.DB.prepare('UPDATE sources SET last_checked = ? WHERE package = ?').bind(Date.now(), pkg).run();
  const finish = async (status, ok, release = null, downloaded = false) => {
    await env.DB.prepare('UPDATE sources SET last_status = ?, last_ok = ?, last_release = COALESCE(?, last_release) WHERE package = ?')
      .bind(status.slice(0, 500), ok ? 1 : 0, release, pkg).run();
    return { status, ok, downloaded };
  };

  let release, files;
  try {
    release = await latestRelease(env, source.repo, !!source.prerelease);
    if (!release) return finish(`${source.repo} has no release`, false);
    files = pickAssets(release, source.pattern);
  } catch (e) {
    return finish(e.message, false);
  }
  const handled = releaseKey(release, files);
  if (!force && handled === source.last_release) return { status: source.last_status, ok: !!source.last_ok, downloaded: false };

  const stored = (await env.DB.prepare('SELECT version_code, abis, source_url FROM versions WHERE package = ?').bind(pkg).all()).results;
  const urls = new Set(files.map((f) => f.browser_download_url));
  // The newest version from before this release: files of this release already stored don't count against the others.
  const newest = Math.max(-1, ...stored.filter((v) => !urls.has(v.source_url)).map((v) => v.version_code));
  const taken = new Set(stored.map((v) => `${v.version_code} ${v.abis}`));
  const have = new Set(stored.map((v) => v.source_url));
  const added = [], skipped = [], failed = [];
  let downloaded = false;

  for (const file of files) {
    if (have.has(file.browser_download_url)) { skipped.push(`${file.name}: already in the store`); continue; }
    try {
      downloaded = true;
      const r = await ingest(env, await download(file.browser_download_url), file.browser_download_url, (info, abis) => {
        if (info.packageName !== pkg) return `its package is ${info.packageName}, not ${pkg}`;
        if (info.versionCode < newest || taken.has(`${info.versionCode} ${abis}`)) {
          return `version code ${info.versionCode} is not newer than ${newest}`;
        }
        return null;
      });
      if (r.skipped) { skipped.push(`${file.name}: ${r.skipped}`); continue; }
      taken.add(`${r.version.versionCode} ${JSON.stringify(r.version.abis)}`);
      await env.DB.prepare('UPDATE versions SET notes = ?, published = ? WHERE id = ?')
        .bind(String(release.body || '').trim().slice(0, 2000), source.auto_publish ? 1 : 0, r.version.id).run();
      added.push(r.version.versionName);
    } catch (e) {
      failed.push(`${file.name}: ${e.message}`);
    }
  }

  if (added.length && source.auto_publish) {
    await env.DB.prepare('UPDATE apps SET updated_at = ? WHERE package = ?').bind(Date.now(), pkg).run();
    await prune(env, pkg);
  }

  const parts = [];
  if (added.length) parts.push(`${source.auto_publish ? 'Published' : 'Added as draft'} ${[...new Set(added)].join(', ')} (${release.tag_name})`);
  else if (!failed.length) parts.push(`Nothing new in ${release.tag_name}`);
  parts.push(...failed, ...skipped);
  // A failed file is tried again at the next check; anything else is settled for this release.
  return finish(parts.join('. '), !failed.length, failed.length ? null : handled, downloaded);
}

/** The scheduled run: the apps checked longest ago go first. */
async function checkDueSources(env) {
  const due = (await env.DB.prepare('SELECT * FROM sources ORDER BY last_checked LIMIT ?').bind(CHECKS_PER_RUN).all()).results;
  for (const source of due) {
    try {
      // Downloading is the expensive part: one app's download per run.
      if ((await checkSource(env, source)).downloaded) break;
    } catch (e) {
      console.error(source.package, e);
    }
  }
}

async function route(req, env, url) {
  const { pathname } = url;
  const m = (re) => pathname.match(re);
  let r;

  if (req.method === 'GET' && (pathname === '/' || pathname === '/admin' || pathname === '/index.html')) {
    return new Response(adminHtml, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
  }

  // A phone registers once (and again when its details change): a permanent id plus its hardware details.
  if (req.method === 'POST' && pathname === '/api/devices/register') {
    const b = await req.json();
    const id = String(b.id || '');
    if (!/^[0-9a-f-]{16,64}$/i.test(id)) throw new HttpError(400, 'Invalid device id');
    const str = (v, n = 80) => (v == null ? null : String(v).slice(0, n));
    const details = JSON.stringify(b.details && typeof b.details === 'object' ? b.details : {}).slice(0, 8000);
    const now = Date.now();
    await env.DB.prepare(`INSERT INTO registered_devices (id, model, manufacturer, sdk, abis, platform, details, app_version, first_seen, last_seen)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET model = excluded.model, manufacturer = excluded.manufacturer, sdk = excluded.sdk,
          abis = excluded.abis, platform = excluded.platform, details = excluded.details, app_version = excluded.app_version,
          last_seen = excluded.last_seen`)
      .bind(id, str(b.model), str(b.manufacturer), Number(b.sdk) || null,
        JSON.stringify(asList(b.abis).slice(0, 8)), PLATFORMS.includes(b.platform) ? b.platform : 'phone',
        details, str(b.appVersion, 30), now, now)
      .run();
    const d = await env.DB.prepare('SELECT name FROM registered_devices WHERE id = ?').bind(id).first();
    return json({ id, name: d?.name || null });
  }

  if (req.method === 'GET' && pathname === '/api/apps') {
    // Which phone is asking: its registered id (and model, for apps limited by model name before ids existed).
    const id = (req.headers.get('x-device-id') || '').slice(0, 64).trim();
    let viewer = null;
    if (id) {
      const d = await env.DB.prepare('SELECT id, model, name FROM registered_devices WHERE id = ?').bind(id).first();
      if (d) {
        viewer = d;
        await env.DB.prepare('UPDATE registered_devices SET last_seen = ? WHERE id = ?').bind(Date.now(), id).run();
      }
    }
    if (!viewer) {
      const model = (req.headers.get('x-device-model') || '').slice(0, 80).trim();
      if (model) viewer = { id: id || null, model };
    }
    // ETag: a phone that already has this exact list gets a tiny 304 instead of the whole list again.
    const body = JSON.stringify({ apps: await listApps(env, url.origin, false, viewer), device: viewer?.name ? { name: viewer.name } : null });
    const digest = await crypto.subtle.digest('SHA-1', new TextEncoder().encode(body));
    const etag = '"' + [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('') + '"';
    const cache = { etag, 'cache-control': 'private, no-cache', vary: 'X-Device-Id, X-Device-Model' };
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
      const devices = (await env.DB.prepare('SELECT * FROM registered_devices ORDER BY last_seen DESC').all()).results.map(deviceJson);
      return json({ apps: await listApps(env, url.origin, true), abis: KNOWN_ABIS, platforms: PLATFORMS, devices });
    }

    if (req.method === 'POST' && (r = m(/^\/api\/admin\/devices\/([0-9a-fA-F-]{16,64})$/))) {
      const b = await req.json();
      const name = String(b.name ?? '').trim().slice(0, 40) || null;
      const res = await env.DB.prepare('UPDATE registered_devices SET name = ? WHERE id = ?').bind(name, r[1]).run();
      if (!res.meta.changes) throw new HttpError(404, 'No such device');
      return json({ ok: true });
    }

    if (req.method === 'DELETE' && (r = m(/^\/api\/admin\/devices\/([0-9a-fA-F-]{16,64})$/))) {
      await env.DB.prepare('DELETE FROM registered_devices WHERE id = ?').bind(r[1]).run();
      // Apps limited to this device forget it (an app left with no devices becomes visible to all).
      const limited = (await env.DB.prepare("SELECT package, devices FROM apps WHERE devices LIKE ?").bind(`%${r[1]}%`).all()).results;
      for (const a of limited) {
        const left = parse(a.devices, []).filter((d) => d !== r[1]);
        await env.DB.prepare('UPDATE apps SET devices = ? WHERE package = ?').bind(JSON.stringify(left), a.package).run();
      }
      return json({ ok: true, appsUpdated: limited.length });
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
      return json(await ingest(env, await download(src.toString()), src.toString()));
    }

    if (req.method === 'POST' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/source$/))) {
      const b = await req.json();
      if (!String(b.repo ?? '').trim()) {
        await env.DB.prepare('DELETE FROM sources WHERE package = ?').bind(r[1]).run();
        return json({ ok: true });
      }
      const repo = parseRepo(b.repo);
      if (!repo) throw new HttpError(400, 'Use a GitHub repository: owner/name or a github.com link');
      if (!await env.DB.prepare('SELECT package FROM apps WHERE package = ?').bind(r[1]).first()) throw new HttpError(404, 'No such app');
      const pattern = String(b.pattern ?? '').trim().slice(0, 100) || '*.apk';
      // Changing what is followed forgets which release was handled.
      await env.DB.prepare(`INSERT INTO sources (package, repo, pattern, auto_publish, prerelease) VALUES (?, ?, ?, ?, ?)
          ON CONFLICT(package) DO UPDATE SET
            last_release = CASE WHEN repo = excluded.repo AND pattern = excluded.pattern AND prerelease = excluded.prerelease THEN last_release END,
            repo = excluded.repo, pattern = excluded.pattern, auto_publish = excluded.auto_publish, prerelease = excluded.prerelease`)
        .bind(r[1], repo, pattern, b.autoPublish === false ? 0 : 1, b.prerelease ? 1 : 0).run();
      return json({ ok: true });
    }

    if (req.method === 'POST' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/check$/))) {
      const source = await env.DB.prepare('SELECT * FROM sources WHERE package = ?').bind(r[1]).first();
      if (!source) throw new HttpError(404, 'This app follows no GitHub repository');
      return json(await checkSource(env, source, true));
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

    // Make this app the main one of its variant group: the others become its variants.
    if (req.method === 'POST' && (r = m(/^\/api\/admin\/apps\/([A-Za-z0-9_.]+)\/make-main$/))) {
      const a = await env.DB.prepare('SELECT package, group_key FROM apps WHERE package = ?').bind(r[1]).first();
      if (!a) throw new HttpError(404, 'No such app');
      const g = a.group_key || a.package;
      if (g !== a.package) {
        await env.DB.batch([
          env.DB.prepare('UPDATE apps SET group_key = ? WHERE (group_key = ? OR package = ?) AND package != ?').bind(a.package, g, g, a.package),
          env.DB.prepare('UPDATE apps SET group_key = NULL, updated_at = ? WHERE package = ?').bind(Date.now(), a.package),
        ]);
      }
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
        'UPDATE apps SET name = ?, description = ?, tags = ?, devices = ?, support = ?, is_support = ?, group_key = ?, variant = ?, info = ?, updated_at = ? WHERE package = ?')
        .bind(
          b.name?.trim() || a.name,
          b.description ?? a.description,
          b.tags !== undefined ? JSON.stringify(tagsOf(b.tags)) : a.tags,
          b.devices !== undefined ? JSON.stringify([...new Set(asList(b.devices).map((d) => d.slice(0, 80)))].slice(0, 20)) : a.devices,
          b.support !== undefined ? JSON.stringify(packages(b.support).filter((p) => p !== r[1])) : a.support,
          b.isSupport !== undefined ? (b.isSupport ? 1 : 0) : a.is_support,
          group,
          b.variant !== undefined ? (pascal(b.variant) || null) : a.variant,
          b.info !== undefined ? JSON.stringify(infoOf(b.info)) : a.info,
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
        env.DB.prepare('DELETE FROM sources WHERE package = ?').bind(r[1]),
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
        await env.DB.prepare('DELETE FROM sources WHERE package = ?').bind(v.package).run();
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
  async scheduled(event, env, ctx) {
    ctx.waitUntil(checkDueSources(env));
  },
};
