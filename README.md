# Grab

Small, compact, low-resource downloader by HIZVOICE. Native views,
Kotlin only — no Compose, no AndroidX, no ads, no trackers.

- Paste or share any link: direct file, YouTube, TikTok, Facebook,
  Instagram, X (public posts; no-watermark stream preferred where the
  source exposes it), quality / audio-only picker
- Torrent + magnet download (pure-Kotlin BitTorrent engine: HTTP/UDP
  trackers, BEP9 magnet metadata, multi-file, piece SHA-1 verify,
  resume; no DHT/PEX/encryption in V1)
- Multi-thread segmented HTTP download, resume, pause, queue
  (2 at once), Wi-Fi-only toggle, foreground notification
- Downloads land in `Download/Grab` via MediaStore, so they show in
  Recent; correct filename + extension always (MIME + magic bytes)
- History with Open / Open in Files / SHA-256
- Extracted streams carry the page UA/Referer/cookies/Accept to
  every download path (segmented/resume/retry); a refused expired
  stream refreshes itself from the page link once
- Settings: Wi-Fi only, theme, update check against the public
  releases (no sign-in/token), auto check on by default (once a
  day, silent unless an update exists)
- Classic + Liquid Glass themes, word-pill bottom sheets for every
  dialog (Settings, extractor No watermark | Normal | Audio only
  picker — always shown, task menu, confirm, SHA, updates),
  thumb-bottom actions, status/nav insets on all surfaces,
  non-blocking progress circle
- minSdk 26 (Android 8+), targetSdk 35

Extractor reused from Files V1.5.27 work (own code; NewPipeExtractor
is GPL-3.0, youtubedl-android too big). Login walls, private posts
and DRM streams fail with a plain message.

Signing: CI signs with the fixed Grab key from the
`GRAB_KEYSTORE_B64` / `GRAB_KEYSTORE_PASSWORD` repo secrets and
fails the build if they are missing or the cert does not match —
no debug-signed release can be published. Keystore/password are
never committed (see .gitignore).
