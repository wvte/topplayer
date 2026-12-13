# Topplayer release repo

This repo builds the releases. The source lives in `wvte/topplayer-source`
(private, checked out next to this one as `../topplayer-source`); read its
CLAUDE.md first.

- `ios/` and `desktop/` are copies made by `tools/sync-public` in the source repo.
  Change them there, not here. `desktop/core/` holds the shared Java core and the built UI.
- `.github/workflows/ios.yml` builds the IPA and the Mac DMG, `windows.yml` the Windows installer.
  Both publish to the `ios-latest`, `mac-latest` and `windows-latest` releases.
- `downloads/` holds the Android APKs.

## Token rules (Headroom)

- CI status and logs: `../topplayer-source/tools/cilog [windows|ios] [run] [--all]`, never a raw job log.
- `gh api` always with `--jq` and only the fields you need.
- The built UI and `downloads/` are hidden from search by `.ignore`.
- Replies at L2: no preamble, don't repeat what is on screen, point to `path:line`.
