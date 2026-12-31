# SOURCE-RELEASE-NOTES — native 1.6.28

Complete corresponding source for the native 1.6.28 release, offered under
GPL-3.0-or-later (see `LICENSE`). This is a sanitized snapshot of the
development repository at commit `1692db950d2df85b056090581768f0be4a6b74be`; it differs from that repository
as follows.

## Not included (exclusions)

- **Internal QA / gate records** (`GATES*.md`, `gates/`, `evidence/`,
  `scratch/`, `scripts/gates/`): process records, not Corresponding Source;
  they carry internal device identifiers, operator notes and deploy paths.
- **Distribution binaries** (`wardriving-native-*.apk`): this offer is for
  source; the APKs ship through the in-app updater. *Consequence: the 3
  `test_client_manifest.py` tests that assert APK presence fail in this
  source-only tree **by design**.*
- **Third-party device installer** (native tree — an iOS device-install
  script): embeds another party's device UDID, name and SSH target.
- **Junk / build artifacts**: files named `1` / `2`, `.kotlin/` logs,
  `__pycache__/`, `*.pyc`, `.pytest_cache/`.

## Changed (sanitization)

- Personal contact email -> `hello@buffalora.org`; copyright holder ->
  "Upstate Information Systems, LLC".
- A device test credential (moto-g client secret) -> a synthetic value; the
  `client_id` is retained (an identifier is not a credential) and the real
  secret was rotated by the operator.
- Operator-specific device SSH target / iPhone UDID / Android adb serial in
  dev tooling -> environment variables.
- A tailnet IP example -> a placeholder; real-coverage GeoJSON files are
  marked generated / not bundled.
- Real survey coordinates in several test fixtures, code comments and
  documentation -> synthetic metro-area values or genericized.
- A third party's name and device model (in docs and scripts) -> generic
  phrasing ("an iPhone 12"); the third-party installer script is excluded.

## Added

- `meshtastic-sdk-fork/` (native tree only) — the COMPLETE source of the
    patched Meshtastic Kotlin SDK the apps link against:
  full upstream tree at the `wardriving/seed-nonfatal` tip,
  `wv-sdk-fork-v0.2.0-to-wardriving-tip.patch` (applies cleanly to upstream
  tag `v0.2.0`), `wardriving-seed-nonfatal.bundle` (`git bundle verify`-able),
  and the reproduce-and-publish recipe (`README-FORK.md` +
  `publish-to-maven-local.sh`). Upstream `v0.2.0` is an ancestor of the tip.
- This `SOURCE-RELEASE-NOTES.md`.

## Source offer (GPL-3.0 §6)

The complete corresponding source is available at no charge to anyone, in
the Wardriving repositories linked at the project's open-source page,
**https://buffalora.org/opensource/**. See `README.md` and
`THIRD_PARTY_NOTICES.md` for the full written offer.
