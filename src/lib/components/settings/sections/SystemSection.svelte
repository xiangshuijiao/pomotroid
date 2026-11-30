<script lang="ts">
  import { onMount } from 'svelte';
  import { settings } from '$lib/stores/settings';
  import { setSetting, resetSettings, clearSessionHistory, traySupported } from '$lib/ipc';
  import {
    syncGetConfig,
    syncSetConfig,
    syncNow,
    syncPull,
    syncPush,
    staleInstallPath,
    removeStaleInstall,
  } from '$lib/ipc';
  import SettingsToggle from '$lib/components/settings/SettingsToggle.svelte';
  import * as m from '$paraglide/messages.js';
  import { setLocale } from '$lib/locale.svelte.js';
  import { isMac, isLinux } from '$lib/utils/platform';

  // Language options: value stored in DB, label shown in native language.
  const LANGUAGES = [
    { value: 'auto', label: 'Auto' },
    { value: 'en', label: 'English' },
    { value: 'es', label: 'Español' },
    { value: 'fr', label: 'Français' },
    { value: 'de', label: 'Deutsch' },
    { value: 'ja', label: '日本語' },
    { value: 'zh', label: '中文' },
    { value: 'pt', label: 'Português' },
    { value: 'tr', label: 'Türkçe' },
  ];

  // On Linux, probe for libayatana-appindicator3 at runtime.  The tray section
  // is hidden entirely when the library is absent so users can't enable a
  // feature that would crash the app.  Non-Linux platforms always support tray.
  let trayAvailable = $state(!isLinux);
  onMount(async () => {
    if (isLinux) trayAvailable = await traySupported();
  });

  let localPort = $state(String($settings.websocket_port));
  $effect(() => {
    localPort = String($settings.websocket_port);
  });

  let langOpen = $state(false);
  let langEl: HTMLElement | undefined;

  const selectedLabel = $derived(
    LANGUAGES.find((l) => l.value === $settings.language)?.label ?? 'Auto'
  );

  async function selectLanguage(value: string) {
    langOpen = false;
    const updated = await setSetting('language', value);
    settings.set(updated);
    setLocale(value);
  }

  $effect(() => {
    if (!langOpen) return;
    function onOutside(e: MouseEvent) {
      if (langEl && !langEl.contains(e.target as Node)) langOpen = false;
    }
    window.addEventListener('mousedown', onOutside);
    return () => window.removeEventListener('mousedown', onOutside);
  });

  let confirmingReset = $state(false);
  let confirmingClear = $state(false);

  async function handleReset() {
    const updated = await resetSettings();
    settings.set(updated);
    confirmingReset = false;
  }

  async function handleClear() {
    await clearSessionHistory();
    confirmingClear = false;
  }

  async function toggle(dbKey: string, current: boolean) {
    const updated = await setSetting(dbKey, current ? 'false' : 'true');
    settings.set(updated);
  }

  async function handleChange(dbKey: string, rawValue: number | string) {
    const updated = await setSetting(dbKey, String(rawValue));
    settings.set(updated);
  }

  // 与浏览器原生 range thumb 中心对齐的填充宽度
  function barWidth(val: number, min: number, max: number): string {
    const frac = (val - min) / (max - min);
    return `calc(${frac} * (100% - 14px) + 7px)`;
  }

  async function handlePortBlur() {
    const port = parseInt(localPort, 10);
    if (!isNaN(port) && port >= 1024 && port <= 65535) {
      const updated = await setSetting('websocket_port', String(port));
      settings.set(updated);
    } else {
      localPort = String($settings.websocket_port);
    }
  }

  // --- 腾讯云 COS 云同步 ---
  // 最小化配置：只需 SecretId / SecretKey + Bucket（地域自动推断）。
  // Endpoint 由 Bucket 自动推断，轮询间隔固定 10 分钟（内部常量）。
  let syncAccessKeyId = $state('');
  let syncAccessKeySecret = $state('');
  let syncBucket = $state('');
  const syncInterval = 10;
  let syncHasSecret = $state(false);
  let syncBusy = $state(false);
  let syncMessage = $state('');
  let syncError = $state(false);

  // 遗留旧版安装（如 perMachine 装到 C:\Program Files 的旧版本）。
  // 两个版本共存时，桌面快捷方式可能指向旧 exe，用户会以为「设置没生效」。
  let stalePath = $state<string | null>(null);
  let staleBusy = $state(false);
  let staleMessage = $state('');

  onMount(async () => {
    try {
      const cfg = await syncGetConfig();
      syncAccessKeyId = cfg.access_key_id;
      syncBucket = cfg.bucket;
      syncHasSecret = cfg.has_secret;
    } catch {
      /* 非 Tauri 环境忽略 */
    }
    try {
      stalePath = await staleInstallPath();
    } catch {
      /* 非 Windows 或非 Tauri 环境忽略 */
    }
  });

  async function handleRemoveStale() {
    if (!stalePath || staleBusy) return;
    staleBusy = true;
    staleMessage = '';
    try {
      await removeStaleInstall(stalePath);
      staleMessage = '已在管理员权限下清理，若仍有残留请重启后重试';
      stalePath = await staleInstallPath().catch(() => null);
    } catch (e) {
      staleMessage = String(e);
    } finally {
      staleBusy = false;
    }
  }

  /// 返回是否保存成功；调用方据此决定要不要继续执行同步。
  async function saveSyncConfig(): Promise<boolean> {
    try {
      await syncSetConfig({
        accessKeyId: syncAccessKeyId,
        accessKeySecret: syncAccessKeySecret,
        bucket: syncBucket,
        endpoint: '',
        enabled: true,
        intervalMins: syncInterval,
      });
      if (syncAccessKeySecret) {
        syncHasSecret = true;
        syncAccessKeySecret = '';
      }
      // 保存成功是「静默」的；之前失败的提示要清掉，否则会一直挂着
      if (syncError) {
        syncMessage = '';
        syncError = false;
      }
      return true;
    } catch (e) {
      syncMessage = String(e);
      syncError = true;
      return false;
    }
  }

  async function runSync(fn: () => Promise<{ message: string }>) {
    syncBusy = true;
    syncMessage = '';
    syncError = false;
    try {
      // 配置保存失败时不要继续同步：否则「SecretId 格式不对」会被
      // 后续的「请先填写…」覆盖，用户看不到真正要改的字段。
      if (!(await saveSyncConfig())) return;
      const r = await fn();
      syncMessage = r.message;
    } catch (e) {
      syncMessage = String(e);
      syncError = true;
    } finally {
      syncBusy = false;
    }
  }

  const handleSyncNow = () => runSync(syncNow);
  const handleSyncPull = () => runSync(syncPull);
  const handleSyncPush = () => runSync(syncPush);
</script>

<div class="section">
  <div class="group-heading">{m.system_group_integrations()}</div>

  <SettingsToggle
    label={m.system_toggle_websocket()}
    description={m.system_toggle_websocket_desc({ port: $settings.websocket_port })}
    tooltip={m.tooltip_websocket()}
    checked={$settings.websocket_enabled}
    onclick={() => toggle('websocket_enabled', $settings.websocket_enabled)}
  />

  {#if $settings.websocket_enabled}
    <div class="row">
      <span class="label">{m.system_label_port()}</span>
      <input
        class="port-input"
        type="number"
        min="1024"
        max="65535"
        bind:value={localPort}
        onblur={handlePortBlur}
      />
    </div>
    <p class="note">
      Listens on <code>ws://127.0.0.1:{$settings.websocket_port}/ws</code>. Send
      <code>{'{ "type": "getState" }'}</code> to query the current timer state. Round changes are broadcast
      automatically.
    </p>
  {/if}

  <div class="group-heading">{m.system_group_language()}</div>

  <div class="lang-row">
    <div class="lang-dropdown" bind:this={langEl}>
      <button
        class="lang-trigger"
        class:open={langOpen}
        onclick={() => (langOpen = !langOpen)}
        onkeydown={(e) => {
          if (e.key === 'Escape') langOpen = false;
        }}
      >
        <span>{selectedLabel}</span>
        <svg
          class="chevron"
          class:open={langOpen}
          width="10"
          height="6"
          viewBox="0 0 10 6"
          aria-hidden="true"
        >
          <polyline
            points="0,0.5 5,5.5 10,0.5"
            fill="none"
            stroke="currentColor"
            stroke-width="1.5"
            stroke-linecap="round"
            stroke-linejoin="round"
          />
        </svg>
      </button>

      {#if langOpen}
        <ul class="lang-menu" role="listbox">
          {#each LANGUAGES as lang (lang.value)}
            <!-- svelte-ignore a11y_interactive_supports_focus -->
            <li
              class="lang-option"
              class:selected={$settings.language === lang.value}
              role="option"
              aria-selected={$settings.language === lang.value}
              onmousedown={() => selectLanguage(lang.value)}
            >
              {lang.label}
            </li>
          {/each}
        </ul>
      {/if}
    </div>
  </div>

  <div class="group-heading">{m.system_group_updates()}</div>

  <SettingsToggle
    label={m.system_toggle_check_updates()}
    description={m.system_toggle_check_updates_desc()}
    checked={$settings.check_for_updates}
    onclick={() => toggle('check_for_updates', $settings.check_for_updates)}
  />

  <div class="group-heading">{m.advanced_group_logging()}</div>

  <SettingsToggle
    label={m.advanced_toggle_verbose_logging()}
    description={m.advanced_toggle_verbose_logging_desc()}
    tooltip={m.tooltip_verbose_logging()}
    checked={$settings.verbose_logging}
    onclick={() => toggle('verbose_logging', $settings.verbose_logging)}
  />

  {#if trayAvailable}
    <div class="group-heading">{m.system_group_tray()}</div>

    <!-- Show in System Tray: available on all platforms. -->
    <SettingsToggle
      label={m.system_toggle_show_tray()}
      description={m.system_toggle_show_tray_desc()}
      tooltip={isLinux ? m.system_tray_gnome_hint() : undefined}
      checked={$settings.tray_icon_enabled}
      onclick={() => toggle('tray_icon_enabled', $settings.tray_icon_enabled)}
    />

    {#if $settings.tray_icon_enabled}
      <!-- Minimize to Tray is Windows/Linux only: the macOS yellow traffic-light
           button routes to the Dock and cannot be intercepted by the app. -->
      {#if !isMac}
        <SettingsToggle
          label={m.system_toggle_min_tray()}
          description={m.system_toggle_min_tray_desc()}
          checked={$settings.min_to_tray}
          onclick={() => toggle('min_to_tray', $settings.min_to_tray)}
        />
      {/if}
      <!-- Close to Tray is available on all platforms: the CloseRequested event
           fires on macOS (red button / Cmd+W) and can be intercepted. -->
      <SettingsToggle
        label={m.system_toggle_close_tray()}
        description={m.system_toggle_close_tray_desc()}
        checked={$settings.min_to_tray_on_close}
        onclick={() => toggle('min_to_tray_on_close', $settings.min_to_tray_on_close)}
      />
    {/if}
  {/if}

  <div class="group-heading">{m.system_group_window()}</div>

  <SettingsToggle
    label={m.system_toggle_aot()}
    description={m.system_toggle_aot_desc()}
    checked={$settings.always_on_top}
    onclick={() => toggle('always_on_top', $settings.always_on_top)}
  />
  {#if $settings.always_on_top}
    <SettingsToggle
      label={m.system_toggle_break_aot()}
      description={m.system_toggle_break_aot_desc()}
      checked={$settings.break_always_on_top}
      onclick={() => toggle('break_always_on_top', $settings.break_always_on_top)}
    />
  {/if}

  <div class="group-heading">{m.floating_ball_group()}</div>

  <SettingsToggle
    label={m.floating_ball_toggle_enabled()}
    description={m.floating_ball_toggle_enabled_desc()}
    checked={$settings.floating_ball_enabled}
    onclick={() => toggle('floating_ball_enabled', $settings.floating_ball_enabled)}
  />

  {#if $settings.floating_ball_enabled}
    <div class="slider-row">
      <div class="slider-meta">
        <span class="slider-label">{m.floating_ball_opacity_label()}</span>
        <span class="slider-value slider-value--static">{$settings.floating_ball_opacity}%</span>
      </div>
      <div class="slider-wrap">
        <input
          type="range"
          min="20"
          max="100"
          step="5"
          value={$settings.floating_ball_opacity}
          class="slider"
          oninput={(e) =>
            handleChange('floating_ball_opacity', (e.target as HTMLInputElement).valueAsNumber)}
        />
        <div class="bar" style="width: {barWidth($settings.floating_ball_opacity, 20, 100)}"></div>
      </div>
    </div>

    <div class="slider-row">
      <div class="slider-meta">
        <span class="slider-label">{m.floating_ball_size_label()}</span>
        <span class="slider-value slider-value--static">{$settings.floating_ball_size}px</span>
      </div>
      <div class="slider-wrap">
        <input
          type="range"
          min="72"
          max="240"
          step="4"
          value={$settings.floating_ball_size}
          class="slider"
          oninput={(e) =>
            handleChange('floating_ball_size', (e.target as HTMLInputElement).valueAsNumber)}
        />
        <div class="bar" style="width: {barWidth($settings.floating_ball_size, 72, 240)}"></div>
      </div>
    </div>

    <SettingsToggle
      label={m.floating_ball_toggle_aot()}
      description={m.floating_ball_toggle_aot_desc()}
      checked={$settings.floating_ball_always_on_top}
      onclick={() => toggle('floating_ball_always_on_top', $settings.floating_ball_always_on_top)}
    />

    <SettingsToggle
      label={m.floating_ball_toggle_always_show()}
      description={m.floating_ball_toggle_always_show_desc()}
      checked={$settings.floating_ball_show_mode === 'always'}
      onclick={() =>
        handleChange(
          'floating_ball_show_mode',
          $settings.floating_ball_show_mode === 'always' ? 'background' : 'always'
        )}
    />
  {/if}

  <div class="group-heading">腾讯云 COS 云同步</div>

  {#if stalePath}
    <div class="stale-warning">
      <p class="stale-title">检测到旧版本安装</p>
      <p class="stale-body">
        这台电脑上还留着 <code>{stalePath}</code>。旧版本的桌面快捷方式可能指向它，
        导致你打开的还是旧版本、设置改了却不生效。清理后只会保留当前版本。
      </p>
      <button class="sync-btn" onclick={handleRemoveStale} disabled={staleBusy}>
        {staleBusy ? '清理中…' : '以管理员身份清理'}
      </button>
      {#if staleMessage}
        <p class="sync-note">{staleMessage}</p>
      {/if}
    </div>
  {/if}

  <div class="sync-group">
    <div class="sync-row">
      <span class="sync-label">SecretId</span>
      <input
        class="sync-input"
        type="text"
        placeholder="AKID..."
        bind:value={syncAccessKeyId}
        onblur={saveSyncConfig}
      />
    </div>
    <div class="sync-row">
      <span class="sync-label">SecretKey</span>
      <input
        class="sync-input"
        type="password"
        placeholder={syncHasSecret ? '已设置（留空则不修改）' : '请输入 Secret'}
        bind:value={syncAccessKeySecret}
        onblur={saveSyncConfig}
      />
    </div>
    <div class="sync-row">
      <span class="sync-label">Bucket</span>
      <input
        class="sync-input"
        type="text"
        placeholder="pomotroid-1250000000"
        bind:value={syncBucket}
        onblur={saveSyncConfig}
      />
    </div>

    <div class="sync-actions">
      <button class="sync-btn sync-btn--primary" onclick={handleSyncNow} disabled={syncBusy}>
        {syncBusy ? '同步中…' : '立即同步'}
      </button>
      <button class="sync-btn" onclick={handleSyncPull} disabled={syncBusy}>仅拉取</button>
      <button class="sync-btn" onclick={handleSyncPush} disabled={syncBusy}>仅推送</button>
    </div>

    {#if syncMessage}
      <p class="sync-note" class:sync-note--error={syncError}>{syncMessage}</p>
    {/if}

    <p class="sync-note">
      增量同步：每台设备只上传自己新增的记录到 <code>pomotroid/devices/</code>，拉取前先读
      <code>pomotroid/manifest.json</code> 设备清单，只有其他设备有更新时才下载。多设备数据自动并集合并，
      重复同步不会产生重复数据。每完成一个番茄会自动同步，并按上面的间隔轮询检查（无变化时零传输）。
    </p>
  </div>

  <div class="group-heading">{m.system_group_data()}</div>

  <div class="data-group">
    {#if !confirmingClear}
      <button class="data-row" onclick={() => (confirmingClear = true)}>
        <span>Clear Session History</span>
      </button>
    {:else}
      <div class="confirm-row">
        <span class="confirm-label"
          >This will permanently delete all session history. This cannot be undone.</span
        >
        <div class="confirm-actions">
          <button class="confirm-cancel" onclick={() => (confirmingClear = false)}>Cancel</button>
          <button class="confirm-destructive" onclick={handleClear}>Clear</button>
        </div>
      </div>
    {/if}
    {#if !confirmingReset}
      <button class="data-row" onclick={() => (confirmingReset = true)}>
        <span>{m.about_reset_all()}</span>
      </button>
    {:else}
      <div class="confirm-row">
        <span class="confirm-label">{m.about_reset_confirm()}</span>
        <div class="confirm-actions">
          <button class="confirm-cancel" onclick={() => (confirmingReset = false)}>Cancel</button>
          <button class="confirm-destructive" onclick={handleReset}>Reset</button>
        </div>
      </div>
    {/if}
  </div>
</div>

<style>
  .section {
    display: flex;
    flex-direction: column;
    padding-bottom: 20px;
  }

  .group-heading {
    font-size: 0.68rem;
    font-weight: 600;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--color-foreground-darker, var(--color-foreground));
    opacity: 0.6;
    margin: 0;
    padding: 16px 20px 6px;
  }

  /* 悬浮球滑块行（与 TimerSection 视觉一致） */
  .slider-row {
    padding: 14px 20px;
    border-bottom: 1px solid var(--color-separator);
  }

  /* GitHub 云同步 */
  .sync-group {
    padding: 4px 20px 16px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .sync-row {
    display: flex;
    align-items: center;
    gap: 12px;
  }

  .sync-label {
    flex: 0 0 96px;
    font-size: 0.82rem;
    color: var(--color-foreground);
  }

  .sync-input {
    flex: 1;
    min-width: 0;
    padding: 7px 10px;
    border-radius: 7px;
    border: 1px solid var(--color-separator);
    background: color-mix(in oklch, var(--color-foreground) 4%, transparent);
    color: var(--color-foreground);
    font-size: 0.8rem;
    font-family: inherit;
  }

  .sync-input:focus {
    outline: none;
    border-color: var(--color-focus-round);
  }

  .sync-actions {
    display: flex;
    gap: 8px;
    margin-top: 4px;
  }

  .sync-btn {
    flex: 1;
    padding: 8px 12px;
    border-radius: 8px;
    border: 1px solid var(--color-separator);
    background: color-mix(in oklch, var(--color-foreground) 6%, transparent);
    color: var(--color-foreground);
    font-size: 0.8rem;
    cursor: pointer;
    transition: background 0.15s;
  }

  .sync-btn:hover:not(:disabled) {
    background: color-mix(in oklch, var(--color-foreground) 12%, transparent);
  }

  .sync-btn:disabled {
    opacity: 0.5;
    cursor: default;
  }

  .sync-btn--primary {
    background: var(--color-focus-round);
    border-color: var(--color-focus-round);
    color: #fff;
  }

  .sync-btn--primary:hover:not(:disabled) {
    filter: brightness(1.1);
    background: var(--color-focus-round);
  }

  .sync-note {
    margin: 0;
    font-size: 0.72rem;
    line-height: 1.5;
    color: var(--color-foreground-darker, var(--color-foreground));
    opacity: 0.65;
  }

  .sync-note--error {
    color: var(--color-focus-round);
    opacity: 1;
  }

  .stale-warning {
    margin: 0 20px 12px;
    padding: 12px 14px;
    border-radius: 9px;
    border: 1px solid var(--color-focus-round);
    background: color-mix(in oklch, var(--color-focus-round) 10%, transparent);
  }

  .stale-title {
    margin: 0 0 6px;
    font-size: 0.82rem;
    font-weight: 600;
    color: var(--color-foreground);
  }

  .stale-body {
    margin: 0 0 10px;
    font-size: 0.75rem;
    line-height: 1.55;
    color: var(--color-foreground);
    opacity: 0.8;
  }

  .stale-body code {
    font-size: 0.72rem;
    word-break: break-all;
  }

  .slider-meta {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    margin-bottom: 10px;
  }

  .slider-label {
    font-size: 0.85rem;
    color: var(--color-foreground);
    letter-spacing: 0.02em;
  }

  .slider-value {
    font-size: 0.8rem;
    font-family: monospace;
    color: var(--color-foreground-darker, var(--color-foreground));
  }

  .slider-wrap {
    position: relative;
    height: 14px;
    display: flex;
    align-items: center;
  }

  .slider {
    -webkit-appearance: none;
    appearance: none;
    width: 100%;
    height: 4px;
    border-radius: 2px;
    background: color-mix(in oklch, var(--color-foreground) 18%, transparent);
    outline: none;
    cursor: pointer;
    position: relative;
    z-index: 1;
  }

  .slider::-webkit-slider-thumb {
    -webkit-appearance: none;
    appearance: none;
    width: 14px;
    height: 14px;
    border-radius: 50%;
    background: var(--color-accent);
    cursor: pointer;
  }

  .slider::-moz-range-thumb {
    width: 14px;
    height: 14px;
    border: none;
    border-radius: 50%;
    background: var(--color-accent);
    cursor: pointer;
  }

  .bar {
    position: absolute;
    left: 0;
    height: 4px;
    border-radius: 2px;
    background: var(--color-accent);
    pointer-events: none;
  }

  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 10px 20px;
    border-bottom: 1px solid var(--color-separator);
  }

  .label {
    font-size: 0.85rem;
    color: var(--color-foreground);
    letter-spacing: 0.02em;
  }

  .port-input {
    background: var(--color-hover);
    border: 1px solid color-mix(in oklch, var(--color-foreground) 18%, transparent);
    border-radius: 4px;
    color: var(--color-foreground);
    font-size: 0.85rem;
    font-family: monospace;
    padding: 4px 10px;
    width: 90px;
    text-align: right;
    outline: none;
    transition: border-color 0.15s;
  }

  .port-input:focus {
    border-color: var(--color-accent);
  }

  .note {
    font-size: 0.75rem;
    color: var(--color-foreground-darker, var(--color-foreground));
    opacity: 0.65;
    padding: 16px 20px;
    line-height: 1.6;
  }

  code {
    font-family: monospace;
    font-size: 0.75em;
    background: color-mix(in oklch, var(--color-foreground) 12%, transparent);
    padding: 1px 5px;
    border-radius: 3px;
  }

  .lang-row {
    padding: 10px 20px;
    border-bottom: 1px solid var(--color-separator);
  }

  .lang-dropdown {
    position: relative;
  }

  .lang-trigger {
    display: flex;
    align-items: center;
    justify-content: space-between;
    width: 100%;
    background: var(--color-hover);
    border: 1px solid color-mix(in oklch, var(--color-foreground) 18%, transparent);
    border-radius: 4px;
    color: var(--color-foreground);
    font-size: 0.85rem;
    padding: 6px 10px;
    cursor: pointer;
    outline: none;
    transition: border-color 0.15s;
    text-align: left;
  }

  .lang-trigger:hover,
  .lang-trigger:focus,
  .lang-trigger.open {
    border-color: var(--color-accent);
  }

  .chevron {
    flex-shrink: 0;
    margin-left: 6px;
    color: var(--color-foreground-darker, var(--color-foreground));
    opacity: 0.7;
    transition: transform 0.15s;
  }

  .chevron.open {
    transform: rotate(180deg);
  }

  .lang-menu {
    position: absolute;
    top: calc(100% + 3px);
    left: 0;
    right: 0;
    background: var(--color-background-light);
    border: 1px solid color-mix(in oklch, var(--color-foreground) 15%, transparent);
    border-radius: 4px;
    box-shadow: 0 4px 16px color-mix(in oklch, black 20%, transparent);
    z-index: 200;
    list-style: none;
    margin: 0;
    padding: 3px 0;
  }

  .lang-option {
    padding: 7px 12px;
    font-size: 0.85rem;
    color: var(--color-foreground);
    cursor: pointer;
    transition: background 0.1s;
  }

  .lang-option:hover {
    background: var(--color-hover);
  }

  .lang-option.selected {
    color: var(--color-accent);
    font-weight: 500;
  }

  .data-group {
    border: 1px solid var(--color-separator);
    border-radius: 6px;
    overflow: hidden;
    margin: 6px 20px 0;
  }

  .data-row {
    display: flex;
    align-items: center;
    width: 100%;
    padding: 12px 16px;
    background: none;
    border: none;
    border-bottom: 1px solid var(--color-separator);
    cursor: pointer;
    color: var(--color-foreground-darker, var(--color-foreground));
    font-size: 0.85rem;
    letter-spacing: 0.02em;
    text-align: left;
    transition:
      background 0.12s,
      color 0.12s;
  }

  .data-row:last-child {
    border-bottom: none;
  }

  .data-row:hover {
    background: var(--color-hover);
    color: color-mix(in oklch, var(--color-focus-round) 80%, var(--color-foreground));
  }

  .confirm-row {
    display: flex;
    flex-direction: column;
    gap: 10px;
    padding: 12px 16px;
    border-bottom: 1px solid var(--color-separator);
  }

  .confirm-row:last-child {
    border-bottom: none;
  }

  .confirm-label {
    font-size: 0.8rem;
    color: var(--color-foreground-darker, var(--color-foreground));
    opacity: 0.8;
  }

  .confirm-actions {
    display: flex;
    gap: 8px;
    justify-content: flex-end;
  }

  .confirm-cancel,
  .confirm-destructive {
    background: none;
    border: 1px solid color-mix(in oklch, var(--color-foreground) 18%, transparent);
    border-radius: 4px;
    font-size: 0.8rem;
    padding: 5px 14px;
    cursor: pointer;
    transition:
      border-color 0.15s,
      color 0.15s;
  }

  .confirm-cancel {
    color: var(--color-foreground-darker, var(--color-foreground));
  }

  .confirm-cancel:hover {
    border-color: color-mix(in oklch, var(--color-foreground) 40%, transparent);
    color: var(--color-foreground);
  }

  .confirm-destructive {
    color: var(--color-accent);
    border-color: color-mix(in oklch, var(--color-accent) 40%, transparent);
  }

  .confirm-destructive:hover {
    background: color-mix(in oklch, var(--color-accent) 10%, transparent);
    border-color: var(--color-accent);
  }
</style>
