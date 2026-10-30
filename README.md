# Mileposts Mod — rebuildable Android project

A from-scratch, modifiable rebuild of the **Mileposts** app (`uk.co.rg21.mileposts`, RG21‑Rail),
plus a build pipeline for patching the original shipped APK.

Everything here builds with the toolchain installed in `tools/` — no Android Studio required.

## Why a rewrite rather than decompiled Java

The shipped APK is R8‑obfuscated with **all classes repackaged into the default package**
(1,117 classes named `a`, `a0`, `b`…) and its libraries (AndroidX/Material) were renamed
internally. Its decompiled Java cannot be recompiled against real libraries, so "decompile →
Gradle project" is not achievable for this app. Two lanes are supported instead:

| Lane | What it is | Use it for |
|---|---|---|
| `mileposts-app/` | New Java app, own Gradle project, reuses the original data assets | Real feature work, new screens, refactors |
| `build/mileposts/` (apktool) | Decoded original: smali + full resources | Small patches to the *original* app (e.g. hidden settings, title tweaks) |

## Build

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
$env:ANDROID_HOME = "C:\Program Files (x86)\Android\android-sdk"
cd mileposts-app
..\tools\gradle-8.13\bin\gradle.bat assembleDebug
# -> app\build\outputs\apk\debug\app-debug.apk
```

Signed release build (uses `build/mileposts-debug.keystore`, password `mileposts`):

```powershell
gradle.bat assembleRelease
& "$env:ANDROID_HOME\build-tools\35.0.0\apksigner.bat" sign --ks ..\build\mileposts-debug.keystore `
  --ks-pass pass:mileposts --key-pass pass:mileposts `
  --out app-release-signed.apk app\build\outputs\apk\release\app-release-unsigned.apk
```

Patching the original APK:

```powershell
java -jar tools\apktool_2.11.1.jar d -f artifacts\uk.co.rg21.mileposts\base.apk -o build\mileposts
java -jar tools\apktool_2.11.1.jar b build\mileposts -o build\patched.apk
```

## Layout

```
mileposts-app/app/src/main/
  assets/                     datasets copied from the original APK (GB/FR/CH)
  java/uk/co/rg21/mileposts/mod/
    RailData.java             dataset parser (line parts, waypoints, groups, packed distances)
    Projection.java           WGS84 -> GB National Grid / CH1903 / Lambert / UTM
    Locator.java              nearest-segment snap, chainage, offset, bearing
    LineView.java             vertical mileage axis (custom View)
    MapView.java              geographic track view (custom View)
    MainActivity.java         location updates, title/header, view switching
    SettingsActivity.java     dataset + display toggles
    Fmt.java                  miles+chains / miles+yards / miles / km formatting
```

## Data format (as shipped)

```
#V Linedata 2026-05-26T11:37:16Z b2        dataset version
#C Network Rail ... OGL v3.0               credits (shown in settings)
#P projection_gb                           projection id (may be "projection_utm 31")
#B -5.84 50.12 1.83 58.59                  lon/lat bounds
PLINE AAV_1 28.1468 40.1252 ACTIVE MY      code, start, end, status, unit
492317,168292                              easting,northing …
```

**Distances are packed, not decimal**: unit `mc` = miles.chains (2 digits /80),
`my` = miles.yards (4 digits /1760), `km` = kilometres, `mi` = decimal miles.
`102.0468` means 102 miles 468 yards (102.2659 mi). `RailData.toMiles()` unpacks them.

Waypoints: `line<TAB>distance<TAB>name [CRS]<TAB>easting<TAB>northing<TAB>group<TAB>region<TAB>flag`,
with `#G01<TAB>label` group headers.

## Verification status

- GB projection validated against the dataset's own station grid references:
  Atherstone 14 m, Polesworth 22 m, Nuneaton 50 m (OSM coordinates as truth).
  A textbook Airy/Helmert OSGB implementation is off by ~260 m and is deliberately **not** used.
  The app's series is the one the data was generated with.
- Chainage end-to-end against the original app's logcat for the same GPS fix:
  `101.7795 mi` vs `101.77839 mi` (1.8 m), offset `100.5 m` vs `102.88 m`.
- Dataset loads in ~130 ms (1,434 line parts, 87,096 points, 8,179 waypoints).
- Runs on an API 35 x86_64 emulator: injects a fix, resolves `LEC2 101m1419y`, draws the
  line view, header (`next: Atherstone [ATH] +0m0808y`), and the settings screen.
- Gestures verified on the S25 with pixel measurements: a 600 px upward drag moves the
  line-view marker 567 px up (33 px is system touch-slop), and **Re-centre** returns it to
  the identical pixel (y 1301.5 → 734.5 → 1301.5). Panning disables tracking, as in the
  original app; Re-centre restores it.
- Signed artifacts: `dist/MilepostsMod-1.0.0.apk` (new app) and
  `dist/Mileposts-original-patched.apk` (original + title/keep-screen-on patches).

## Not yet implemented (next steps)

- Waypoint group filter UI (data model already carries groups).
- Waypoint labels on the map with collision avoidance (currently first 25 only).
- GPX track logging (the original wrote a text debug log).
- Additional waypoint layers (e.g. junctions/level crossings): needs an OSM extract;
  Overpass was unreachable during development, so no derived data ships here.
