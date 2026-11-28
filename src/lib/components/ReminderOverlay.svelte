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
  } from '$lib/ipc';
  import type { ReminderPayload } from '$lib/types';
  import * as m from '$paraglide/messages.js';

  let payload = $state<ReminderPayload | null>(null);
  let shownAt = $state(Date.now());
  let now = $state(Date.now());
  let autoDismissTimer: ReturnType<typeof setTimeout> | null = null;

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
    hide();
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
      <h1 class="reminder-title">{m.reminder_title()}</h1>
      <p class="reminder-subtitle">{m.reminder_subtitle()}</p>

      <div class="reminder-stats">
        <div class="reminder-stat">
          <span class="reminder-stat-label">{m.reminder_stat_elapsed()}</span>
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
        <button class="reminder-primary" onclick={handleStart}>{m.reminder_start_next()}</button>
        <button class="reminder-secondary" onclick={handleDismiss}>
          {m.reminder_later({ mins: Math.round(payload.interval_secs / 60) })}
        </button>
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
