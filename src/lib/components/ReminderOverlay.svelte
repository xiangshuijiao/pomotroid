<script lang="ts">
  // 番茄结束强提醒遮罩。
  // 由 Rust 侧 reminder:show / reminder:hide 事件驱动；窗口的全屏/置顶由 Rust 负责，
  // 这里只负责在窗口内铺满一层强提醒 UI。
  import { onMount } from 'svelte';
  import { fade } from 'svelte/transition';
  import type { UnlistenFn } from '@tauri-apps/api/event';
  import {
    getReminderState,
    onReminderShow,
    onReminderHide,
    reminderDismiss,
    reminderStartNextWork,
    quietSnooze,
  } from '$lib/ipc';
  import type { ReminderPayload } from '$lib/types';
  import { timerState } from '$lib/stores/timer';
  import { settings } from '$lib/stores/settings';
  import * as m from '$paraglide/messages.js';

  /** 临时静默可选时长（小时），最长 24 小时。 */
  const SNOOZE_HOURS = [1, 3, 5, 12, 24];

  let payload = $state<ReminderPayload | null>(null);
  let shownAt = $state(Date.now());
  let now = $state(Date.now());
  let autoDismissTimer: ReturnType<typeof setTimeout> | null = null;
  let snoozeHours = $state(0);
  /** 自定义静默时长（1-24 小时），与快捷按钮互补。 */
  let customHours = $state(6);
  let snoozing = $state(false);
  let snoozeMessage = $state('');

  async function handleSnooze(hours: number) {
    if (snoozing) return;
    snoozing = true;
    snoozeHours = hours;
    try {
      // 注意：后端参数单位是**分钟**，上限 1440。
      await quietSnooze(Math.round(hours * 60));
      snoozeMessage = `已静默 ${hours} 小时，期间不再弹提醒`;
      // 静默后收起遮罩，并让 Rust 收起所有界面只留悬浮球。
      // 必须走 reminderDismiss()：它才会触发后端的 hide_all_gui()，
      // 只调本地 hide() 的话主界面/设置页/统计页仍堆在屏幕上。
      setTimeout(() => {
        hide();
        snoozeMessage = '';
        snoozeHours = 0;
        void reminderDismiss();
      }, 900);
    } catch (e) {
      snoozeMessage = `设置失败：${e}`;
    } finally {
      snoozing = false;
    }
  }

  function clearAutoDismiss() {
    if (autoDismissTimer !== null) {
      clearTimeout(autoDismissTimer);
      autoDismissTimer = null;
    }
  }

  function show(p: ReminderPayload) {
    payload = p;
    shownAt = Date.now();
    now = shownAt;
    clearAutoDismiss();
    // 只有轻提醒才自动收起；重提醒必须手动关
    if (p.auto_dismiss_secs != null) {
      autoDismissTimer = setTimeout(() => {
        autoDismissTimer = null;
        payload = null;
        // 必须通知后端：否则窗口仍停在全屏/置顶，遮罩没了但界面还霸屏。
        // 与手动点「稍后」走同一条路径（还原窗口 + 收起所有界面）。
        void reminderDismiss();
      }, p.auto_dismiss_secs * 1000);
    }
  }

  function hide() {
    clearAutoDismiss();
    payload = null;
  }

  function formatDuration(totalSecs: number): string {
    const secs = Math.max(0, Math.floor(totalSecs));
    const h = Math.floor(secs / 3600);
    const mins = Math.floor((secs % 3600) / 60);
    const s = secs % 60;
    if (h > 0) return `${h}h ${mins}m`;
    return `${mins}m ${String(s).padStart(2, '0')}s`;
  }

  let elapsedSecs = $derived(
    payload ? payload.elapsed_secs + Math.floor((now - shownAt) / 1000) : 0
  );
  let elapsedText = $derived(formatDuration(elapsedSecs));
  let nextPopupText = $derived(
    payload ? formatDuration(Math.max(0, payload.interval_secs - elapsedSecs)) : ''
  );

  onMount(() => {
    const cleanups: UnlistenFn[] = [];
    const ticker = setInterval(() => {
      now = Date.now();
    }, 1000);

    (async () => {
      // 刷新后恢复：仍在提醒窗口期则重新显示
      try {
        const snap = await getReminderState();
        if (snap.active && snap.payload) show(snap.payload);
      } catch {
        /* 忽略：非 Tauri 环境 */
      }
      cleanups.push(await onReminderShow(show), await onReminderHide(hide));
    })();

    return () => {
      clearInterval(ticker);
      clearAutoDismiss();
      for (const fn of cleanups) fn();
    };
  });

  async function handleStart() {
    await reminderStartNextWork();
  }

  async function handleDismiss() {
    hide();
    await reminderDismiss();
  }
</script>

{#if payload}
  <div class="reminder-overlay" role="alertdialog" aria-modal="true" transition:fade={{ duration: 180 }}>
    <div class="reminder-card">
      <div class="reminder-emoji">🍅</div>
      <h1 class="reminder-title">
        {$timerState.is_paused ? m.reminder_paused_title() : payload.idle ? m.reminder_title_idle() : m.reminder_title()}
      </h1>
      <p class="reminder-subtitle">
        {$timerState.is_paused ? m.reminder_paused_hint() : payload.idle ? m.reminder_subtitle_idle() : m.reminder_subtitle()}
      </p>

      <div class="reminder-stats">
        <div class="reminder-stat">
          <span class="reminder-stat-label">
            {payload.idle ? m.reminder_stat_idle() : m.reminder_stat_elapsed()}
          </span>
          <span class="reminder-stat-value">{elapsedText}</span>
        </div>
        <div class="reminder-stat">
          <span class="reminder-stat-label">{m.reminder_stat_count()}</span>
          <span class="reminder-stat-value">#{payload.popup_count}</span>
        </div>
        <div class="reminder-stat">
          <span class="reminder-stat-label">{m.reminder_stat_next()}</span>
          <span class="reminder-stat-value">{nextPopupText}</span>
        </div>
      </div>

      <div class="reminder-actions">
        <button class="reminder-primary" onclick={handleStart}>
          {$timerState.is_paused && !$settings.reminder_paused_start_new_work
            ? m.reminder_resume_current()
            : m.reminder_start_next()}
        </button>
        <button class="reminder-secondary" onclick={handleDismiss}>
          {m.reminder_later({ mins: Math.round(payload.interval_secs / 60) })}
        </button>
      </div>

      <!-- 临时静默：直接在提醒界面里配置，不必再进设置 -->
      <div class="reminder-snooze">
        <span class="reminder-snooze-label">临时静默提醒</span>
        <div class="reminder-snooze-options">
          {#each SNOOZE_HOURS as h}
            <button
              class="reminder-snooze-btn"
              class:active={snoozeHours === h}
              onclick={() => handleSnooze(h)}
              disabled={snoozing}
            >
              {h}h
            </button>
          {/each}
        </div>

        <!-- 自定义 1-24 小时，和手机端完全一致 -->
        <div class="reminder-snooze-custom">
          <input
            class="reminder-snooze-range"
            type="range"
            min="1"
            max="24"
            step="1"
            bind:value={customHours}
            aria-label="自定义静默小时数"
            disabled={snoozing}
          />
          <span class="reminder-snooze-value">{customHours} 小时</span>
          <button
            class="reminder-snooze-apply"
            onclick={() => handleSnooze(customHours)}
            disabled={snoozing}
          >
            确定
          </button>
        </div>

        {#if snoozeMessage}
          <p class="reminder-snooze-note">{snoozeMessage}</p>
        {/if}
      </div>

      <p class="reminder-hint">{m.reminder_hint()}</p>
    </div>
  </div>
{/if}

<style>
  .reminder-overlay {
    position: fixed;
    inset: 0;
    z-index: 9000;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 24px;
    background: radial-gradient(
      circle at 50% 30%,
      color-mix(in oklch, var(--color-focus-round) 22%, transparent),
      rgba(0, 0, 0, 0.72)
    );
    backdrop-filter: blur(6px);
  }

  .reminder-card {
    width: min(720px, 92vw);
    padding: 48px 40px 36px;
    border-radius: 24px;
    text-align: center;
    background: var(--color-background);
    color: var(--color-foreground);
    box-shadow: 0 24px 80px rgba(0, 0, 0, 0.35);
  }

  .reminder-emoji {
    font-size: 64px;
    line-height: 1;
    animation: reminder-bounce 1.6s ease-in-out infinite;
  }

  .reminder-title {
    margin: 16px 0 8px;
    font-size: 2.2rem;
    font-weight: 800;
    letter-spacing: 0.06em;
    color: var(--color-focus-round);
  }

  .reminder-subtitle {
    margin: 0 0 28px;
    font-size: 1rem;
    opacity: 0.75;
  }

  .reminder-stats {
    display: flex;
    justify-content: center;
    gap: 16px;
    margin-bottom: 32px;
    flex-wrap: wrap;
  }

  .reminder-stat {
    min-width: 150px;
    padding: 12px 18px;
    border-radius: 14px;
    background: color-mix(in oklch, var(--color-focus-round) 12%, transparent);
    display: flex;
    flex-direction: column;
    gap: 4px;
  }

  .reminder-stat-label {
    font-size: 0.72rem;
    opacity: 0.6;
  }

  .reminder-stat-value {
    font-size: 1.25rem;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
  }

  .reminder-actions {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 12px;
  }

  .reminder-primary {
    min-width: 260px;
    height: 52px;
    border: none;
    border-radius: 26px;
    font-size: 1.05rem;
    font-weight: 700;
    letter-spacing: 0.04em;
    cursor: pointer;
    color: var(--color-background);
    background: var(--color-focus-round);
    transition: filter 0.15s;
  }

  .reminder-primary:hover {
    filter: brightness(1.1);
  }

  .reminder-secondary {
    padding: 10px 20px;
    border: 1px solid var(--color-separator);
    border-radius: 22px;
    background: none;
    color: var(--color-foreground);
    font-size: 0.85rem;
    cursor: pointer;
    transition: background 0.15s;
  }

  .reminder-secondary:hover {
    background: var(--color-hover);
  }

  .reminder-hint {
    margin: 24px 0 0;
    font-size: 0.75rem;
    opacity: 0.55;
  }

  /* ── 临时静默 ─────────────────────────────────────────── */
  .reminder-snooze {
    margin-top: 26px;
    padding-top: 20px;
    border-top: 1px solid var(--color-separator);
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 10px;
  }

  .reminder-snooze-label {
    font-size: 0.72rem;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    opacity: 0.5;
  }

  .reminder-snooze-options {
    display: flex;
    gap: 8px;
    flex-wrap: wrap;
    justify-content: center;
  }

  .reminder-snooze-btn {
    min-width: 56px;
    padding: 8px 14px;
    border: 1px solid var(--color-separator);
    border-radius: 18px;
    background: none;
    color: var(--color-foreground);
    font-size: 0.82rem;
    font-weight: 600;
    cursor: pointer;
    transition:
      background 0.15s,
      border-color 0.15s,
      color 0.15s;
  }

  .reminder-snooze-btn:hover:not(:disabled) {
    background: color-mix(in oklch, var(--color-focus-round) 14%, transparent);
    border-color: var(--color-focus-round);
  }

  .reminder-snooze-btn.active {
    background: var(--color-focus-round);
    border-color: var(--color-focus-round);
    color: var(--color-background);
  }

  .reminder-snooze-btn:disabled {
    opacity: 0.5;
    cursor: default;
  }

  /* 自定义 1-24 小时静默 */
  .reminder-snooze-custom {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 10px;
    width: 100%;
    max-width: 420px;
    margin-top: 4px;
  }

  .reminder-snooze-range {
    flex: 1;
    accent-color: var(--color-focus-round);
    cursor: pointer;
  }

  .reminder-snooze-value {
    min-width: 56px;
    font-size: 0.8rem;
    font-weight: 700;
    color: var(--color-focus-round);
    font-variant-numeric: tabular-nums;
    text-align: right;
  }

  .reminder-snooze-apply {
    padding: 7px 16px;
    border: none;
    border-radius: 16px;
    background: var(--color-focus-round);
    color: var(--color-background);
    font-size: 0.8rem;
    font-weight: 700;
    cursor: pointer;
    transition: opacity 0.15s;
  }

  .reminder-snooze-apply:disabled {
    opacity: 0.5;
    cursor: default;
  }

  .reminder-snooze-note {
    margin: 0;
    font-size: 0.75rem;
    color: var(--color-focus-round);
  }

  @keyframes reminder-bounce {
    0%,
    100% {
      transform: translateY(0);
    }
    50% {
      transform: translateY(-8px);
    }
  }
</style>
