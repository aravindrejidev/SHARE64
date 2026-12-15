<!--
  RELEASE NOTICE - shown by the in-app updater.
  Edit this file BEFORE you run the Release workflow. Everything below this comment is what people
  see under "What's new" when they update. (This comment itself is never shown.)
  Supported: # headings, - bullets, 1. numbered lists, **bold**, *italic*, `code`, [links](url), > quotes.
-->

# SHARE64 1.1.6

## What's new

**Block a device**
- An incoming-file card now has **Block this device** (also on the notification and on the TV). A blocked device can never send you anything: you are not asked, even with automatic accepting on, and it is not told it was blocked.
- Settings, *Blocked devices* lists them, and each can be unblocked.

**Not enough space? You hear it first**
- If a file will not fit, the offer says so right away (how much it needs, how much is free) and Accept is switched off. Free some space and it comes back by itself. Before, the file was refused only after you pressed Accept.

**Quick Settings tile**
- Add the **SHARE64** tile to your Quick Settings panel to switch sharing on and off without opening the app.

**Direct Share**
- The devices you sent files to most recently now appear right in Android's share sheet. Pick one in the gallery or any other app and the files go straight to it.

**Share with anyone: PIN and limits**
- New settings in *Share with anyone* (phone and TV): **Ask for a PIN** (a new 4-digit PIN each time, shown next to the QR code), a **time limit** and a **download limit**. A session that reaches its limit ends by itself; downloads that are already running may finish.
- Browsers and phones with SHARE64 are asked for the PIN before they can even ask to join. Wrong guesses are slowed down.

**Sort files by type**
- New setting *Sort files by type*: photos go to Pictures, videos to Movies and music to Music (each in a SHARE64 folder, or in folders inside the download folder you chose). Everything else stays where it was.

**TV**
- Settings has a **Debug log** now: read it on the TV or save it as a text file next to your received files, then send it to a phone with SHARE64.

**New update pop-up**
- The update sheet has a new look: a header with an *Update available* chip and a close button, the app card with the version change, three facts (processor, size, source), the changelog, and **GitHub** and **Download Update** buttons pinned at the bottom. The cards slide in one by one.
- Fixed: after scrolling to the end of the sheet, pulling further no longer makes it shake. Release notes are now part of the one scrolling area instead of a second scroll inside it.

**Also**
- The text at the top of the phone screens no longer slides under the clock and status icons when you scroll.
- Declining an offer now removes its card right away.
- Dependency downloads are retried more often during builds (fewer failures from 429 errors).

## Good to know

- On some phones Android does not let a Quick Settings tile start the background service. Then the tile opens SHARE64 for a moment, and sharing starts from there.
- Blocking is per device. If you change your mind, unblock it in Settings.
- "Share with anyone" pages are not encrypted (they are plain web pages). A PIN keeps casual visitors out; allow only people you know.
