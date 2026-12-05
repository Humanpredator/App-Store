// Follows GitHub releases: finds a repository's newest release and picks the APK files to copy into the store.

const MAX_FILES = 4; // one per CPU type
const NAME = /^[A-Za-z0-9_.-]+$/;

/** "owner/name", or any github.com link into the repository (a release download, say) → "owner/name". */
export function parseRepo(input) {
  let s = String(input ?? '').trim();
  const link = s.match(/^(?:https?:\/\/)?(?:www\.)?github\.com\/(.*)$/i);
  if (link) s = link[1].split(/[?#]/)[0].split('/').slice(0, 2).join('/');
  const parts = s.replace(/\/+$/, '').split('/');
  if (parts.length !== 2) return null;
  const [owner, name] = [parts[0], parts[1].replace(/\.git$/i, '')];
  return [owner, name].every((p) => NAME.test(p) && p !== '.' && p !== '..') ? `${owner}/${name}` : null;
}

/** A file name pattern: "*" is any text, "?" one character; case is ignored. */
export function matcher(pattern) {
  const re = String(pattern || '*.apk').replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*').replace(/\?/g, '.');
  return new RegExp(`^${re}$`, 'i');
}

/** The newest release, or null when the repository has none. */
export async function latestRelease(env, repo, prerelease) {
  const headers = { accept: 'application/vnd.github+json', 'user-agent': 'private-app-store', 'x-github-api-version': '2022-11-28' };
  if (env.GITHUB_TOKEN) headers.authorization = `Bearer ${env.GITHUB_TOKEN}`;
  // "latest" never returns pre-releases, so those need the list.
  const path = prerelease ? 'releases?per_page=10' : 'releases/latest';
  const res = await fetch(`https://api.github.com/repos/${repo}/${path}`, { headers });
  if (res.status === 404) return null;
  if (res.status === 403 || res.status === 429) {
    throw new Error(`GitHub refused the request (HTTP ${res.status}), usually its rate limit. Set the GITHUB_TOKEN secret.`);
  }
  if (!res.ok) throw new Error(`GitHub answered HTTP ${res.status}`);
  const data = await res.json();
  if (!prerelease) return data;
  return data.filter((r) => !r.draft).sort((a, b) => String(b.published_at).localeCompare(String(a.published_at)))[0] || null;
}

/** The release's APK files that match the pattern. */
export function pickAssets(release, pattern) {
  const re = matcher(pattern);
  const files = (release.assets || []).filter((a) => /\.apk$/i.test(a.name) && re.test(a.name));
  if (!files.length) throw new Error(`Release ${release.tag_name} has no APK matching "${pattern}"`);
  if (files.length > MAX_FILES) {
    throw new Error(`"${pattern}" matches ${files.length} APKs in release ${release.tag_name}. Narrow it to at most ${MAX_FILES}.`);
  }
  return files;
}

/** Changes when there is a new release, or when a file in the current one is added or replaced. */
export const releaseKey = (release, files) => `${release.id}:${files.map((f) => f.id).sort().join(',')}`;
