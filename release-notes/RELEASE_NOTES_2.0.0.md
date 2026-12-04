# OC Remote v2.0.0 - Release Notes

OC Remote 2.0 adds a voice assistant that can work across coding sessions, a single place to follow background work, and new tools for managing terminals, files and projects. Install `oc-remote-2.0.0.apk` to update the existing GitHub edition.

## Highlights

- **Voice assistant:** start a call, find a project or session by voice, ask what happened there, and send a task without switching away from the chat you are reading. Minimize the call to a draggable orb, reopen it from the notification, or read the saved transcript in one window. Model access depends on your configured provider; permission requests and form replies still require on-screen confirmation.
- **Background work:** open one panel to see running subagents and shell commands, including which session owns a command. Read its output or cancel it in the same panel, or select a subagent to open its chat. Completed commands stay in history without inflating the active count.
- **Chat and sessions:** follow a session ID directly from a message, delete the current session with confirmation, or revert a message with images and resend the restored attachments. Archive sessions from chat and browse them from the server’s session list; restoring an archived session requires V2.
- **Files and projects:** navigate folders with breadcrumbs, copy server paths, and track file transfers in a shared progress panel. Manage worktrees and start a chat in a chosen checkout. Compatible V2 servers can watch an open file and warn before you overwrite remote edits; V1 users can preview, import and apply Git patches.
- **Terminal:** use the same terminal view for workspace shells and supported V2 session terminals. If another client holds input control, you can observe without taking over. Reconnection and replay improvements help preserve output; selection and wrapping now respect wide and combining characters.
- **Server tools:** pair with a V2 server by code or link, answer supported forms natively, and manage MCP connections. On compatible servers, **Settings → Advanced → Experimental features** exposes tools such as standalone generation, web search, and saved permission rules.
- **Local OpenCode in Termux:** update the runtime controller without reinstalling Debian. Updating the current OpenCode version and switching between V1 and V2 are separate actions.
- **Updates and extensions:** read release notes in the app and download an update verified against its checksum and signing certificate. View session context statistics or load compatible read-only views from server GUI plugins.
- **Settings and appearance:** choose a fixed color palette or follow Material You, use the refreshed AMOLED chat layout, and look for the new mint-and-cream app icon. Persistent diagnostic logging is off unless you select a level; existing explicit choices are preserved.
- **Optional encrypted credential sync:** include device-saved API keys and server passwords using a separate passphrase. Update **all devices** before syncing API keys: older clients cannot read snapshots containing them.

## Version

- `versionName`: `2.0.0`
- `versionCode`: `33`
