// Typed wrappers around Tauri invoke() and listen().
// All backend communication goes through this module.

import { invoke } from '@tauri-apps/api/core';
import { listen, type UnlistenFn } from '@tauri-apps/api/event';
import { open as dialogOpen } from '@tauri-apps/plugin-dialog';
import type {
  TimerState,
  Settings,
  Theme,
  CustomAudioInfo,
  DetailedStats,
  HeatmapStats,
  RangeStats,
  UpdateInfo,
  ReminderPayload,
  ReminderSnapshot,
} from '$lib/types';

// --- Timer commands ---

export const timerToggle = () => invoke<void>('timer_toggle');
export const timerReset = () => invoke<void>('timer_reset');
export const timerRestartRound = () => invoke<void>('timer_restart_round');
export const timerSkip = () => invoke<void>('timer_skip');
export const getTimerState = () => invoke<TimerState>('timer_get_state');

export interface FocusTaskSnapshot {
  required: boolean;
  task: string;
  issue: string;
  active_task: string;
  active_issue: string;
}
export const getFocusTask = () => invoke<FocusTaskSnapshot>('focus_task_get');
export interface FocusStartResult { warning: string | null; worklog_id: number | null; }
export const confirmFocusTask = (task: string, issue: string) =>
  invoke<FocusStartResult>('focus_task_confirm', { task, issue });
export const cancelFocusTask = () => invoke<void>('focus_task_cancel');
export const onFocusTaskRequired = (cb: (state: FocusTaskSnapshot) => void) =>
  listen<FocusTaskSnapshot>('focus:task-required', (event) => cb(event.payload));

export interface TempoConfig {
  enabled: boolean;
  require_success: boolean;
  account_id: string;
  jira_url: string;
  jira_email: string;
  token: string;
  jira_token: string;
}
export interface TempoConfigView extends Omit<TempoConfig, 'token' | 'jira_token'> {
  has_token: boolean;
  has_jira_token: boolean;
  pending_submission: boolean;
}
export const getTempoConfig = () => invoke<TempoConfigView>('tempo_get_config');
export const setTempoConfig = (config: TempoConfig) => invoke<void>('tempo_set_config', { config });
export const clearTempoSubmission = () => invoke<void>('tempo_clear_submission');
export interface JiraIssue { key: string; summary: string; status: string; }
export interface JiraIssuePage { issues: JiraIssue[]; next_page_token: string | null; }
export const searchMyJiraIssues = (nextPageToken: string | null = null) =>
  invoke<JiraIssuePage>('jira_search_my_issues', { nextPageToken });

// --- Settings commands ---

export const getSettings = () => invoke<Settings>('settings_get');
/** Save a single setting key/value pair and receive the full updated settings. */
export const setSetting = (key: string, value: string) =>
  invoke<Settings>('settings_set', { key, value });
export const resetSettings = () => invoke<Settings>('settings_reset_defaults');
export const reloadShortcuts = () => invoke<void>('shortcuts_reload');

// --- Theme commands ---

export const getThemes = () => invoke<Theme[]>('themes_list');

// --- Notification commands ---

export const notificationShow = (title: string, body: string) =>
  invoke<void>('notification_show', { title, body });

// --- Window commands ---

export const setWindowVisibility = (visible: boolean) =>
  invoke<void>('window_set_visibility', { visible });

// --- Reminder commands（番茄结束强提醒） ---

/** 当前提醒状态（刷新后恢复遮罩用）。 */
export const getReminderState = () => invoke<ReminderSnapshot>('reminder_get_state');

/** 关闭提醒并还原窗口。 */
export const reminderDismiss = () => invoke<void>('reminder_dismiss');

/** 从提醒里直接开始下一个番茄。 */
export const reminderStartNextWork = () => invoke<void>('reminder_start_next_work');

// --- Floating ball commands（悬浮球） ---

/** 悬浮球点击「打开主窗口」。 */
export const floatingBallFocusMain = () => invoke<void>('floating_ball_focus_main');

/** 悬浮球右键菜单（原生菜单，可超出小窗口边界）。 */
export const floatingBallContextMenu = (labels: {
  start: string;
  pause: string;
  reset: string;
  skip: string;
  open: string;
  settings: string;
  stats: string;
  toggleAot: string;
  hide: string;
  isRunning: boolean;
  alwaysOnTop: boolean;
}) => invoke<void>('floating_ball_context_menu', labels);

/** 原生右键菜单点击结果。 */
export const onFloatingMenu = (
  cb: (action: 'toggle' | 'reset' | 'skip' | 'open' | 'settings' | 'stats' | 'toggle-aot' | 'hide') => void
): Promise<UnlistenFn> =>
  listen<'toggle' | 'reset' | 'skip' | 'open' | 'settings' | 'stats' | 'toggle-aot' | 'hide'>(
    'floating:menu',
    (e) => cb(e.payload)
  );

// --- 腾讯云 COS 云同步 ---

export interface SyncConfigView {
  access_key_id: string;
  bucket: string;
  endpoint: string;
  enabled: boolean;
  interval_mins: number;
  has_secret: boolean;
}

export interface SyncResult {
  pushed: number;
  pulled: number;
  merged: number;
  message: string;
}

export const syncGetConfig = () => invoke<SyncConfigView>('sync_get_config');

export const syncSetConfig = (args: {
  accessKeyId: string;
  accessKeySecret: string;
  bucket: string;
  endpoint: string;
  enabled: boolean;
  intervalMins: number;
}) => invoke<void>('sync_set_config', args);

export const syncNow = () => invoke<SyncResult>('sync_now');
export const syncPull = () => invoke<SyncResult>('sync_pull');
export const syncPush = () => invoke<SyncResult>('sync_push');

// --- 遗留安装 ---

/** 返回遗留的旧版安装目录（如 `C:\Program Files\Pomotroid`），干净时为 `null`。 */
export const staleInstallPath = () => invoke<string | null>('stale_install_path');

/** 以管理员身份清理遗留安装。 */
export const removeStaleInstall = (path: string) =>
  invoke<void>('remove_stale_install', { path });

// --- 静默时段 / 法定工作日 ---

export interface WorkdayInfo {
  date: string;
  is_workday: boolean;
  from_cache: boolean;
}

export interface SnoozeState {
  until: number;
  active: boolean;
  remaining_secs: number;
}

export const workdayToday = () => invoke<WorkdayInfo>('workday_today');
export const quietSnooze = (minutes: number) => invoke<number>('quiet_snooze', { minutes });
export const quietSnoozeState = () => invoke<SnoozeState>('quiet_snooze_state');

// --- Audio commands ---

export const getCustomAudioInfo = () => invoke<CustomAudioInfo>('audio_get_custom_info');

/** Copy `srcPath` to the config dir for `cue`; returns the display name. */
export const setCustomAudio = (cue: string, srcPath: string) =>
  invoke<string>('audio_set_custom', { cue, srcPath });

/** Delete the custom file for `cue` and revert to the built-in sound. */
export const clearCustomAudio = (cue: string) => invoke<void>('audio_clear_custom', { cue });

/** Open a native file picker filtered to audio formats. Returns a path or null. */
export const openAudioFilePicker = (): Promise<string | null> =>
  dialogOpen({
    multiple: false,
    filters: [{ name: 'Audio', extensions: ['mp3', 'wav', 'ogg'] }],
  }) as Promise<string | null>;

// --- Diagnostic log commands ---

/** Open the application log directory in the OS file manager. */
export const openLogDir = () => invoke<void>('open_log_dir');

/** Return the resolved log directory path as a string. */
export const getLogDir = () => invoke<string>('get_log_dir');

/** Return the compile-time build version string (e.g. `1.0.0-dev.80+20b2d87`). */
export const appVersion = () => invoke<string>('app_version');

// --- Sessions commands ---

export const clearSessionHistory = () => invoke<void>('sessions_clear');

// --- Stats commands ---

/** Daily + weekly data + streak in one call (Today and This Week tabs). */
export const statsGetDetailed = () => invoke<DetailedStats>('stats_get_detailed');

/** Heatmap entries + lifetime totals (All Time tab). */
export const statsGetHeatmap = () => invoke<HeatmapStats>('stats_get_heatmap');

/** 任意日期区间（含两端，YYYY-MM-DD）的统计，供日/周/月/年视图共用。 */
export const statsGetRange = (start: string, end: string) =>
  invoke<RangeStats>('stats_get_range', { start, end });

// --- Platform commands ---

export const accessibilityTrusted = () => invoke<boolean>('accessibility_trusted');

/** Returns true if the system tray is usable on this platform/install.
 *  On Linux this probes for libayatana-appindicator3 / libappindicator3 at
 *  runtime; on macOS and Windows it always returns true. */
export const traySupported = () => invoke<boolean>('tray_supported');

// --- Updater commands ---

/** Check for an available update. Returns update info or null if already up to date. */
export const checkUpdate = () => invoke<UpdateInfo | null>('check_update');

/** Download, install, and immediately relaunch with the pending update. */
export const installUpdate = () => invoke<void>('install_update');

// --- Event listeners ---

export const onTimerTick = (
  cb: (payload: { elapsed_secs: number; total_secs: number }) => void
): Promise<UnlistenFn> =>
  listen<{ elapsed_secs: number; total_secs: number }>('timer:tick', (e) => cb(e.payload));

export const onTimerPaused = (
  cb: (payload: { elapsed_secs: number }) => void
): Promise<UnlistenFn> => listen<{ elapsed_secs: number }>('timer:paused', (e) => cb(e.payload));

export const onTimerResumed = (
  cb: (payload: { elapsed_secs: number }) => void
): Promise<UnlistenFn> => listen<{ elapsed_secs: number }>('timer:resumed', (e) => cb(e.payload));

export const onRoundChange = (cb: (state: TimerState) => void): Promise<UnlistenFn> =>
  listen<TimerState>('timer:round-change', (e) => cb(e.payload));

export const onTimerReset = (cb: (state: TimerState) => void): Promise<UnlistenFn> =>
  listen<TimerState>('timer:reset', (e) => cb(e.payload));

export const onSettingsChanged = (cb: (settings: Settings) => void): Promise<UnlistenFn> =>
  listen<Settings>('settings:changed', (e) => cb(e.payload));

export const onThemesChanged = (cb: (themes: Theme[]) => void): Promise<UnlistenFn> =>
  listen<Theme[]>('themes:changed', (e) => cb(e.payload));

export const onSessionsCleared = (cb: () => void): Promise<UnlistenFn> =>
  listen<void>('sessions:cleared', () => cb());

/** 托盘/悬浮球等原生入口请求前端切换页面（如 "stats"）。 */
export const onNavigate = (cb: (target: string) => void): Promise<UnlistenFn> =>
  listen<string>('navigate', (e) => cb(e.payload));

export const onReminderShow = (cb: (payload: ReminderPayload) => void): Promise<UnlistenFn> =>
  listen<ReminderPayload>('reminder:show', (e) => cb(e.payload));

export const onReminderHide = (cb: () => void): Promise<UnlistenFn> =>
  listen<void>('reminder:hide', () => cb());
