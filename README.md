# Private App Store

Your own app store for Android, running on Cloudflare. Upload an APK from a web page, and your phones
install and update it from a native app: no Play Store, no developer account, no server to look after.

```
 Admin web page  ──upload──▶  Cloudflare Worker  ──▶  R2 (APK files, logos)
 (browser)                     (API + admin page)  ──▶  D1 (apps, versions, phones)
                                      ▲
                                      │  list · logos · APK downloads
                                      │
                               Android app (phones)
```

Everything sits behind **Cloudflare Access**: you sign in to the admin page with your Access login, and the
phone app uses an Access **service token**.

## Features

**Admin web page** (served by the Worker at `/`)
- Upload an APK by drag and drop, or paste a URL (for example a GitHub release); the Worker copies it into R2.
- Reads everything it can from the APK without unpacking it fully:
  package, version, **app name**, **logo**, minimum and target Android, **CPU types** (from `lib/<abi>/`),
  **platform** (phone, TV, Wear OS, Automotive, from `<uses-feature>`) and **permissions**.
- Logos: PNG/WebP icons are used as they are. Adaptive and vector icons are converted from Android's
  VectorDrawable format to **SVG**. You can also upload a logo by hand.
- **Review before publishing:** each upload is a draft until you check the details and add tags,
  release notes, required apps and a description. Phones never see drafts.
- **Support apps:** mark the apps an app needs; phones install them first.
- **Per-phone apps:** limit an app to chosen phone models (for example only your Pixel). Phones that open
  the store are listed so you can tick them.
- Keeps the newest 3 version codes of each app, with one APK per CPU type if you upload several.
- Works on phones, tablets and desktops.

**Android app** (Kotlin, Jetpack Compose, Material 3)
- Install, update, update all, open and uninstall, with progress, using Android's package installer.
- Picks the newest version that fits the phone's **CPU, Android version and device type**, and hides
  apps that can't run on it ("Show" lists them with the reason).
- Installs missing **support apps** first, and skips an app whose support app failed.
- Tags, release notes ("What's new"), app details, and store logos before install.
- Dynamic colour (Material You), dark mode, pull to refresh, filters (All / Updates / Installed / Support).
- **Light on battery and data:** no background work at all. The list uses ETags (an unchanged list
  costs a tiny `304`), logos are cached for 30 days, the list only reloads when it's over 30 minutes old,
  and start-up profiles are installed so the app doesn't recompile on every launch.

## Project layout

```
worker/                 Cloudflare Worker
  src/index.js          API routes, upload handling, ETags
  src/apk.js            APK reader: zip directory, binary XML, resources.arsc, VectorDrawable → SVG
  src/admin.html        The admin page (single file, no build step)
  schema.sql            Database tables for a fresh install
  migrations/           Upgrades for an existing database
  wrangler.example.toml Copy to wrangler.toml and fill in your database id
android/                The phone app
  app/src/main/kotlin/dev/appstore/client/
    StoreApi.kt         Talks to the Worker (Access service token, device headers)
    StoreViewModel.kt   State, install queue, support-app ordering
    Installer.kt        Android PackageInstaller sessions
    Device.kt           CPU / Android version / device type matching
    IconDecoder.kt      PNG, WebP and SVG logos
    ui/                 Compose screens and theme
```

## Setup

You need a Cloudflare account with **Zero Trust** (the free plan is enough) and Node.js 20+. To build
the phone app you also need JDK 17+ and the Android SDK (platform 37, build-tools 37).

### 1. Cloudflare: storage, database and Worker

```bash
cd worker
npm install
npx wrangler login
npx wrangler r2 bucket create app-store-apks
npx wrangler d1 create app-store            # note the database_id it prints
cp wrangler.example.toml wrangler.toml      # put that database_id in wrangler.toml
npm run db:init                             # create the tables
npm run deploy                              # prints your Worker URL
```

Upgrading an existing database instead? Run each file in `migrations/` that you haven't applied yet, for example:

```bash
npx wrangler d1 execute app-store --remote --file=migrations/0003_icons_details.sql
```

### 2. Cloudflare Access: protect everything

The Worker has no login of its own; Access protects every route.

1. Zero Trust → Access → Applications → **Add a self-hosted application** for your Worker's hostname
   (or turn on Access in the Worker's *Settings → Domains & Routes → workers.dev*).
2. Keep an **Allow** policy for yourself (your email or identity provider), so you can use the admin page.
3. For the phone app: Zero Trust → Access → **Service credentials** → *Create service token*.
   Copy the Client ID and Client Secret; the secret is shown only once.
4. Add a second policy to the same application with action **Service Auth**, including that token.
   An *Allow* policy does not accept service tokens.

To check it: without a login, the Worker URL should redirect to `<team>.cloudflareaccess.com`.

### 3. The phone app

Create `android/local.properties` (it is git-ignored):

```properties
sdk.dir=/path/to/Android/Sdk
store.url=https://app-store.<your-subdomain>.workers.dev
access.client.id=<service token Client ID>
access.client.secret=<service token Client Secret>
```

For release builds, create a signing key and `android/keystore.properties` (both are git-ignored):

```bash
keytool -genkeypair -keystore android/release.keystore -alias appstore -keyalg RSA -keysize 3072 -validity 10000
```

```properties
storeFile=release.keystore
storePassword=<password>
keyAlias=appstore
keyPassword=<password>
```

Build and install:

```bash
cd android
./gradlew :app:assembleRelease
adb install app/build/outputs/apk/release/app-release.apk
```

**Back up the keystore.** Android only installs an update signed with the same key, so without it you
can't update the installed store app. After the first install, publish new store versions through the
store itself: raise `versionCode` in `android/app/build.gradle.kts`, build, and upload the APK.

The first install from the store asks you to allow "Install unknown apps" for App Store. Google Play
Protect may also ask to scan apps it hasn't seen before.

## Using it

1. Open your Worker URL and sign in through Access.
2. Upload an APK. The review dialog shows what was detected. Fix anything that's wrong, add tags,
   release notes, required apps and, optionally, which phones may see it. Then **Publish**.
3. On the phone, pull to refresh. New apps show **Install**, and newer versions show **Update**.

## API

All routes are behind Cloudflare Access.

| Method | Path | Purpose |
|---|---|---|
| GET | `/` | Admin page |
| GET | `/api/apps` | Published apps for this phone (ETag; send `X-Device-Model`, `-Manufacturer`, `-Sdk`, `-Abis`) |
| GET | `/apk/<id>` | Download one APK |
| GET | `/icon/<package>?v=` | App logo (cached 30 days) |
| GET | `/api/admin/apps` | Everything, including drafts and known phones |
| PUT | `/api/admin/upload` | Upload an APK (body = file) → draft |
| POST | `/api/admin/upload-url` | `{url}` → the Worker downloads it → draft |
| POST | `/api/admin/apps/<package>` | `{name, description, tags, support, isSupport, devices}` |
| POST | `/api/admin/versions/<id>` | `{versionName, minSdk, abis, platforms, notes, published}` |
| PUT / DELETE | `/api/admin/apps/<package>/icon` | Upload a logo / go back to the APK's logo |
| POST | `/api/admin/apps/<package>/reread` | Read the name and logo again from the newest APK |
| DELETE | `/api/admin/apps/<package>`, `/api/admin/versions/<id>` | Delete |

## Local development

```bash
cd worker
npx wrangler d1 execute app-store --local --file=schema.sql
npx wrangler dev          # http://127.0.0.1:8787, no Access locally
```

## Limits

- Uploads go through the Worker, so one APK can be up to 100 MB on the Workers free plan (500 MB on paid).
  For larger files use **From URL**: the Worker downloads the file itself.
- Split APKs and app bundles (`.apks`, `.xapk`, `.aab`) aren't supported; upload a universal or per-CPU APK.
- Vector logos with gradients or clip paths are drawn without them; upload a logo by hand for those.

## License

[MIT](LICENSE)
