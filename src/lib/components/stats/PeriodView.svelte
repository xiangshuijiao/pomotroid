<script lang="ts">
  import type { RangeStats } from '$lib/types';
  import * as m from '$paraglide/messages.js';
  import { getLocale } from '$paraglide/runtime.js';

  export type Period = 'day' | 'week' | 'month' | 'year';

  let {
    period = $bindable<Period>('week'),
    anchor = $bindable<string>(fmtDate(new Date())),
    stats,
    loading = false,
  }: {
    period?: Period;
    anchor?: string;
    stats: RangeStats | null;
    loading?: boolean;
  } = $props();

  function fmtDate(d: Date): string {
    return [
      d.getFullYear(),
      String(d.getMonth() + 1).padStart(2, '0'),
      String(d.getDate()).padStart(2, '0'),
    ].join('-');
  }

  function parseDate(s: string): Date {
    const [y, mo, d] = s.split('-').map(Number);
    return new Date(y, mo - 1, d);
  }

  const todayStr = fmtDate(new Date());

  /** 当前周期覆盖的日期区间（含两端）。 */
  const range = $derived.by(() => {
    const d = parseDate(anchor);
    if (period === 'day') return { start: fmtDate(d), end: fmtDate(d) };

    if (period === 'week') {
      // 周一为一周起点
      const dow = (d.getDay() + 6) % 7;
      const start = new Date(d);
      start.setDate(d.getDate() - dow);
      const end = new Date(start);
      end.setDate(start.getDate() + 6);
      return { start: fmtDate(start), end: fmtDate(end) };
    }

    if (period === 'month') {
      const start = new Date(d.getFullYear(), d.getMonth(), 1);
      const end = new Date(d.getFullYear(), d.getMonth() + 1, 0);
      return { start: fmtDate(start), end: fmtDate(end) };
    }

    const start = new Date(d.getFullYear(), 0, 1);
    const end = new Date(d.getFullYear(), 11, 31);
    return { start: fmtDate(start), end: fmtDate(end) };
  });

  /** 周期标题，如「2025 年 3 月」「3 月 3 日 – 3 月 9 日」。 */
  const title = $derived.by(() => {
    const d = parseDate(anchor);
    const loc = getLocale();
    if (period === 'day') {
      return new Intl.DateTimeFormat(loc, {
        year: 'numeric',
        month: 'long',
        day: 'numeric',
        weekday: 'short',
      }).format(d);
    }
    if (period === 'week') {
      const s = parseDate(range.start);
      const e = parseDate(range.end);
      const f = new Intl.DateTimeFormat(loc, { month: 'short', day: 'numeric' });
      return `${f.format(s)} – ${f.format(e)}`;
    }
    if (period === 'month') {
      return new Intl.DateTimeFormat(loc, { year: 'numeric', month: 'long' }).format(d);
    }
    return new Intl.DateTimeFormat(loc, { year: 'numeric' }).format(d);
  });

  /** 是否已经是最新周期（不允许再往后翻）。 */
  const atLatest = $derived(range.end >= todayStr);

  function shift(delta: number) {
    const d = parseDate(anchor);
    if (period === 'day') d.setDate(d.getDate() + delta);
    else if (period === 'week') d.setDate(d.getDate() + delta * 7);
    else if (period === 'month') d.setMonth(d.getMonth() + delta);
    else d.setFullYear(d.getFullYear() + delta);
    anchor = fmtDate(d);
  }

  function goToday() {
    anchor = todayStr;
  }

  const PERIODS: { key: Period; label: string }[] = [
    { key: 'day', label: '日' },
    { key: 'week', label: '周' },
    { key: 'month', label: '月' },
    { key: 'year', label: '年' },
  ];

  function fmtMins(mins: number): string {
    if (mins < 60) return `${mins}m`;
    const h = Math.floor(mins / 60);
    const mm = mins % 60;
    return mm === 0 ? `${h}h` : `${h}h ${mm}m`;
  }

  const rate = $derived(
    stats && stats.started > 0 ? Math.round((stats.rounds / stats.started) * 100) : null
  );

  /** 柱状图数据：日视图按小时，月视图按天，年视图按**月**。 */
  type Bar = { label: string; value: number; sub?: string };
  const bars: Bar[] = $derived.by(() => {
    if (!stats) return [] as Bar[];
    if (period === 'day') {
      return stats.by_hour.map((v, h) => ({ label: h % 6 === 0 ? String(h) : '', value: v }));
    }

    // 年视图按 12 个月聚合。若按 365 天铺开，每根柱子不足 1px，
    // 视觉上就是一片空白（用户反馈的「年分布啥都没有」）。
    if (period === 'year') {
      const byMonth = new Array(12).fill(0);
      for (const d of stats.days) {
        const mo = Number(d.date.slice(5, 7));
        if (mo >= 1 && mo <= 12) byMonth[mo - 1] += d.rounds;
      }
      const loc = getLocale();
      const monShort = new Intl.DateTimeFormat(loc, { month: 'short' });
      return byMonth.map((v, i) => ({
        label: monShort.format(new Date(2000, i, 1)),
        value: v,
        sub: `${i + 1} 月`,
      }));
    }

    const byDate = new Map(stats.days.map((d) => [d.date, d.rounds]));
    const out: Bar[] = [];
    const cur = parseDate(range.start);
    const end = parseDate(range.end);
    const loc = getLocale();
    const narrow = new Intl.DateTimeFormat(loc, { weekday: 'narrow' });
    const dayNum = new Intl.DateTimeFormat(loc, { day: 'numeric' });

    while (cur <= end) {
      const ds = fmtDate(cur);
      let label = '';
      if (period === 'week') label = narrow.format(cur);
      else label = cur.getDate() % 5 === 1 ? dayNum.format(cur) : '';
      out.push({ label, value: byDate.get(ds) ?? 0, sub: ds });
      cur.setDate(cur.getDate() + 1);
    }
    return out;
  });

  /**
   * 统一的柱高基准：始终取**全局最高**，而不是当前周期内的最高值。
   *
   * 否则「1 个番茄」和「17 个番茄」都会被拉满到同一高度，
   * 左右切周期时高度完全没变化，图表失去可比性。
   */
  const localMax = $derived(Math.max(1, ...bars.map((b) => b.value)));
  const globalMax = $derived(Math.max(1, stats?.peak_day_rounds ?? 1));
  /** 柱高换算基准：统一到全局最高值，保证不同周期之间可直接比较。 */
  const scaleMax = $derived(Math.max(localMax, globalMax));
  const hasData = $derived((stats?.rounds ?? 0) > 0);
</script>

<div class="period-view">
  <!-- 周期切换 + 左右翻页 -->
  <div class="nav">
    <div class="segments">
      {#each PERIODS as p}
        <button
          class="segment"
          class:active={period === p.key}
          onclick={() => (period = p.key)}
        >
          {p.label}
        </button>
      {/each}
    </div>

    <div class="pager">
      <button class="pager-btn" onclick={() => shift(-1)} aria-label="上一周期">
        <svg width="14" height="14" viewBox="0 0 14 14" fill="none">
          <polyline
            points="9,2 4,7 9,12"
            stroke="currentColor"
            stroke-width="1.5"
            stroke-linecap="round"
            stroke-linejoin="round"
          />
        </svg>
      </button>
      <button class="pager-title" onclick={goToday} title="回到今天">{title}</button>
      <button class="pager-btn" onclick={() => shift(1)} disabled={atLatest} aria-label="下一周期">
        <svg width="14" height="14" viewBox="0 0 14 14" fill="none">
          <polyline
            points="5,2 10,7 5,12"
            stroke="currentColor"
            stroke-width="1.5"
            stroke-linecap="round"
            stroke-linejoin="round"
          />
        </svg>
      </button>
    </div>
  </div>

  <!-- 概览 -->
  <div class="cards">
    <div class="card">
      <span class="card-label">{m.stats_rounds()}</span>
      <span class="card-value">{stats?.rounds ?? '—'}</span>
    </div>
    <div class="card-divider"></div>
    <div class="card">
      <span class="card-label">{m.stats_focus_time()}</span>
      <span class="card-value">{stats ? fmtMins(stats.focus_mins) : '—'}</span>
    </div>
    <div class="card-divider"></div>
    <div class="card">
      <span class="card-label">{m.stats_completion()}</span>
      <span class="card-value">{rate === null ? '—' : `${rate}%`}</span>
    </div>
  </div>

  <!-- 柱状图 -->
  <div class="chart-section">
    {#if loading}
      <div class="empty"><span>{m.stats_loading()}</span></div>
    {:else if !hasData}
      <div class="empty"><span>该周期没有完成的番茄</span></div>
    {:else}
      <div class="chart-wrap">
        <div class="bars">
          {#each bars as b}
            <div class="bar-col" title={b.sub ? `${b.sub}: ${b.value}` : `${b.value}`}>
              <div
                class="bar"
                class:bar-empty={b.value === 0}
                style="height: {Math.max(2, Math.round((b.value / scaleMax) * 100))}%"
              ></div>
            </div>
          {/each}
        </div>
        <!-- 标签放在柱子区域**之外**的独立一行。
             若把标签塞进每根柱子的列里，标签高度会挤占柱高，
             零值柱的灰色基线就会被顶起来、高低不齐。 -->
        <div class="bar-labels">
          {#each bars as b}
            <span class="bar-label">{b.label}</span>
          {/each}
        </div>
      </div>
      <!-- 明确说明柱高基准，避免「为什么 1 个和 17 个一样高」的困惑 -->
      <p class="chart-note">柱高统一按历史单日最高 {scaleMax} 个番茄换算，便于跨周期比较</p>
    {/if}
  </div>
</div>

<style>
  .period-view {
    display: flex;
    flex-direction: column;
    gap: 18px;
    padding: 20px 24px;
    overflow-y: auto;
    height: 100%;
  }

  /* ── 导航 ─────────────────────────────────────────────── */
  .nav {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    flex-wrap: wrap;
  }

  .segments {
    display: flex;
    gap: 2px;
    padding: 3px;
    border-radius: 9px;
    background: color-mix(in oklch, var(--color-foreground) 6%, var(--color-background));
  }

  .segment {
    background: none;
    border: none;
    cursor: pointer;
    padding: 5px 16px;
    border-radius: 7px;
    font-size: 0.75rem;
    font-weight: 600;
    color: var(--color-foreground-darker);
    transition:
      color 0.15s,
      background 0.15s;
  }

  .segment:hover {
    color: var(--color-foreground);
  }

  .segment.active {
    background: var(--color-focus-round);
    color: var(--color-background);
  }

  .pager {
    display: flex;
    align-items: center;
    gap: 4px;
  }

  .pager-btn {
    background: none;
    border: none;
    cursor: pointer;
    color: var(--color-foreground-darker);
    display: flex;
    align-items: center;
    justify-content: center;
    width: 26px;
    height: 26px;
    border-radius: 6px;
    transition:
      color 0.15s,
      background 0.15s;
  }

  .pager-btn:hover:not(:disabled) {
    color: var(--color-foreground);
    background: color-mix(in oklch, var(--color-foreground) 8%, transparent);
  }

  .pager-btn:disabled {
    opacity: 0.25;
    cursor: default;
  }

  .pager-title {
    background: none;
    border: none;
    cursor: pointer;
    font-size: 0.82rem;
    font-weight: 600;
    color: var(--color-foreground);
    padding: 4px 8px;
    border-radius: 6px;
    min-width: 150px;
    text-align: center;
    transition: background 0.15s;
  }

  .pager-title:hover {
    background: color-mix(in oklch, var(--color-foreground) 8%, transparent);
  }

  /* ── 概览卡片 ─────────────────────────────────────────── */
  .cards {
    display: flex;
    align-items: stretch;
    border-radius: 12px;
    background: color-mix(in oklch, var(--color-foreground) 4%, var(--color-background));
    padding: 14px 0;
  }

  .card {
    flex: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 5px;
  }

  .card-divider {
    width: 1px;
    background: var(--color-separator);
  }

  .card-label {
    font-size: 0.62rem;
    font-weight: 600;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--color-foreground-darker);
  }

  .card-value {
    font-size: 1.35rem;
    font-weight: 700;
    color: var(--color-foreground);
    font-variant-numeric: tabular-nums;
  }

  /* ── 柱状图 ───────────────────────────────────────────── */
  .chart-section {
    flex: 1;
    min-height: 180px;
    display: flex;
    flex-direction: column;
  }

  .chart-wrap {
    flex: 1;
    display: flex;
    flex-direction: column;
    padding: 8px 0 0;
  }

  .bars {
    display: flex;
    align-items: flex-end;
    gap: 2px;
    width: 100%;
    flex: 1;
    min-height: 160px;
  }

  .bar-col {
    flex: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: flex-end;
    height: 100%;
    min-width: 0;
  }

  /* 标签行与柱子行分离，标签高度不再挤占柱高，零值柱基线必然齐平 */
  .bar-labels {
    display: flex;
    gap: 2px;
    width: 100%;
    margin-top: 4px;
  }

  .bar-labels .bar-label {
    flex: 1;
    min-width: 0;
    text-align: center;
    overflow: hidden;
  }

  .bar {
    width: 100%;
    max-width: 26px;
    border-radius: 3px 3px 1px 1px;
    background: var(--color-focus-round);
    transition: height 0.2s ease;
  }

  .bar-empty {
    /* 零值柱只保留一条极淡的基线，不再是一大块灰色，避免被误读成「有数据」 */
    background: color-mix(in oklch, var(--color-foreground) 6%, var(--color-background));
  }

  .chart-note {
    margin: 6px 0 0;
    font-size: 0.62rem;
    color: var(--color-foreground-darker);
    text-align: center;
    opacity: 0.75;
  }

  .bar-label {
    font-size: 0.55rem;
    color: var(--color-foreground-darker);
    white-space: nowrap;
    height: 12px;
    line-height: 12px;
  }

  .empty {
    flex: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    font-size: 0.78rem;
    color: var(--color-foreground-darker);
  }
</style>
