<div align="center">
  <img alt="Pomotroid" src=".github/images/pomotroid-title.png" width="800px">
</div>
<div align="center">
  <img alt="Pomotroid in action" src=".github/images/pomotroid-screens.png" width="800px">
</div>

<p align="center">Simple and visually-pleasing Pomodoro timer.</p>

---

- [Overview](#overview)
- [Features](#features)
- [Statistics](#statistics)
- [Themes](#themes)
- [Install](#install)
- [WebSocket API](#websocket-api)
- [Development](#development)
- [License](#license)

## Overview

Pomotroid is a simple and configurable Pomodoro timer. It aims to provide a visually-pleasing and reliable way to track productivity using the Pomodoro Technique.

Built with [Tauri 2](https://tauri.app), [Rust](https://www.rust-lang.org), and [Svelte 5](https://svelte.dev).

## Features

- **Configurable timer** — customise work duration, break durations, and the number of rounds per long break
- **Jira task picker** — before starting focus on desktop or Android, choose “Find my unfinished tasks” to search the configured Jira account's own unfinished issues (`assignee = currentUser() AND statusCategory != Done`), newest updates first. Results show the issue key, readable summary and status; click to fill the issue key without overwriting your focus description. Load more pages as needed. Jira URL/email/API Token are required, but Tempo submission need not be enabled and no Tempo Token is needed for searching. Search failures are shown explicitly; manual issue entry remains available. Searching/selecting never starts a timer or submits a worklog. This also works from strong reminders and floating-ball starts through the shared focus prompt.
- **Required focus and Jira task** — on desktop and Android, confirm a nonblank focus description and Jira issue (e.g. `ABC-123` or numeric `issueId`) before each new focus. Both previous values are prefilled locally, including strong-reminder and floating-ball starts. Cancelling leaves the timer and reminder unchanged; paused focus resumes and breaks do not require another submission.
- **Tempo worklogs** — in Settings → Jira / Tempo, configure your personal Tempo Token, HTTPS Jira site URL, Jira email and Jira API Token. Jira `/rest/api/3/myself` automatically identifies the author; there is no Account ID field. The Jira API Token authenticates identity/issue lookup; the Tempo Token authenticates worklog submission. Each confirmation creates a new Tempo Cloud v4 worklog from the local confirmation time, with duration equal to **configured focus time + configured short-break time** (including when short breaks are disabled or the current cycle ends in a long break). Pause/reset/early completion does not modify the submitted worklog. Network submission time counts toward the focus timer. Failure warns but permits starting by default; “Require successful Tempo submission” blocks until a valid worklog ID is returned. A durable lock prevents automatic retries after uncertain POSTs; changed durations also require verification rather than reusing an old receipt. Check Tempo and resolve any existing worklog before acknowledging verification and clearing the lock. Credentials are masked, stored locally, never logged or COS-synced; configure each device separately. Android uses its no-backup directory. Blank Token fields preserve saved credentials. Confirmed active issue/task is displayed on the timer screen; draft edits or failed starts do not replace the active task. The floating-ball menu opens Statistics on desktop and Android. Crimson White uses red focus, green short break and blue long break.
- **Statistics** — daily, weekly, and all-time session history with charts and a 52-week heatmap
- **38 bundled themes** — including Dracula, Nord, Tokyo Night, Catppuccin, Gruvbox, Rose Piné, and more; auto-switches with your OS light/dark preference
- **Custom themes** — drop a JSON file into the themes folder; applied instantly without a restart
- **Localization** — 8 languages: English, Spanish, French, German, Japanese, Chinese (Simplified), Turkish, and Portuguese; auto-detects OS language
- **Global shortcuts** — control the timer from anywhere, even when the window is hidden
- **Custom audio** — replace the built-in alert sounds with your own files
- **Tick sounds** — optional ticking during work and break rounds, independently toggleable
- **Dynamic tray icon** — progress arc updates in real time; reflects round type and pause state
- **Minimise / close to tray** — keep Pomotroid running in the background
- **Desktop notifications** — native OS alerts on round transitions
- **Compact mode** — a minimal set of controls appears when the window is resized small
- **Always on top** — optionally keep the timer above other windows
- **WebSocket server** — opt-in local server for stream overlays and external integrations
- **Diagnostic logging** — rotating log file with a one-click shortcut to the log folder

## Pause reminders

Paused work and break timers receive strong reminders after the configured reminder interval, respecting quiet hours and temporary snooze. In timer/reminder settings, **Start a new focus from pause reminders** is enabled by default on both desktop and Android: confirming Top1 starts a fresh focus from zero. Turn it off to resume the current timer with its progress intact and without another Top1 prompt. Regular Play/resume controls always resume the current timer.

## Statistics

Desktop and Android create the session record as soon as a round starts, including focus starts delayed by Jira/Tempo submission. Only naturally completed focus rounds count toward today's total; pause/resume does not create another session, and skipped/reset rounds do not count.

Pomotroid tracks every completed session and surfaces the data across three views: a daily summary with an hourly breakdown, a weekly bar chart with streak tracking, and an all-time 52-week heatmap.

<div align="center">
  <img alt="Pomotroid statistics window" src=".github/images/pomotroid-stats.png" width="800px">
</div>

## Themes

Pomotroid ships with 38 themes and supports fully custom themes with live hot-reload.

![Screenshots of Pomotroid using various themes](.github/images/pomotroid-themes-preview.png)

See [THEMES.md](./THEMES.md) for the full theme list and instructions on creating your own.

## Install

### Download

Download the latest release from the [releases](https://github.com/Splode/pomotroid/releases) page.

Available for **Windows** (installer + standalone exe), **macOS** (universal DMG), and **Linux** (`.deb` + AppImage).

> **Note:** Pomotroid is currently unsigned. Depending on your OS security settings you may see a warning on first launch — this is expected and can be safely dismissed.

### Linux notes

**System tray on GNOME:** GNOME does not display tray icons by default. To use the tray icon feature (Settings → System → Show in System Tray), install the [AppIndicator and KStatusNotifierItem Support](https://extensions.gnome.org/extension/615/appindicator-support/) extension, then log out and back in. On Fedora: `sudo dnf install gnome-shell-extension-appindicator`. On Debian/Ubuntu it is pre-installed. Other desktop environments (KDE Plasma, XFCE, Cinnamon, MATE) support tray icons natively with no extra steps.

### Homebrew (macOS)

```sh
brew install --cask pomotroid
```

> The Homebrew cask is maintained separately and may lag behind the latest release. Check the [releases](https://github.com/Splode/pomotroid/releases) page for the most current version.

## Custom Themes

Pomotroid supports user-created themes with automatic hot-reload — no restart required. See [THEMES.md](./THEMES.md) for directory paths, the full color reference, and a step-by-step guide.

## WebSocket API

Pomotroid exposes an optional WebSocket server (disabled by default) for integration with external tools, stream overlays, and automation scripts.

**Enable it** in Settings → Advanced → WebSocket Server, then connect to `ws://127.0.0.1:<port>` (default port: 1314).

### Messages

**Client → Server**

| Message                  | Description                     |
| ------------------------ | ------------------------------- |
| `{ "type": "getState" }` | Request the current timer state |

**Server → Client**

| Event         | Payload             | Description                                      |
| ------------- | ------------------- | ------------------------------------------------ |
| `state`       | `TimerState` object | Response to `getState`                           |
| `roundChange` | `TimerState` object | Fired whenever the timer advances to a new round |
| `error`       | `{ message }`       | Protocol error                                   |

`TimerState` fields: `elapsed_secs`, `total_secs`, `is_running`, `is_paused`, `round_type`, `work_round_number`, `work_rounds_total`.

## Development

See [CONTRIBUTING.md](./CONTRIBUTING.md) for full setup instructions, project structure, and the release process.

### Quick start

```bash
# Install dependencies
npm install

# Run in development mode (hot-reload)
npm run tauri dev

# Build a production release
npm run tauri build
```

### Browser preview

`npm run preview:app` serves the production frontend with a Tauri IPC mock, so
the UI (including the end-of-focus reminder and the floating ball) can be
exercised in a browser. No Rust build and no code signing are involved, which
makes it the quickest way to check behaviour on a machine where Smart App
Control blocks unsigned binaries.

```bash
npm run build
npm run preview:app   # then open http://127.0.0.1:4321/preview/
```

The preview runs an accelerated timer (`?speed=60` means one real second equals
60 timer seconds) and hosts a single shared backend, so the main window and the
floating ball stay in sync the way the two desktop windows do.

### Localization

UI strings live in `src/messages/<locale>.json` (en, es, fr, de, ja, zh, pt, tr). The compiled output in `src/paraglide/` is generated at build time and is not committed to the repository.

**During development**, the Paraglide Vite plugin compiles messages automatically whenever `npm run tauri dev` or `npm run tauri build` is run — no manual step required.

**After adding or changing message keys**, regenerate the output explicitly so that `svelte-check` and your editor can pick up the new types:

```bash
npm run paraglide:compile
```

This is also run automatically as part of `npm run check`.

## License

MIT &copy; [Christopher Murphy](https://github.com/Splode)
