// Tauri IPC mock for the browser preview.
//
// Implements just enough of the Tauri 2 IPC surface (commands, events, window
// and plugin calls) to boot the real, unmodified SvelteKit build. The timer is
// simulated and runs accelerated so the end-of-pomodoro reminder flow is
// observable in seconds instead of minutes.
//
// Modes:
//   host   – the preview launcher loads this with `?host` and owns the single
//            shared backend (settings, timer, reminder) for every frame.
//   client – frames embed the real app and proxy every IPC call to the host, so
//            the main window and the floating ball share one timer, exactly
//            like the two windows of the desktop app.
//   local  – no host present (page opened directly): run the backend in place.
//
// Speed: `?speed=60` (default 60) means one real second is 60 timer seconds, so
// a 25 minute pomodoro finishes in 25 seconds.

(() => {
  const params = new URLSearchParams(location.search);
  const SPEED = Math.max(1, Number(params.get('speed') ?? 60));
  const isHost = new URL(document.currentScript?.src ?? '', location.href).searchParams.has('host');

  // -------------------------------------------------------------------------
  // Backend — owns settings, timer and reminder state.
  // -------------------------------------------------------------------------

  function createBackend(emit) {
    const DEFAULTS = {
      time_work_secs: 1500,
      time_short_break_secs: 300,
      time_long_break_secs: 900,
      long_break_interval: 4,
      short_breaks_enabled: true,
      long_breaks_enabled: true,
      auto_start_work: true,
      auto_start_break: true,
      tray_icon_enabled: false,
      min_to_tray: false,
      min_to_tray_on_close: false,
      notifications_enabled: false,
      always_on_top: false,
      break_always_on_top: false,
      volume: 1.0,
      tick_sounds_during_work: false,
      tick_sounds_during_break: false,
      shortcut_toggle: 'Control+F1',
      shortcut_reset: 'Control+F2',
      shortcut_skip: 'Control+F3',
      shortcut_restart: 'Control+F4',
      websocket_enabled: false,
      websocket_port: 1314,
      theme_mode: 'dark',
      theme_light: 'Pomotroid Light',
      theme_dark: 'Pomotroid',
      dial_countdown: true,
      language: 'en',
      verbose_logging: false,
      check_for_updates: false,
      global_shortcuts_enabled: false,
      local_shortcut_toggle: ' ',
      local_shortcut_reset: 'ArrowLeft',
      local_shortcut_skip: 'ArrowRight',
      local_shortcut_volume_down: 'ArrowDown',
      local_shortcut_volume_up: 'ArrowUp',
      local_shortcut_mute: 'm',
      local_shortcut_fullscreen: 'F11',
      reminder_enabled: true,
      reminder_interval_mins: 10,
      reminder_fullscreen: true,
      reminder_initial_strong: true,
      reminder_auto_dismiss: false,
      reminder_auto_dismiss_secs: 15,
      reminder_require_manual_work: true,
      reminder_paused_start_new_work: true,
      floating_ball_enabled: true,
      floating_ball_opacity: 90,
      floating_ball_size: 120,
      floating_ball_always_on_top: true,
      floating_ball_show_mode: 'background',
    };

    const settings = { ...DEFAULTS };

    const BOOL_KEYS = new Set(
      Object.entries(DEFAULTS)
        .filter(([, v]) => typeof v === 'boolean')
        .map(([k]) => k)
    );
    const NUMBER_KEYS = new Set(
      Object.entries(DEFAULTS)
        .filter(([, v]) => typeof v === 'number')
        .map(([k]) => k)
    );

    function coerce(key, raw) {
      if (BOOL_KEYS.has(key)) return raw === 'true';
      if (NUMBER_KEYS.has(key)) {
        const n = Number(raw);
        return Number.isFinite(n) ? n : DEFAULTS[key];
      }
      return raw;
    }

    const roundDuration = (type) =>
      type === 'work'
        ? settings.time_work_secs
        : type === 'short-break'
          ? settings.time_short_break_secs
          : settings.time_long_break_secs;

    const timer = {
      round_type: 'work',
      previous_round_type: '',
      elapsed_secs: 0,
      total_secs: settings.time_work_secs,
      is_running: false,
      is_paused: false,
      work_round_number: 1,
      work_rounds_total: settings.long_break_interval,
      session_work_count: 1,
    };

    const reminder = {
      active: false,
      visible: false,
      endedAt: 0,
      popupCount: 0,
      nextPopupAt: 0,
      strong: true,
      paused: false,
      idle: false,
    };

    /** Set when the user asks to start the next focus round right away. */
    let forceWork = false;
    let lastTask = '';
    let lastIssue = '';
    let activeTask = '';
    let activeIssue = '';
    let tempoConfig = { enabled: false, require_success: false, account_id: '', jira_url: '', jira_email: '', token: '', jira_token: '' };
    let pendingTask = null;
    const taskSnapshot = () => ({ required: pendingTask !== null, task: lastTask, issue: lastIssue,
      active_task: activeTask, active_issue: activeIssue });
    function requestTask(forced) {
      if (pendingTask === null) pendingTask = forced;
      emit('focus:task-required', taskSnapshot());
    }
    function cancelTask() {
      pendingTask = null;
      emit('focus:task-required', taskSnapshot());
    }

    const snapshot = () => ({
      round_type: timer.round_type,
      previous_round_type: timer.previous_round_type,
      elapsed_secs: Math.floor(timer.elapsed_secs),
      total_secs: Math.round(timer.total_secs),
      is_running: timer.is_running,
      is_paused: timer.is_paused,
      work_round_number: timer.work_round_number,
      work_rounds_total: timer.work_rounds_total,
      session_work_count: timer.session_work_count,
    });

    function buildReminderPayload(strong) {
      return {
        strong,
        idle: reminder.idle,
        fullscreen: settings.reminder_fullscreen,
        popup_count: reminder.popupCount,
        interval_secs: Math.max(1, settings.reminder_interval_mins) * 60,
        elapsed_secs: Math.floor((Date.now() - reminder.endedAt) / 1000),
        auto_dismiss_secs:
          strong || !settings.reminder_auto_dismiss
            ? null
            : Math.max(1, settings.reminder_auto_dismiss_secs),
      };
    }

    function showReminder(strong) {
      reminder.popupCount += 1;
      reminder.strong = strong;
      reminder.visible = true;
      emit('reminder:show', buildReminderPayload(strong));
    }

    function startReminder() {
      if (!settings.reminder_enabled) return;
      reminder.active = true;
      reminder.paused = false;
      reminder.idle = false;
      reminder.endedAt = Date.now();
      reminder.popupCount = 0;
      reminder.nextPopupAt =
        Date.now() + (Math.max(1, settings.reminder_interval_mins) * 60 * 1000) / SPEED;
      showReminder(settings.reminder_initial_strong);
    }

    function endReminder() {
      reminder.active = false;
      reminder.visible = false;
      reminder.paused = false;
      reminder.idle = false;
      reminder.popupCount = 0;
      emit('reminder:hide', null);
    }

    function startPauseReminder() {
      if (!settings.reminder_enabled || reminder.active) return;
      reminder.active = true;
      reminder.paused = true;
      reminder.idle = true;
      reminder.endedAt = Date.now();
      reminder.popupCount = 0;
      reminder.nextPopupAt =
        Date.now() + (Math.max(1, settings.reminder_interval_mins) * 60 * 1000) / SPEED;
    }

    function advanceRound() {
      const completed = timer.round_type;
      timer.previous_round_type = completed;
      timer.elapsed_secs = 0;

      if (completed === 'work') {
        const count = timer.session_work_count;
        const useLong =
          settings.long_breaks_enabled &&
          settings.long_break_interval > 0 &&
          count % settings.long_break_interval === 0;
        const useShort = settings.short_breaks_enabled && !useLong;
        timer.round_type = useLong ? 'long-break' : useShort ? 'short-break' : 'work';
        timer.total_secs = roundDuration(timer.round_type);
        startReminder();
      } else {
        timer.round_type = 'work';
        timer.session_work_count += 1;
        timer.work_round_number =
          ((timer.session_work_count - 1) % Math.max(1, settings.long_break_interval)) + 1;
        timer.total_secs = roundDuration('work');
      }

      const requireManualWork = settings.reminder_enabled && settings.reminder_require_manual_work;
      const forced = forceWork && timer.round_type === 'work';
      if (forced) forceWork = false;
      timer.is_running =
        forced ||
        (timer.round_type === 'work'
          ? false
          : settings.auto_start_break);
      timer.is_paused = false;

      emit('timer:round-change', snapshot());
      if (timer.round_type === 'work' && !forced && settings.auto_start_work && !requireManualWork) {
        requestTask(false);
      }
    }

    function tickTimer(dtSecs) {
      if (!timer.is_running) return;
      timer.elapsed_secs += dtSecs;
      if (timer.elapsed_secs >= timer.total_secs) {
        timer.elapsed_secs = timer.total_secs;
        advanceRound();
        return;
      }
      emit('timer:tick', {
        elapsed_secs: Math.floor(timer.elapsed_secs),
        total_secs: Math.round(timer.total_secs),
      });
    }

    const windowSize = { width: 380, height: 520 };
    const windowPosition = { x: 220, y: 160 };

    function windowCommand(cmd, args) {
      switch (cmd) {
        case 'inner_size':
        case 'outer_size':
          return { width: windowSize.width, height: windowSize.height };
        case 'inner_position':
        case 'outer_position':
          return { x: windowPosition.x, y: windowPosition.y };
        case 'set_position':
          windowPosition.x = args?.position?.x ?? windowPosition.x;
          windowPosition.y = args?.position?.y ?? windowPosition.y;
          return null;
        case 'set_size':
          windowSize.width = args?.size?.width ?? windowSize.width;
          windowSize.height = args?.size?.height ?? windowSize.height;
          return null;
        case 'scale_factor':
          return 1;
        case 'title':
          return document.title;
        case 'theme':
          return 'dark';
        case 'primary_monitor':
        case 'current_monitor':
          return {
            name: 'preview',
            scale_factor: 1,
            size: { width: 1920, height: 1080 },
            position: { x: 0, y: 0 },
            work_area: { position: { x: 0, y: 0 }, size: { width: 1920, height: 1040 } },
          };
        case 'available_monitors':
          return [];
        case 'get_all_windows':
          return ['main', 'floating', 'settings', 'stats'];
        default:
          return false;
      }
    }

    async function invoke(cmd, args) {
      const a = args ?? {};
      switch (cmd) {
        case 'settings_get':
          return { ...settings };

        case 'settings_set':
          if (a.key in DEFAULTS) {
            settings[a.key] = coerce(a.key, a.value);
            if (a.key === 'long_break_interval') {
              timer.work_rounds_total = settings.long_break_interval;
            }
            emit('settings:changed', { ...settings });
          }
          return { ...settings };

        case 'settings_reset_defaults':
          Object.assign(settings, DEFAULTS);
          emit('settings:changed', { ...settings });
          return { ...settings };

        case 'shortcuts_reload':
          return null;

        case 'themes_list': {
          const res = await fetch('/preview/themes.json');
          return res.json();
        }

        case 'timer_get_state':
          return snapshot();

        case 'focus_task_get':
          return taskSnapshot();
        case 'focus_task_cancel':
          cancelTask();
          return null;
        case 'focus_task_confirm': {
          const task = args.task.trim();
          const issue = args.issue.trim().toUpperCase();
          if (!task) throw new Error('Top1 task is required');
          if (!/^(?:[A-Z][A-Z0-9_]*-\d+|[1-9]\d*)$/.test(issue)) throw new Error('Jira issue is required');
          if (pendingTask === null) throw new Error('No focus start is pending');
          lastTask = task;
          lastIssue = issue;
          // Preview never contacts Jira/Tempo or persists credentials.
          const enabled = tempoConfig.enabled || tempoConfig.require_success;
          const warning = enabled && (!tempoConfig.token || !tempoConfig.jira_email || !tempoConfig.jira_token || !tempoConfig.jira_url)
            ? 'Preview: configure Tempo Token and Jira credentials for automatic account lookup' : null;
          if (warning && tempoConfig.require_success) throw new Error(warning);
          const forced = pendingTask;
          activeTask = task;
          activeIssue = issue;
          cancelTask();
          endReminder();
          if (forced && timer.round_type !== 'work') {
            forceWork = true;
            timer.elapsed_secs = timer.total_secs;
            advanceRound();
          } else {
            if (forced && timer.round_type === 'work') timer.elapsed_secs = 0;
            timer.is_running = true;
            timer.is_paused = false;
            emit('timer:resumed', { elapsed_secs: Math.floor(timer.elapsed_secs) });
          }
          return { warning, worklog_id: enabled && !warning ? 1 : null };
        }

        case 'tempo_get_config':
          return { enabled: tempoConfig.enabled, require_success: tempoConfig.require_success,
            account_id: tempoConfig.account_id, jira_url: tempoConfig.jira_url, jira_email: tempoConfig.jira_email,
            has_token: !!tempoConfig.token, has_jira_token: !!tempoConfig.jira_token, pending_submission: false };
        case 'tempo_set_config':
          tempoConfig = { ...args.config, token: args.config.token || tempoConfig.token,
            jira_token: args.config.jira_token || tempoConfig.jira_token };
          return null;
        case 'tempo_clear_submission':
          return null;
        case 'jira_search_my_issues':
          if (!tempoConfig.jira_url || !tempoConfig.jira_email || !tempoConfig.jira_token) {
            throw new Error('Preview: configure Jira URL, email and Jira API Token; manual entry is still available');
          }
          return args.nextPageToken
            ? { issues: [
                { key: 'ABC-123', summary: '修复番茄钟提醒与任务记录', status: 'In Progress' },
                { key: 'APP-82', summary: '优化安卓专注任务选择界面', status: 'To Do' },
              ], next_page_token: null }
            : { issues: [
                { key: 'ABC-123', summary: '修复番茄钟提醒与任务记录', status: 'In Progress' },
                { key: 'APP-81', summary: '完善 Jira 工时对接的错误提示与记录核对流程', status: 'To Do' },
              ], next_page_token: 'preview-page2' };

        case 'timer_toggle':
          if (timer.is_running) {
            timer.is_running = false;
            timer.is_paused = true;
            startPauseReminder();
            emit('timer:paused', { elapsed_secs: Math.floor(timer.elapsed_secs) });
          } else {
            if (timer.round_type === 'work' && !timer.is_paused) {
              requestTask(false);
              return null;
            }
            // Starting a focus round ends the reminder window; resuming a break does not.
            if (timer.round_type === 'work' || reminder.paused) endReminder();
            timer.is_running = true;
            timer.is_paused = false;
            emit('timer:resumed', { elapsed_secs: Math.floor(timer.elapsed_secs) });
          }
          return null;

        case 'timer_reset':
          cancelTask();
          timer.elapsed_secs = 0;
          timer.is_running = false;
          timer.is_paused = false;
          forceWork = false;
          endReminder();
          emit('timer:reset', snapshot());
          return null;

        case 'timer_restart_round':
          cancelTask();
          timer.elapsed_secs = 0;
          emit('timer:reset', snapshot());
          return null;

        case 'timer_skip':
          cancelTask();
          timer.elapsed_secs = timer.total_secs;
          advanceRound();
          return null;

        case 'notification_show':
        case 'window_set_visibility':
          return null;

        case 'reminder_get_state':
          return {
            active: reminder.active,
            payload:
              reminder.active && reminder.visible ? buildReminderPayload(reminder.strong) : null,
          };

        case 'reminder_dismiss':
          // 「稍后」只收起遮罩，提醒窗口期继续，下一次定时仍会弹出。
          reminder.visible = false;
          emit('reminder:hide', null);
          return null;

        case 'reminder_start_next_work': {
          if (timer.is_paused && !settings.reminder_paused_start_new_work) {
            cancelTask();
            reminder.visible = false;
            emit('reminder:hide', null);
            return invoke('timer_toggle');
          }
          requestTask(true);
          return null;
        }

        case 'floating_ball_focus_main':
          return null;

        case 'audio_get_custom_info':
          return { work_alert: null, short_break_alert: null, long_break_alert: null };
        case 'audio_set_custom':
          return '';
        case 'audio_clear_custom':
          return null;

        case 'open_log_dir':
          return null;
        case 'get_log_dir':
          return 'C:\\preview\\logs';
        case 'app_version':
          return '1.7.1-preview';
        case 'sessions_clear':
          return null;

        case 'stats_get_detailed':
          return {
            today: {
              rounds: 0,
              focus_mins: 0,
              completion_rate: null,
              by_hour: new Array(24).fill(0),
            },
            week: [],
            streak: { current: 0, longest: 0 },
          };
        case 'stats_get_heatmap':
          return { entries: [], total_rounds: 0, total_hours: 0, longest_streak: 0 };

        case 'accessibility_trusted':
        case 'tray_supported':
          return true;

        case 'check_update':
          return null;
        case 'install_update':
          return null;

        case 'plugin:log|log':
          return null;

        case 'plugin:opener|open_url':
          window.open(a.url, '_blank', 'noopener');
          return null;
        case 'plugin:opener|open_path':
        case 'plugin:opener|reveal_item_in_dir':
          return null;

        case 'plugin:notification|is_permission_granted':
          return true;
        case 'plugin:notification|request_permission':
          return 'granted';
        case 'plugin:notification|notify':
          return null;

        case 'plugin:dialog|open':
        case 'plugin:dialog|save':
        case 'plugin:dialog|message':
          return null;

        case 'plugin:webview|get_all_webviews':
          return [
            { label: 'floating', windowLabel: 'floating' },
            { label: 'settings', windowLabel: 'settings' },
            { label: 'stats', windowLabel: 'stats' },
          ];
        case 'plugin:webview|create_webview':
          window.open(`/preview${a.options?.url ?? '/'}`, '_blank', 'noopener');
          return null;

        default:
          break;
      }

      if (cmd.startsWith('plugin:window|')) {
        return windowCommand(cmd.slice('plugin:window|'.length), a);
      }
      if (cmd.startsWith('plugin:webview|')) return null;

      console.warn('[preview] unhandled IPC command', cmd, a);
      return null;
    }

    setInterval(() => {
      tickTimer(0.1 * SPEED);
      if (reminder.active && Date.now() >= reminder.nextPopupAt) {
        reminder.nextPopupAt =
          Date.now() + (Math.max(1, settings.reminder_interval_mins) * 60 * 1000) / SPEED;
        showReminder(true);
      }
    }, 100);

    return { invoke, state: { settings, timer, reminder, SPEED } };
  }

  // -------------------------------------------------------------------------
  // Host mode — one backend shared by every frame.
  // -------------------------------------------------------------------------

  if (isHost) {
    /** frame window -> Set of event names it listens to */
    const subscribers = new Map();

    function broadcast(event, payload) {
      for (const [frame, events] of subscribers) {
        if (events.has(event)) {
          frame.postMessage({ __pomotroid: 'event', event, payload }, '*');
        }
      }
    }

    const backend = createBackend(broadcast);
    let nextEventId = 1;

    function hostInvoke(cmd, args) {
      if (cmd === 'plugin:event|listen') {
        return nextEventId++;
      }
      return backend.invoke(cmd, args);
    }

    window.__POMOTROID_HOST__ = {
      subscribe(frame, event) {
        if (!subscribers.has(frame)) subscribers.set(frame, new Set());
        subscribers.get(frame).add(event);
      },
      unsubscribe(frame, event) {
        subscribers.get(frame)?.delete(event);
      },
    };

    window.addEventListener('message', async (e) => {
      const data = e.data;
      if (!data || data.__pomotroid !== 'call') return;
      const frame = e.source;
      if (!frame) return;

      try {
        switch (data.kind) {
          case 'invoke': {
            const isListen = data.cmd === 'plugin:event|listen';
            const isUnlisten = data.cmd === 'plugin:event|unlisten';
            const value = await hostInvoke(data.cmd, data.args);
            if (isListen) window.__POMOTROID_HOST__.subscribe(frame, data.args.event);
            if (isUnlisten) window.__POMOTROID_HOST__.unsubscribe(frame, data.args.event);
            frame.postMessage({ __pomotroid: 'result', id: data.id, ok: true, value }, '*');
            break;
          }
          case 'settings_snapshot':
            frame.postMessage(
              {
                __pomotroid: 'result',
                id: data.id,
                ok: true,
                value: { settings: backend.state.settings },
              },
              '*'
            );
            break;
          default:
            frame.postMessage(
              { __pomotroid: 'result', id: data.id, ok: false, error: 'unknown call' },
              '*'
            );
        }
      } catch (error) {
        frame.postMessage(
          { __pomotroid: 'result', id: data.id, ok: false, error: String(error) },
          '*'
        );
      }
    });

    window.__POMOTROID_PREVIEW__ = backend.state;
    return;
  }

  // -------------------------------------------------------------------------
  // Client mode — proxy to the host frame so all windows share one timer.
  // -------------------------------------------------------------------------

  const host = window.parent && window.parent !== window ? window.parent.__POMOTROID_HOST__ : null;

  if (host) {
    const callbacks = new Map();
    const localListeners = new Map();
    let nextCallbackId = 1;
    let nextRequestId = 1;
    const pending = new Map();

    function callHost(kind, payload) {
      const id = nextRequestId++;
      return new Promise((resolve, reject) => {
        pending.set(id, { resolve, reject });
        window.parent.postMessage({ __pomotroid: 'call', kind, id, ...payload }, '*');
      });
    }

    window.addEventListener('message', (e) => {
      const data = e.data;
      if (!data) return;
      if (data.__pomotroid === 'event') {
        for (const id of localListeners.get(data.event) ?? []) {
          callbacks.get(id)?.({ event: data.event, id, payload: data.payload });
        }
        return;
      }
      if (data.__pomotroid !== 'result') return;
      const entry = pending.get(data.id);
      if (!entry) return;
      pending.delete(data.id);
      if (data.ok) entry.resolve(data.value);
      else entry.reject(new Error(data.error));
    });

    function transformCallback(callback) {
      const id = nextCallbackId++;
      callbacks.set(id, callback);
      return id;
    }

    async function invoke(cmd, args) {
      if (cmd === 'plugin:event|listen') {
        if (!localListeners.has(args.event)) localListeners.set(args.event, new Set());
        localListeners.get(args.event).add(args.handler);
        return callHost('invoke', { cmd, args });
      }
      if (cmd === 'plugin:event|unlisten') {
        localListeners.get(args.event)?.delete(args.eventId);
        return callHost('invoke', { cmd, args });
      }
      return callHost('invoke', { cmd, args });
    }

    window.__TAURI_INTERNALS__ = {
      invoke,
      transformCallback,
      unregisterCallback: (id) => callbacks.delete(id),
      runCallback: (id, data) => callbacks.get(id)?.(data),
      callbacks,
      convertFileSrc: (p) => p,
      metadata: {
        currentWindow: { label: 'main' },
        currentWebview: { windowLabel: 'main', label: 'main' },
      },
    };

    window.__TAURI_EVENT_PLUGIN_INTERNALS__ = {
      unregisterListener: (event, id) => {
        localListeners.get(event)?.delete(id);
        callbacks.delete(id);
      },
    };

    window.__POMOTROID_PREVIEW__ = host.state;
    return;
  }

  // -------------------------------------------------------------------------
  // Local mode — no host (page opened directly): run the backend in place.
  // -------------------------------------------------------------------------

  const callbacks = new Map();
  const listeners = new Map();
  let nextCallbackId = 1;
  let nextEventId = 1;

  function emitLocal(event, payload) {
    for (const id of listeners.get(event) ?? []) {
      callbacks.get(id)?.({ event, id, payload });
    }
  }

  const backend = createBackend(emitLocal);

  async function invoke(cmd, args) {
    if (cmd === 'plugin:event|listen') {
      if (!listeners.has(args.event)) listeners.set(args.event, new Set());
      listeners.get(args.event).add(args.handler);
      return nextEventId++;
    }
    if (cmd === 'plugin:event|unlisten') {
      listeners.get(args.event)?.delete(args.eventId);
      return null;
    }
    return backend.invoke(cmd, args);
  }

  window.__TAURI_INTERNALS__ = {
    invoke,
    transformCallback: (callback) => {
      const id = nextCallbackId++;
      callbacks.set(id, callback);
      return id;
    },
    unregisterCallback: (id) => callbacks.delete(id),
    runCallback: (id, data) => callbacks.get(id)?.(data),
    callbacks,
    convertFileSrc: (p) => p,
    metadata: {
      currentWindow: { label: 'main' },
      currentWebview: { windowLabel: 'main', label: 'main' },
    },
  };

  window.__TAURI_EVENT_PLUGIN_INTERNALS__ = {
    unregisterListener: (event, id) => {
      listeners.get(event)?.delete(id);
      callbacks.delete(id);
    },
  };

  window.__POMOTROID_PREVIEW__ = backend.state;
})();
