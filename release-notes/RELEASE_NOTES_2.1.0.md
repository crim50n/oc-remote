# OC Remote v2.1.0 - Release Notes

OC Remote 2.1 makes it easier to find unread replies, respond from notifications, quote messages and customize the app.

**Updating from 2.0.0?** Tap **About → View release** and install one Full APK over the existing app. Most phones use `arm64-v8a`. Choose `armeabi-v7a` for 32-bit ARM or `x86_64` / `x86` for Intel devices. Do not uninstall first. Starting with 2.1.0, the updater selects your architecture automatically for future releases.

## Highlights

- **Unread replies:** see which sessions have new answers in the list, favorites and tabs. Filter by unread or running sessions, search categories, and sort by activity, creation date, title or unread first.
- **Notifications:** expand grouped reply previews and reply directly when send confirmation is off. These APKs use a persistent server connection. Encrypted push is available to custom builds configured with Firebase and a relay.
- **Chat:** select a passage to quote and comment on it. Share links, text and photos from Android into a draft without sending it. Retry failed image loads directly in chat.
- **Themes:** OC Mint Mono is the new default. Existing color choices are preserved. Build and export custom palettes with light and dark variants.
- **Server tools:** open MCP settings from the current chat or server settings from the session list. Provider sign-in handles device codes, browser callbacks and temporary status errors more reliably.
- **Background work and voice:** follow nested subagents and retries more accurately. Start GPT-Live without choosing a chat first. If the provider declines app tools, the call can continue in voice-only mode.
- **Files:** copy file and folder paths. Remove an item from Downloads history separately from deleting its file.

## Version

- `versionName`: `2.1.0`
- `versionCode`: `34`
