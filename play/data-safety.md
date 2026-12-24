# Data safety answers

For Hex for Android (`ly.anoma.hex`), including its input method and bundled libraries:

| Play declaration | Answer |
| --- | --- |
| Does the app collect or share any required user data types? | **No.** The developer does not collect or share user data. Optional user-initiated requests go directly to the user's chosen services over HTTPS. |
| Data types selected | **None** collected by the developer. Optional, user-enabled features send data directly to third-party endpoints listed below. |
| Is data encrypted in transit? | **Yes.** All network requests (model downloads, emoji packs, Emoji Kitchen, GIF search, and optional OpenCode Go AI requests) use HTTPS. |
| Account creation or account deletion URL | **No account creation.** No account-deletion URL applies. |
| Data deletion | There is no developer server-side user data to delete. Clearing Hex’s Android app storage or uninstalling it removes local settings, encrypted API keys, plaintext learned typing data (`hex_learned_v1.dat`, `hex_corrections_v1.tsv`), user-pinned clipboard items (`pinned_clips.tsv`), correction counts, emoji packs and downloaded speech models. |
| Independent security review or certification | **No claim.** |

**Why the internet permission is present:**
- **Speech models (`huggingface.co`):** Optional downloads of public models — Whisper small (190 MB), Orukeet (671 MB), and Cohere Nano — over HTTPS with exact size and SHA-256 verification. The host sees the source IP; Hex sends no audio, text, transcript or device identifier. The bundled Whisper tiny model (32 MB) works offline from first launch.
- **Optional AI features (`opencode.ai`):** Off by default. If the user provides their own OpenCode Go API key (stored encrypted with Android Keystore AES-256-GCM), optional AI structuring, the AI text rewrite bar, and opt-in background learning consolidation send text (never app names, passwords, sensitive fields or incognito fields) over HTTPS directly to `opencode.ai`.
- **GIF search (`api.klipy.com` / `api.giphy.com`):** On demand only when the user opens the GIF tab or enters a search query (disabled in passwords, sensitive fields and incognito mode). Temporary share files are purged via TTL (60 s) and on destroy.
- **Emoji Kitchen (`www.gstatic.com`):** On demand when enabled, fetching mashup PNGs over HTTPS (disabled in passwords, sensitive fields and incognito mode).
- **Optional Emoji Packs (`github.com` / `raw.githubusercontent.com`):** User-initiated font downloads over HTTPS using immutable pinned URLs verified by exact byte count and SHA-256.

**On-device storage and typing models:** Hex bundles six on-device typing models (`en`, `es`, `de`, `nb`, `fr`, `it`). The microphone is used only when the person starts dictation; audio is processed in memory and is never saved as a recording. `LearnedModel` (`hex_learned_v1.dat`, `hex_corrections_v1.tsv`) and user-pinned clipboard items (excluding sensitive and OTP items) are stored as plaintext in private, non-backed-up app storage. Recent clipboard items stay strictly in RAM (max 20, 60-minute TTL).

**Privacy policy URL:** https://dev.anoma.ly/hex/privacy

**In-app text:** Settings → Privacy → Privacy policy, from [the Android policy](policy/privacy-policy.txt). The live page currently says it covers only iPhone; add the Android text to the same URL before submission.

[Play’s Data safety definitions](https://support.google.com/googleplay/android-developer/answer/10787469)
