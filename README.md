# Claude Unread widget

Android home-screen widget that lists outstanding Claude replies, built from the Claude app's notifications (there is no public API for chat/unread state).

## How it decides what's outstanding
- **Added** when the Claude app (`com.anthropic.*`) posts a notification. Group summaries and ongoing notifications (e.g. voice mode) are ignored.
- **Cleared** when you tap the notification, Claude cancels it because you opened the chat, or you open it / tap ✕ / Clear from the widget (widget actions also remove the shade notification).
- **Kept** through anything else: swiping the notification away, Clear all, reboot, timeout, snooze, app update. Stored on-device only.

Optional **chat detection** (Accessibility → Claude Unread chat detection): watches only the Claude app; when a chat whose title matches a row stays open ~2 s, that row clears, even if you swiped its notification away. Uses header text outside scrolling lists so the chat list/drawer doesn't trigger it. Nothing on screen is stored.

Android can't see whether you actually typed a reply, so "answered" = you opened that chat.

## Install
1. On the phone, open the repo's **Releases → latest** (signed in to GitHub) and download `ClaudeUnread.apk`.
2. Install it (allow your browser to install unknown apps).
3. Open **Claude Unread** → **Grant notification access**. If the toggle is greyed out: App info → ⋮ → **Allow restricted settings**, then retry.
4. Long-press home screen → Widgets → **Claude Unread**.

Every push to `main` rebuilds and replaces the `latest` release. Builds share one signing key (`app/signing.keystore`), so updates install over the top and keep notification access.

## Widget
- **One row per chat**: repeat notifications for the same chat merge into one row with a ×N count; opening the chat clears them all.
- **Working rows**: ongoing Claude notifications (long tasks) show at the top as "Working…" (with % if Claude reports progress). They disappear when the ongoing notification ends; Claude's "done" notification, if any, becomes a normal unread row. Media/call-style ongoing notifications (e.g. voice mode) are ignored.
- **Running rows** (needs chat detection): if you leave Claude while a reply is still generating (a Stop button is on screen), that chat shows "Running · since <time>" until its reply notification arrives. Reopening the chat removes it; if no notification shows up within 30 min it becomes an unread row ("Finished while you were away").
- **Age tint**: chats waiting more than 12 h get an orange-tinted card and time. The widget redraws hourly so this updates on its own.
Count badge, chat title, preview (2 lines), time received. Tap a row to jump to that chat (falls back to opening Claude if the original notification intent is gone, e.g. after a reboot). Light/dark aware, Claude-orange accent.
