<script lang="ts">
  // 悬浮球：主窗口在后台时展示环形进度 + 剩余时间，并提供快捷交互。
  // 窗口本身由 Rust 创建（无边框、透明、置顶），这里只负责绘制与交互。
  import { onMount } from 'svelte';
  import { tweened } from 'svelte/motion';
  import { cubicOut } from 'svelte/easing';
  import type { UnlistenFn } from '@tauri-apps/api/event';
  import { getCurrentWebviewWindow } from '@tauri-apps/api/webviewWindow';
  import { PhysicalPosition } from '@tauri-apps/api/dpi';
  import {
    getSettings,
    getThemes,
    getTimerState,
    onSettingsChanged,
    onTimerTick,
    onTimerPaused,
    onTimerResumed,
    onRoundChange,
    onTimerReset,
    timerToggle,
    timerSkip,
    timerReset,
    setSetting,
    floatingBallFocusMain,
    floatingBallContextMenu,
    onFloatingMenu,
  } from '$lib/ipc';
  import { openSettingsWindow } from '$lib/utils/windows';
  import { settings } from '$lib/stores/settings';
  import { timerState } from '$lib/stores/timer';
  import { applyTheme } from '$lib/stores/theme';
  import { resolveThemeName } from '$lib/utils/theme';
  import { setLocale } from '$lib/locale.svelte.js';
  import * as m from '$paraglide/messages.js';

  const RADIUS = 46;
  const CIRCUMFERENCE = 2 * Math.PI * RADIUS;

  let snap = $derived($timerState);
  let remaining = $derived(Math.max(0, snap.total_secs - snap.elapsed_secs));
  let display = $derived(
    `${String(Math.floor(remaining / 60)).padStart(2, '0')}:${String(remaining % 60).padStart(2, '0')}`
  );

  let progress = $derived(snap.total_secs > 0 ? snap.elapsed_secs / snap.total_secs : 0);
  let dashOffset = tweened(CIRCUMFERENCE, { duration: 700, easing: cubicOut });
  $effect(() => {
    dashOffset.set(CIRCUMFERENCE * (1 - progress));
  });

  // 悬浮球只用颜色表达状态，不显示文字：
  //   专注进行中 → 专注色（实心高饱和）
  //   休息进行中 → 休息色
  //   未开始/已暂停 → 灰色（低饱和），一眼区分「没在跑」
  let isIdle = $derived(!snap.is_running && !snap.is_paused);
  let roundColor = $derived(
    isIdle
      ? 'var(--color-foreground)'
      : snap.round_type === 'work'
        ? 'var(--color-focus-round)'
        : snap.round_type === 'short-break'
          ? 'var(--color-short-round)'
          : 'var(--color-long-round)'
  );
  // 空闲态整体降低不透明度，进一步强化「没在计时」的视觉信号
  let idleDim = $derived(isIdle ? 0.45 : 1);

  let opacity = $derived(Math.min(1, Math.max(0.2, $settings.floating_ball_opacity / 100)));

  async function handlePrimary() {
    await timerToggle();
  }

  async function handleSkip() {
    await timerSkip();
  }

  async function handleOpen() {
    await floatingBallFocusMain();
  }

  async function handleSettings() {
    await openSettingsWindow();
  }

  async function handleReset() {
    await timerReset();
  }

  async function handleHide() {
    await setSetting('floating_ball_enabled', 'false');
  }

  async function handleToggleAot() {
    await setSetting(
      'floating_ball_always_on_top',
      $settings.floating_ball_always_on_top ? 'false' : 'true'
    );
  }

  // --- 右键菜单（原生菜单，可超出小窗口边界） ---
  async function openMenu(e: MouseEvent) {
    e.preventDefault();
    try {
      await floatingBallContextMenu({
        start: m.floating_ball_menu_start(),
        pause: m.floating_ball_menu_pause(),
        reset: m.floating_ball_menu_reset(),
        skip: m.floating_ball_menu_skip(),
        open: m.floating_ball_menu_open(),
        settings: m.floating_ball_menu_settings(),
        toggleAot: m.floating_ball_menu_toggle_aot(),
        hide: m.floating_ball_menu_hide(),
        isRunning: snap.is_running,
        alwaysOnTop: $settings.floating_ball_always_on_top,
      });
    } catch (err) {
      console.error('[floating] context menu failed', err);
    }
  }

  onMount(() => {
    const cleanups: UnlistenFn[] = [];
    // 非 Tauri 环境（浏览器预览）下 getCurrentWebviewWindow 会抛错，降级为不可拖拽
    let win: ReturnType<typeof getCurrentWebviewWindow> | null = null;
    try {
      win = getCurrentWebviewWindow();
    } catch {
      win = null;
    }

    (async () => {
      try {
        const s = await getSettings();
        settings.set(s);
        setLocale(s.language);
        const themes = await getThemes();
        const dark = window.matchMedia('(prefers-color-scheme: dark)').matches;
        const t = themes.find((th) => th.name === resolveThemeName(s, dark)) ?? themes[0];
        if (t) applyTheme(t);
        timerState.set(await getTimerState());
      } catch {
        /* 非 Tauri 环境忽略 */
      }

      cleanups.push(
        await onTimerTick(({ elapsed_secs, total_secs }) => {
          timerState.update((s) => ({
            ...s,
            elapsed_secs,
            total_secs,
            is_running: true,
            is_paused: false,
          }));
        }),
        await onTimerPaused(({ elapsed_secs }) => {
          timerState.update((s) => ({ ...s, elapsed_secs, is_running: false, is_paused: true }));
        }),
        await onTimerResumed(({ elapsed_secs }) => {
          timerState.update((s) => ({ ...s, elapsed_secs, is_running: true, is_paused: false }));
        }),
        await onRoundChange((snap) => timerState.set(snap)),
        await onTimerReset((snap) => timerState.set(snap)),
        await onSettingsChanged((updated) => settings.set(updated))
      );
    })();

    // 拖拽移动窗口（按住球体拖动）
    let dragging = false;
    let dragReady = false;
    let startX = 0;
    let startY = 0;
    let winStartX = 0;
    let winStartY = 0;
    let scale = 1;
    let moved = false;

    async function onPointerDown(e: PointerEvent) {
      if (e.button !== 0) return;
      dragging = true;
      dragReady = false;
      moved = false;
      startX = e.screenX;
      startY = e.screenY;
      if (!win) return;
      // 记录拖拽起点时的窗口位置与 DPI 缩放，后续用累积偏移计算，
      // 避免每次 pointermove 都异步查询位置导致延迟与漂移。
      try {
        const [pos, sf] = await Promise.all([win.outerPosition(), win.scaleFactor()]);
        winStartX = pos.x;
        winStartY = pos.y;
        scale = sf || 1;
      } catch {
        scale = window.devicePixelRatio || 1;
      }
      // 只有拿到基准位置后才允许移动，否则会用 0 作为起点导致窗口瞬移。
      dragReady = true;
    }

    // 用 rAF 合并高频 pointermove，避免 setPosition 的 IPC 往返堆积造成拖影
    let pendingX = 0;
    let pendingY = 0;
    let rafId = 0;

    function flushMove() {
      rafId = 0;
      if (!win) return;
      win.setPosition(new PhysicalPosition(pendingX, pendingY)).catch(() => {});
    }

    function onPointerMove(e: PointerEvent) {
      if (!dragging || !dragReady || !win) return;
      const dx = e.screenX - startX;
      const dy = e.screenY - startY;
      if (!moved && Math.abs(dx) < 4 && Math.abs(dy) < 4) return;
      moved = true;
      // screenX/Y 是 CSS 逻辑像素，窗口位置是物理像素，需按 DPI 缩放换算，
      // 否则在高分屏上拖动会明显滞后于鼠标。
      pendingX = Math.round(winStartX + dx * scale);
      pendingY = Math.round(winStartY + dy * scale);
      if (!rafId) rafId = requestAnimationFrame(flushMove);
    }

    function onPointerUp() {
      dragging = false;
      dragReady = false;
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
        flushMove();
      }
    }

    const root = document.querySelector('.ball-root') as HTMLElement | null;
    root?.addEventListener('pointerdown', onPointerDown);
    window.addEventListener('pointermove', onPointerMove);
    window.addEventListener('pointerup', onPointerUp);

    // 原生右键菜单的点击结果
    onFloatingMenu((action) => {
      if (action === 'toggle') void handlePrimary();
      else if (action === 'reset') void handleReset();
      else if (action === 'skip') void handleSkip();
      else if (action === 'open') void handleOpen();
      else if (action === 'settings') void handleSettings();
      else if (action === 'toggle-aot') void handleToggleAot();
      else if (action === 'hide') void handleHide();
    }).then((fn) => cleanups.push(fn));

    return () => {
      for (const fn of cleanups) fn();
      root?.removeEventListener('pointerdown', onPointerDown);
      window.removeEventListener('pointermove', onPointerMove);
      window.removeEventListener('pointerup', onPointerUp);
    };
  });
</script>

<div
  class="ball-root"
  style="--ball-opacity: {opacity}; --round-color: {roundColor}; --idle-dim: {idleDim}"
  role="group"
  aria-label={m.floating_ball_label()}
  ondblclick={handleOpen}
  oncontextmenu={openMenu}
>
  <div class="glow"></div>

  <svg class="ring" viewBox="0 0 120 120" aria-hidden="true">
    <circle class="track" cx="60" cy="60" r={RADIUS} />
    <circle
      class="progress"
      cx="60"
      cy="60"
      r={RADIUS}
      stroke-dasharray={CIRCUMFERENCE}
      stroke-dashoffset={$dashOffset}
    />
  </svg>

  <div class="core">
    <span class="time">{display}</span>
  </div>

  <div class="actions">
    <button
      class="act act-primary"
      onclick={handlePrimary}
      title={snap.is_running ? m.floating_ball_pause() : m.floating_ball_start()}
    >
      {#if snap.is_running}
        <svg viewBox="0 0 16 16" width="12" height="12"
          ><rect x="3" y="2" width="4" height="12" rx="1" fill="currentColor" /><rect
            x="9"
            y="2"
            width="4"
            height="12"
            rx="1"
            fill="currentColor"
          /></svg
        >
      {:else}
        <svg viewBox="0 0 16 16" width="12" height="12"
          ><polygon points="4,2 14,8 4,14" fill="currentColor" /></svg
        >
      {/if}
    </button>
    <button class="act" onclick={handleSkip} title={m.floating_ball_skip()}>
      <svg viewBox="0 0 16 16" width="12" height="12"
        ><polygon points="2,2 10,8 2,14" fill="currentColor" /><rect
          x="11"
          y="2"
          width="3"
          height="12"
          rx="1"
          fill="currentColor"
        /></svg
      >
    </button>
    <button class="act" onclick={handleOpen} title={m.floating_ball_open()}>
      <svg viewBox="0 0 16 16" width="12" height="12"
        ><path d="M2 4h12v9H2z" fill="none" stroke="currentColor" stroke-width="1.6" /><path
          d="M2 4l6 5 6-5"
          fill="none"
          stroke="currentColor"
          stroke-width="1.6"
        /></svg
      >
    </button>
    <button class="act" onclick={handleSettings} title={m.floating_ball_settings()}>
      <svg viewBox="0 0 16 16" width="12" height="12"
        ><circle cx="8" cy="8" r="2.4" fill="none" stroke="currentColor" stroke-width="1.6" /><path
          d="M8 1.5v2M8 12.5v2M1.5 8h2M12.5 8h2M3.4 3.4l1.4 1.4M11.2 11.2l1.4 1.4M12.6 3.4l-1.4 1.4M4.8 11.2l-1.4 1.4"
          stroke="currentColor"
          stroke-width="1.4"
          stroke-linecap="round"
        /></svg
      >
    </button>
  </div>
</div>

<style>
  :global(html),
  :global(body) {
    background: transparent !important;
    overflow: hidden;
    margin: 0;
    padding: 0;
    user-select: none;
    cursor: default;
  }

  .ball-root {
    position: fixed;
    inset: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    opacity: var(--ball-opacity, 0.9);
    transition: opacity 0.2s ease;
    container-type: size;
  }

  .ball-root:hover {
    opacity: 1;
  }

  .glow {
    position: absolute;
    inset: 8%;
    border-radius: 50%;
    background: radial-gradient(
      circle at 50% 45%,
      color-mix(in oklch, var(--round-color) 55%, transparent),
      transparent 70%
    );
    filter: blur(10px);
    opacity: 0.55;
    animation: breathe 4s ease-in-out infinite;
    pointer-events: none;
  }

  .ring {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    transform: rotate(-90deg);
    pointer-events: none;
  }

  .track {
    fill: none;
    stroke: color-mix(in oklch, var(--color-foreground) 16%, transparent);
    stroke-width: 7;
  }

  .progress {
    fill: none;
    stroke: var(--round-color);
    stroke-width: 7;
    stroke-linecap: round;
    opacity: var(--idle-dim, 1);
    filter: drop-shadow(0 0 6px color-mix(in oklch, var(--round-color) 70%, transparent));
  }

  .core {
    position: relative;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 1px;
    width: 74%;
    height: 74%;
    border-radius: 50%;
    background: color-mix(in oklch, var(--color-background) 88%, transparent);
    backdrop-filter: blur(8px);
    box-shadow:
      inset 0 1px 0 color-mix(in oklch, var(--color-foreground) 12%, transparent),
      0 6px 18px rgba(0, 0, 0, 0.28);
    pointer-events: none;
    transition: transform 0.2s ease;
  }

  /* 悬停时上移文字，让操作条接管下方空间 */
  .ball-root:hover .core {
    transform: translateY(-13%);
  }

  .time {
    font-family: 'Mona Sans Mono', monospace;
    font-size: clamp(0.78rem, 19cqw, 1.85rem);
    font-weight: 400;
    letter-spacing: -0.02em;
    color: var(--color-foreground);
    font-variant-numeric: tabular-nums;
  }

  .actions {
    position: absolute;
    left: 50%;
    bottom: 5%;
    transform: translate(-50%, 6px) scale(0.94);
    display: flex;
    align-items: center;
    justify-content: center;
    gap: clamp(2px, 3cqw, 5px);
    padding: clamp(3px, 3.4cqw, 6px) clamp(4px, 4.6cqw, 8px);
    border-radius: 999px;
    background: color-mix(in oklch, var(--color-background) 88%, transparent);
    backdrop-filter: blur(10px);
    box-shadow: 0 4px 14px rgba(0, 0, 0, 0.3);
    opacity: 0;
    transition:
      opacity 0.18s ease,
      transform 0.18s ease;
    pointer-events: none;
  }

  .ball-root:hover .actions {
    opacity: 1;
    transform: translate(-50%, 0) scale(1);
    pointer-events: auto;
  }

  .act {
    display: flex;
    align-items: center;
    justify-content: center;
    width: clamp(15px, 16cqw, 25px);
    height: clamp(15px, 16cqw, 25px);
    border: none;
    border-radius: 50%;
    padding: 0;
    background: color-mix(in oklch, var(--color-foreground) 12%, transparent);
    color: var(--color-foreground);
    cursor: pointer;
    transition:
      background 0.15s,
      transform 0.15s;
  }

  .act svg {
    flex: 0 0 auto;
    width: 60%;
    height: 60%;
  }

  .act:hover {
    background: color-mix(in oklch, var(--color-foreground) 22%, transparent);
    transform: scale(1.08);
  }

  .act-primary {
    background: var(--round-color);
    color: var(--color-background);
  }

  .act-primary:hover {
    filter: brightness(1.12);
    background: var(--round-color);
  }

  /* 右键菜单由 Rust 侧原生弹出，可超出小窗口边界，故无需 HTML 菜单样式 */

  @keyframes breathe {
    0%,
    100% {
      opacity: 0.4;
      transform: scale(0.96);
    }
    50% {
      opacity: 0.7;
      transform: scale(1.04);
    }
  }
</style>
