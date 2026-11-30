<script lang="ts">
  // 静默时段编辑器：多段配置 + 法定工作日区分 + 临时跳过。
  import { onMount } from 'svelte';
  import { setSetting } from '$lib/ipc';
  import { quietSnooze, quietSnoozeState, workdayToday } from '$lib/ipc';
  import type { SnoozeState, WorkdayInfo } from '$lib/ipc';
  import { settings } from '$lib/stores/settings';

  type Scope = 'every_day' | 'workday' | 'rest_day';

  interface Window {
    start_min: number;
    end_min: number;
    scope: Scope;
    enabled: boolean;
  }

  const SCOPES: { value: Scope; label: string }[] = [
    { value: 'every_day', label: '每天' },
    { value: 'workday', label: '法定工作日' },
    { value: 'rest_day', label: '法定休息日' },
  ];

  const SNOOZE_PRESETS = [1, 3, 5, 12, 24];
  /** 自定义静默小时数（1–24），0 表示不启用自定义。 */
  let customSnooze = $state(0);

  let windows = $state<Window[]>([]);
  let workday = $state<WorkdayInfo | null>(null);
  let snooze = $state<SnoozeState | null>(null);
  let busy = $state(false);

  // 从 settings 同步初始值
  $effect(() => {
    const raw = ($settings as unknown as { quiet_windows?: Window[] }).quiet_windows;
    if (Array.isArray(raw)) windows = raw.map((w) => ({ ...w }));
  });

  onMount(async () => {
    try {
      workday = await workdayToday();
      snooze = await quietSnoozeState();
    } catch {
      /* 非 Tauri 环境忽略 */
    }
  });

  function fmt(min: number): string {
    const h = Math.floor(min / 60);
    const m = min % 60;
    return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}`;
  }

  function parse(v: string): number {
    const [h, m] = v.split(':').map(Number);
    return (h || 0) * 60 + (m || 0);
  }

  async function persist() {
    await setSetting('quiet_windows', JSON.stringify(windows));
  }

  async function addWindow() {
    windows = [...windows, { start_min: 22 * 60, end_min: 7 * 60, scope: 'every_day', enabled: true }];
    await persist();
  }

  async function removeWindow(i: number) {
    windows = windows.filter((_, idx) => idx !== i);
    await persist();
  }

  async function updateWindow(i: number, patch: Partial<Window>) {
    windows = windows.map((w, idx) => (idx === i ? { ...w, ...patch } : w));
    await persist();
  }

  async function doSnooze(minutes: number) {
    busy = true;
    try {
      await quietSnooze(minutes);
      snooze = await quietSnoozeState();
    } finally {
      busy = false;
    }
  }

  async function cancelSnooze() {
    busy = true;
    try {
      await quietSnooze(0);
      snooze = await quietSnoozeState();
    } finally {
      busy = false;
    }
  }

  function remainingText(secs: number): string {
    const h = Math.floor(secs / 3600);
    const m = Math.floor((secs % 3600) / 60);
    return h > 0 ? `${h} 小时 ${m} 分钟` : `${m} 分钟`;
  }
</script>

<div class="quiet">
  <div class="head">
    <span class="title">静默时段</span>
    {#if workday}
      <span class="badge" class:work={workday.is_workday}>
        今天{workday.is_workday ? '是' : '不是'}法定工作日
      </span>
    {/if}
  </div>

  <p class="hint">
    静默时段内不弹强提醒，避免睡觉、午休时被打扰。可配置多段，并区分法定工作日与休息日
    （已对齐中国调休制度）。
  </p>

  {#each windows as w, i (i)}
    <div class="row">
      <input
        class="time"
        type="time"
        lang="en-GB"
        value={fmt(w.start_min)}
        onchange={(e) => updateWindow(i, { start_min: parse(e.currentTarget.value) })}
      />
      <span class="dash">→</span>
      <input
        class="time"
        type="time"
        lang="en-GB"
        value={fmt(w.end_min)}
        onchange={(e) => updateWindow(i, { end_min: parse(e.currentTarget.value) })}
      />
      <select
        class="scope"
        value={w.scope}
        onchange={(e) => updateWindow(i, { scope: e.currentTarget.value as Scope })}
      >
        {#each SCOPES as s}
          <option value={s.value}>{s.label}</option>
        {/each}
      </select>
      <button class="del" onclick={() => removeWindow(i)} title="删除这一段">×</button>
    </div>
  {/each}

  <button class="add" onclick={addWindow}>+ 添加静默时段</button>

  <div class="snooze">
    <div class="snooze-head">临时跳过提醒</div>
    {#if snooze?.active}
      <div class="snooze-active">
        已跳过，剩余 {remainingText(snooze.remaining_secs)}
        <button class="cancel" onclick={cancelSnooze} disabled={busy}>取消</button>
      </div>
    {:else}
      <div class="snooze-btns">
        {#each SNOOZE_PRESETS as m}
          <button onclick={() => doSnooze(m)} disabled={busy}>{m}h</button>
        {/each}
      </div>
      <div class="snooze-custom">
        <input
          type="range"
          min="1"
          max="24"
          step="1"
          bind:value={customSnooze}
          aria-label="自定义静默小时数"
        />
        <span class="custom-val">{customSnooze}h</span>
        <button onclick={() => doSnooze(customSnooze)} disabled={busy}>确定</button>
      </div>
      <p class="hint small">可自由选择 1–24 小时，到期自动恢复提醒。</p>
    {/if}
  </div>
</div>

<style>
  .quiet {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
  }

  .title {
    font-size: 14px;
    color: var(--color-foreground);
  }

  .badge {
    font-size: 11px;
    padding: 3px 8px;
    border-radius: 999px;
    background: color-mix(in oklch, var(--color-foreground) 10%, transparent);
    color: var(--color-foreground);
    opacity: 0.7;
  }

  .badge.work {
    background: color-mix(in oklch, var(--color-focus-round) 18%, transparent);
    color: var(--color-focus-round);
    opacity: 1;
  }

  .hint {
    margin: 0;
    font-size: 11px;
    line-height: 1.5;
    color: var(--color-foreground);
    opacity: 0.5;
  }

  .hint.small {
    font-size: 10px;
  }

  .row {
    display: flex;
    align-items: center;
    gap: 6px;
  }

  .time {
    flex: 0 0 auto;
    width: 92px;
    padding: 6px 8px;
    border-radius: 8px;
    border: 1px solid color-mix(in oklch, var(--color-foreground) 15%, transparent);
    background: color-mix(in oklch, var(--color-foreground) 5%, transparent);
    color: var(--color-foreground);
    font-size: 12px;
  }

  .dash {
    font-size: 12px;
    opacity: 0.4;
  }

  .scope {
    flex: 1;
    padding: 6px 8px;
    border-radius: 8px;
    border: 1px solid color-mix(in oklch, var(--color-foreground) 15%, transparent);
    background: color-mix(in oklch, var(--color-foreground) 5%, transparent);
    color: var(--color-foreground);
    font-size: 12px;
  }

  .del {
    flex: 0 0 auto;
    width: 26px;
    height: 26px;
    border: none;
    border-radius: 6px;
    background: color-mix(in oklch, var(--color-foreground) 8%, transparent);
    color: var(--color-foreground);
    cursor: pointer;
    font-size: 14px;
    line-height: 1;
  }

  .del:hover {
    background: color-mix(in oklch, var(--color-focus-round) 25%, transparent);
  }

  .add {
    align-self: flex-start;
    padding: 6px 12px;
    border: 1px dashed color-mix(in oklch, var(--color-foreground) 25%, transparent);
    border-radius: 8px;
    background: transparent;
    color: var(--color-foreground);
    font-size: 12px;
    cursor: pointer;
    opacity: 0.75;
  }

  .add:hover {
    opacity: 1;
    border-color: var(--color-focus-round);
    color: var(--color-focus-round);
  }

  .snooze {
    margin-top: 6px;
    padding-top: 10px;
    border-top: 1px solid color-mix(in oklch, var(--color-foreground) 10%, transparent);
    display: flex;
    flex-direction: column;
    gap: 8px;
  }

  .snooze-head {
    font-size: 13px;
    color: var(--color-foreground);
  }

  .snooze-btns {
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
  }

  .snooze-btns button {
    padding: 6px 14px;
    border: none;
    border-radius: 8px;
    background: color-mix(in oklch, var(--color-foreground) 8%, transparent);
    color: var(--color-foreground);
    font-size: 12px;
    cursor: pointer;
  }

  .snooze-btns button:hover:not(:disabled) {
    background: color-mix(in oklch, var(--color-focus-round) 20%, transparent);
    color: var(--color-focus-round);
  }

  .snooze-btns button:disabled {
    opacity: 0.4;
    cursor: default;
  }

  .snooze-custom {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 4px;
  }

  .snooze-custom input[type='range'] {
    flex: 1;
    accent-color: var(--color-focus-round);
  }

  .custom-val {
    font-size: 12px;
    font-variant-numeric: tabular-nums;
    color: var(--color-focus-round);
    min-width: 28px;
  }

  .snooze-custom button {
    padding: 5px 12px;
    border: none;
    border-radius: 8px;
    background: var(--color-focus-round);
    color: var(--color-background);
    font-size: 12px;
    font-weight: 600;
    cursor: pointer;
  }

  .snooze-custom button:disabled {
    opacity: 0.4;
    cursor: default;
  }

  .snooze-active {
    display: flex;
    align-items: center;
    gap: 10px;
    font-size: 12px;
    color: var(--color-focus-round);
  }

  .cancel {
    padding: 4px 10px;
    border: none;
    border-radius: 6px;
    background: color-mix(in oklch, var(--color-foreground) 10%, transparent);
    color: var(--color-foreground);
    font-size: 11px;
    cursor: pointer;
  }
</style>
