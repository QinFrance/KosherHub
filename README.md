# JHub

A small, English-first catalog of phones, Android apps, and ROMs.

## Kotlin throughout

The interface uses **Compose Multiplatform UI on Kotlin/Wasm**, real Material 3 components and `MaterialExpressiveTheme`. It replaces the earlier Compose HTML implementation. All application and ingestion logic is Kotlin. The only JavaScript delivered to browsers is generated compiler/Skia runtime glue; generated builds are published as Pages artifacts, not committed as hand-written source.

The palette has exactly two families: blue and achromatic neutrals. Every Material color role is explicitly set for light and dark themes. Genuine app logos are bundled locally and rendered in monochrome. Google Material Symbols Rounded are bundled locally under Apache 2.0. Noto Sans Hebrew supports both English and Hebrew names and is bundled under the SIL Open Font License. Sources and hashes are in `resources/`.

Desktop uses a compact side navigation and adaptive grids. Mobile uses a bottom navigation bar. App, phone and file details have their own shareable hash routes, parent Back controls, and native browser Back/Forward support. Search/filter state survives returning from a detail page. Browsing and downloading require no account; the site sets no cookies and includes no trackers, ads, or saved preferences. Submitting a contribution opens GitHub and requires a GitHub account.

## Build

Java 21, Gradle 8.14.3:

```sh
gradle :backend:test
gradle :backend:run --args='--sync'
gradle :backend:run --args='--mirror'
gradle :backend:run --args='--assets'
gradle :frontend:wasmJsBrowserDistribution
gradle :backend:run
```

The frontend build depends on exporting the latest catalog. `--assets` reconstructs all 16 genuine app logos and the font from exact reviewed upstream URLs, sizes, Git blob identities and SHA-256 hashes. Kotlin/Wasm needs a modern browser with WasmGC support.

GitHub Pages serves the compiled site and generated `catalog.json`. The Kotlin/Ktor server is also supplied for separate JVM hosting, with `/health`, `/api/catalog`, `/api/devices`, `/api/apps`, `/api/roms`, and static files. Pages does not run a permanent JVM server. `PORT`, `CATALOG_PATH`, and `FRONTEND_PATH` configure server-only deployment.

## Hosting and automation

The daily catalog workflow tests the backend, refreshes known sources, mirrors reviewed APK/source pairs, rebuilds local icons, and publishes a Pages artifact. Firmware mirroring uses a separate Kotlin streaming workflow, with one temporary file at a time, size limits, source and target SHA-256 verification, resumable checkpoints and immutable target names. Files are hosted in this repository's GitHub Releases, not inside Git history. Verified mirror metadata is merged into the site after each completed workflow, including partial results.

The approved firmware sources are DietDroid and Noochtech, requested by the owner for migration. **DietDroid's repository is private**: this repository's automatic GitHub token cannot read its binary assets. That source remains explicitly reported as incomplete until those assets are made accessible through an authorized transfer. Public Noochtech transfers operate independently. No credentials are invented or copied from the browser. Provenance, upstream requirements and embedded notices are retained; no blanket copyright license or kosher certification is asserted.

Simple Keyboard is an unmodified Apache-2.0 APK with its license, notices and source archive. Fossify Calculator 1.4.0 is hosted with its exact reviewed F-Droid corresponding-source package, Fossify Commons 6.1.0 sources, GPL license and notices. New GPL versions require a corresponding-source review before mirroring. CFOP contributes 14 factual app records under its separate CC-BY-NC-SA-4.0 metadata license; unverified third-party binary rights are not inferred from that catalog license. Their original release downloads remain available until redistribution requirements are established.

Phone, app, ROM, guide and tool contributions use [GitHub Issue forms](https://github.com/QinFrance/KosherHub/issues/new/choose), available through the site's **Contribute** page. Kotlin validates the exact public GitHub release asset and prepares an immutable review branch and pull request. A maintainer reviews the source, redistribution terms, compatibility and installation notes before merging. Only merged records under `data/contributions/` can enter the separate mirror step; the current issue body and exact upstream asset metadata are rechecked before downloading. Files are never executed. A successful, size- and SHA-256-verified transfer to JHub Releases is required before the contribution appears in the public catalog. Failed updates retain the previous published version. Regular source refreshes do not depend on contributions. See [CONTRIBUTING.md](CONTRIBUTING.md) for the complete process.


## Archive and source availability

The reviewed DietDroid Drive inventory contains 81 files across nine phones and shared tools. JHub lists the original sources and uses a verified backup when one matches the same file revision. The archive backup workflow is available on demand. The scheduled source check distinguishes missing files, access restrictions and temporary failures, and updates one GitHub issue for links that need attention.

Contributors can submit a phone or a batch of up to 100 catalog changes. A maintainer reviews the complete batch. Approved batch ROMs are eligible for publication after a 24-hour waiting period. Website improvements use their own issue form. See [the contribution guide](CONTRIBUTING.md).

The public Markdown index, `llms.txt` and `catalog.json` are generated from the same catalog as the UI. A read-only MCP server runs locally over stdio. See [agent access](docs/AGENT_ACCESS.md).

## Community

Contact uses GitHub issues. The coffee icon opens a support dialog; no payment destination has been invented. The Shalom Karr prototype's fictional apps and `.test` downloads are not represented as real downloads.

Application code is MIT licensed. Data, font, icon, APK and source-archive licenses remain separate and retain their attribution. Never commit credentials, private chat content, private contact details, or runtime files.

## Catalog sections

Main navigation: Phones, ROMs, Guides and Tools. The app catalog is a subgroup in Tools; existing `#apps` and app detail links remain valid. Guide and tool downloads retain their original device/resource indices, so saved links keep working.

`data/sections.json` is the canonical list for additional entries. It starts empty: no provider claims, ratings, or reviews are fabricated. Each entry has a unique slug `id`, `title`, a section key in `section`, and optional `summary`, `body`, `deviceId`, `url`, and `source`. Legacy filter/review keys remain supported by the data model, without adding them to public navigation. Edit this file and push to rebuild the public catalog. Removing an entry here removes it from the next export.

The Ktor API also exposes section counts at `/api/sections`, device resource lists at `/api/guides` and `/api/tools`, and published entries at `/api/filters` and `/api/reviews`.


### Community app imports

The public navigation focuses on Phones, ROMs, Guides and Tools; Apps remains a Tools subgroup and existing `#apps` links still work.

`data/community-apps.json` records the public JTech Uploaded Apps topic (990): original post links, filenames, variants, compatibility statements, installation instructions and credits. It records exact coverage and source access failures. Community claims are preserved as source claims, not independently certified compatibility or filtering. Placeholder entries from the Shalom-Karr prototype are excluded; `data/community-source-status.json` records that source status.

The Kotlin `--sync-community` command refreshes the approved public topic when accessible and retains the last verified snapshot on access failures. `--mirror-community` streams eligible public uploads into immutable, content-addressed JHub GitHub Releases, checks the APK container and package metadata, and records SHA-256, size and provenance in `data/community-mirrors.json`. APK archives retain their ZIP download type. Source commands are displayed as setup notes and never executed by ingestion. External, paid or rights-restricted entries remain pending until their actual files and terms are reviewed. A catalog owner's permission does not replace the underlying app's license.

The separate **Mirror community apps** workflow runs daily and checkpoints completed transfers before proceeding. A source block preserves the catalog and verified mirrors, records remaining files as unavailable, and does not mark untransferred files as hosted. Its completion triggers a Pages rebuild. No upstream authentication or permanent cross-repository token is configured.


### Phone gallery visuals

The Compose gallery uses bundled product images for each supported phone and a generated Qin F21 Pro hero illustration. `resources/phones/phone-images.json` records the image sources and checksums. Product photographs retain their original ownership and are not relicensed by the repository's code license. The Pro Plus uses a representative shared-series exterior image; its Unisoc T310 variant remains explicitly identified. The photos are rendered in grayscale within the blue and neutral light/dark themes. All files are served with the site, without third-party image requests.

The original hero PNG is preserved in three Base64 transport parts under `resources/phones/hero/`. The existing `--assets` preparation step reconstructs it byte for byte before frontend compilation and verifies its exact length and SHA-256. This is packaging only; it does not transform or regenerate the image.
