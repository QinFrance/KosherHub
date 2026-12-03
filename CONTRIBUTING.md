# Contribute to JHub

Open [Contribute](https://hub.jtechforums.org/#contribute) or choose a [GitHub issue form](https://github.com/QinFrance/KosherHub/issues/new/choose). Browsing is public. Submitting needs a GitHub account.

- Use **Phone** to add or update a single model. Include its ID, name, brand, subtitle, icon and official source.
- Use **Batch** to propose up to 100 phone, app, ROM, guide and tool changes in one issue. You can ask your agent to prepare the JSON below and review it before posting.
- Use **Website improvement** for site feedback or improvements. Code contributions can go through pull requests.

One valid batch produces one review. The maintainer approves it by merging. Batch listings use the original source links, and ROM rows can appear on the first build at least 24 hours after the proposal was prepared. GitHub posts the review link on the issue. Keep personal details and credentials out of public proposals.

## Batch JSON

Each row takes `action` (`add` by default or `update`). Use lowercase stable IDs and public HTTPS sources. For an update, use the existing ID or, for a device resource, its exact original `replacesUrl` and existing section. Leave unused arrays empty.

| Array | Fields |
|---|---|
| `phones` | `id`, `name`, `brand`, `subtitle`, `icon`, `sourceUrl`. Icons are `phone`, `bar`, `flip`, `touch`, `rugged`. |
| `apps` | `id`, `name`, `summary`, `category`, `version`, `downloadUrl`, `sourceUrl`, `license`, `compatibility`, `installation`. |
| `resources` | `deviceId`, `title`, `section` (`roms`, `guides`, `tools`), `url`, `sourceUrl`, `license`, `notes`. Add `replacesUrl` for updates. |
| `entries` | `id`, `title`, `section` (`guides`, `tools`), `summary`, `body`, `deviceIds`, `sourceUrl`, `license`. |

```json
{
  "schemaVersion": 1,
  "phones": [],
  "apps": [],
  "resources": [],
  "entries": []
}
```

Paste the completed object into **Batch JSON**. Supply the exact variant and compatibility notes for firmware. A missing required field or conflicting ID sends the whole batch back for correction. Review the latest issue revision and its single record under `data/content-submissions/` before merging.

## Individual file proposals for JHub hosting

The [app](https://github.com/QinFrance/KosherHub/issues/new?template=app.yml) and [ROM](https://github.com/QinFrance/KosherHub/issues/new?template=rom.yml) forms also support review for hosting a single approved release file. ROM transfers wait at least 24 hours after the proposal is prepared.

Provide an exact file from a public GitHub release, its version, source, redistribution terms, compatibility and installation instructions. For updates, identify the existing app ID or the exact device ID and original ROM URL. App detail and ROM detail pages can prefill these identifiers. The form's request type must still be selected.

Issues and proposed metadata are public. Do not include private contact information, credentials, access tokens or private download links. APKs must be no larger than 512 MiB; ROM files must be smaller than 2 GiB. Apps must be APKs; ROMs must be supported firmware archives or images. Other sources can be discussed through the contact form for manual review.

## What happens next

1. Kotlin checks the form and the exact upstream release asset metadata. It does not download or execute the submitted file during this step.
2. The bot prepares a review branch and pull request containing one canonical record at `data/contributions/issue-N.json`. If repository policy prevents automatic pull requests, its comment supplies a comparison link to open the review manually.
3. A maintainer reviews the upstream identity, redistribution evidence, exact version, compatibility, installation notes and required notices. Merging that record approves it for the separate hosting step.
4. CI rechecks the current issue body and upstream file identity, then transfers the approved file to JHub Releases. A verified size and SHA-256 are required before the entry is published.

Editing an issue creates a fresh review branch. Review the latest proposal; a stale issue-body digest prevents an older unmirrored proposal from publishing. Repeating the same issue content reuses its review branch. A failed transfer leaves an existing published version available; a new entry waits until its file is successfully hosted.

## Maintainer notes

Review the issue and the single proposed JSON record before merging. A passing metadata check is not an antivirus scan, a compatibility test or kosher certification. Source commands are documentation; ingestion never installs APKs or flashes firmware.

Keep author attribution, licenses and any source obligations. Permission to copy a catalog does not establish redistribution rights for every file it lists. For a copyleft APK, the automated path accepts a corresponding-source archive at `https://github.com/owner/project/archive/FULL_40_CHARACTER_COMMIT.tar.gz` and mirrors it with the APK. The maintainer must still review whether that archive includes the required source components, build material and notices. If additional components or a different source package are needed, arrange those through manual review before publication. Missing or unsupported source archives leave the proposal pending.

The canonical contribution records are separate from generated `data/catalog.json`, so a routine DietDroid or community refresh does not overwrite them. Verified transfers are tracked in `data/contribution-mirrors.json`, bound to the approved record and exact artifact. Fix a proposal through its issue and review the resulting fresh branch; do not approve a different file merely because its name matches an older version.

Use [Contact](https://github.com/QinFrance/KosherHub/issues/new?template=contact.yml) for bugs, corrections or questions. The site's existing automated source refreshes continue independently of contributions.
