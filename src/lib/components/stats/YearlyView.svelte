<script lang="ts">
  import type { HeatmapStats, HeatmapEntry } from '$lib/types';
  import * as m from '$paraglide/messages.js';
  import { getLocale } from '$paraglide/runtime.js';

  let {
    heatmap,
    year = $bindable(new Date().getFullYear()),
    hideNav = false,
  }: { heatmap: HeatmapStats | null; year?: number; hideNav?: boolean } = $props();

  // Heatmap grid constants
  const CELL = 11;
  const GAP = 2;
  const STRIDE = CELL + GAP;
  const DAYS = 7;
  const GRID_H = DAYS * STRIDE - GAP; // 89px

  // Locale-aware month and day-of-week names — reactive to app language setting
  const monthFmt = $derived(new Intl.DateTimeFormat(getLocale(), { month: 'short' }));
  const dowFmt = $derived(new Intl.DateTimeFormat(getLocale(), { weekday: 'short' }));
  const MONTH_NAMES: string[] = $derived(
    Array.from({ length: 12 }, (_, i) => monthFmt.format(new Date(2000, i, 1)))
  );
  // Row labels: Mon (row 0), Wed (row 2), Fri (row 4) — 周一为第一行
  const ROW_LABELS: Record<number, string> = $derived({
    0: dowFmt.format(new Date(2000, 0, 3)), // Monday
    2: dowFmt.format(new Date(2000, 0, 5)), // Wednesday
    4: dowFmt.format(new Date(2000, 0, 7)), // Friday
  });

  // Year navigation state
  const currentYear = new Date().getFullYear();
  let selectedYear = $derived(year);

  // Earliest year with recorded sessions (determines how far back the user can navigate)
  const firstYear = $derived.by(() => {
    if (!heatmap || heatmap.entries.length === 0) return currentYear;
    const y = Number(heatmap.entries[0].date.slice(0, 4));
    return Number.isFinite(y) ? y : currentYear;
  });

  /**
   * 允许回看到的最早年份。
   *
   * 若只有今年的数据，`firstYear === currentYear`，两个箭头都会被禁用
   * （用户反馈的「左右箭头点了根本没反应」）。因此至少保留 1 年回看窗口，
   * 又不至于让用户翻到一堆永远空白的年份。
   */
  const minYear = $derived(Math.min(firstYear, currentYear - 1));

  interface GridCell {
    date: string;
    count: number;
    level: 0 | 1 | 2 | 3;
    dimmed: boolean; // future or out-of-year
  }

  interface MonthLabel {
    x: number;
    label: string;
  }

  function buildGridForYear(
    year: number,
    entries: HeatmapEntry[]
  ): { grid: GridCell[][]; months: MonthLabel[]; weekCount: number } {
    const byDate = new Map(entries.map((e) => [e.date, e.count]));

    const today = new Date();
    today.setHours(0, 0, 0, 0);

    // Grid start: Monday on or before Jan 1 of the selected year
    const jan1 = new Date(year, 0, 1);
    const gridStart = new Date(jan1);
    // getDay(): 0=Sun … 6=Sat. 转成「周一为 0」的偏移量。
    const jan1Offset = (jan1.getDay() + 6) % 7;
    gridStart.setDate(jan1.getDate() - jan1Offset);

    // Grid end: Sunday on or after Dec 31 of the selected year
    const dec31 = new Date(year, 11, 31);
    const gridEnd = new Date(dec31);
    const dec31Offset = (dec31.getDay() + 6) % 7;
    gridEnd.setDate(dec31.getDate() + (6 - dec31Offset));

    const msPerWeek = 7 * 24 * 60 * 60 * 1000;
    const weekCount = Math.round((gridEnd.getTime() - gridStart.getTime()) / msPerWeek) + 1;

    const grid: GridCell[][] = [];
    const months: MonthLabel[] = [];

    for (let w = 0; w < weekCount; w++) {
      const col: GridCell[] = [];
      for (let d = 0; d < DAYS; d++) {
        const dt = new Date(gridStart);
        dt.setDate(gridStart.getDate() + w * DAYS + d);
        const dateStr = fmtDate(dt);
        const count = byDate.get(dateStr) ?? 0;
        const dimmed = dt > today || dt.getFullYear() !== year;
        const level = dimmed || count === 0 ? 0 : count <= 3 ? 1 : count <= 7 ? 2 : 3;
        col.push({ date: dateStr, count, level: level as 0 | 1 | 2 | 3, dimmed });
      }
      grid.push(col);
    }

    // 月份标签：按「该月 1 号所在的那一列」定位。
    //
    // 旧实现用「该周周一所属月份」判断，周一落在上月时整月标签会右移一整列，
    // 1 号是周日时更会错位一周 —— 这就是「横坐标月份对不上图」的根因。
    //
    // 列号必须用 floor 而不是 round：1 号通常落在某周的中间，
    // round 会把它推到下一列（如 2024-03-01 属于第 8 列，round 却给 9）。
    // 天数差用 UTC 归一化，避免夏令时让毫秒差不是整天的倍数。
    for (let mo = 0; mo < 12; mo++) {
      const first = new Date(year, mo, 1);
      const days = Math.round(
        (Date.UTC(first.getFullYear(), first.getMonth(), first.getDate()) -
          Date.UTC(gridStart.getFullYear(), gridStart.getMonth(), gridStart.getDate())) /
          86_400_000
      );
      const weekIdx = Math.floor(days / DAYS);
      if (weekIdx < 0 || weekIdx >= weekCount) continue;
      months.push({ x: weekIdx * STRIDE, label: MONTH_NAMES[mo] });
    }

    return { grid, months, weekCount };
  }

  function fmtDate(d: Date): string {
    return [
      d.getFullYear(),
      String(d.getMonth() + 1).padStart(2, '0'),
      String(d.getDate()).padStart(2, '0'),
    ].join('-');
  }

  function fmtHours(h: number): string {
    return h >= 1000 ? `${(h / 1000).toFixed(1)}k` : String(h);
  }

  const LEVEL_FILL = ['var(--heat-0)', 'var(--heat-1)', 'var(--heat-2)', 'var(--heat-3)'] as const;

  // Tooltip — viewport-fixed so it escapes SVG/overflow clipping.
  let tooltip = $state<{ x: number; y: number; text: string } | null>(null);
  let tooltipEl = $state<HTMLDivElement | undefined>(undefined);

  function showTooltip(event: MouseEvent, cell: GridCell) {
    if (cell.dimmed) {
      tooltip = null;
      return;
    }
    const cellRect = (event.currentTarget as SVGRectElement).getBoundingClientRect();
    const text =
      cell.count === 0
        ? `${cell.date}: ${m.stats_no_sessions_today().toLowerCase()}`
        : `${cell.date}: ${cell.count} ${cell.count === 1 ? m.stats_rounds().toLowerCase().replace(/s$/, '') : m.stats_rounds().toLowerCase()}`;
    tooltip = { x: cellRect.left + CELL / 2, y: cellRect.top - 8, text };
  }

  const { grid, months, weekCount } = $derived.by(() => {
    if (!heatmap) return { grid: [] as GridCell[][], months: [] as MonthLabel[], weekCount: 52 };
    return buildGridForYear(selectedYear, heatmap.entries);
  });

  const GRID_W = $derived(weekCount * STRIDE - GAP);
  const LEFT_OFFSET = 28;
  const MONTH_LABEL_H = 16;
  const SVG_W = $derived(LEFT_OFFSET + GRID_W);
  const SVG_H = MONTH_LABEL_H + GRID_H;

  const hasData = $derived(heatmap !== null && heatmap.total_rounds > 0);
</script>

<!-- Intensity scale CSS variables -->
<svelte:head>
  <style>
    :root {
      --heat-0: color-mix(in oklch, var(--color-foreground) 6%, var(--color-background));
      --heat-1: color-mix(in oklch, var(--color-focus-round) 28%, var(--color-background));
      --heat-2: color-mix(in oklch, var(--color-focus-round) 60%, var(--color-background));
      --heat-3: var(--color-focus-round);
    }
  </style>
</svelte:head>

<div class="view">
  {#if heatmap === null}
    <div class="loading"><span>{m.stats_loading()}</span></div>
  {:else}
    <!-- Heatmap section -->
    <div class="heatmap-section">
      <div class="heatmap-wrap">
        <!-- Year navigation -->
        {#if !hideNav}
          <div class="year-nav">
            <button
              class="year-btn"
              onclick={() => {
                year -= 1;
                tooltip = null;
              }}
              disabled={selectedYear <= minYear}
              aria-label={m.stats_prev_year()}
            >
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
            <span class="year-label">{selectedYear}</span>
            <button
              class="year-btn"
              onclick={() => {
                year += 1;
                tooltip = null;
              }}
              disabled={selectedYear >= currentYear}
              aria-label={m.stats_next_year()}
            >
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
        {/if}

        <!-- Heatmap SVG -->
        <svg
          width={SVG_W}
          height={SVG_H}
          viewBox="0 0 {SVG_W} {SVG_H}"
          class="heatmap-svg"
          onmouseleave={() => {
            tooltip = null;
          }}
          role="img"
          aria-label="Annual activity heatmap"
        >
          <!-- Month labels -->
          {#each months as mo}
            <text x={LEFT_OFFSET + mo.x} y={10} class="month-label">{mo.label}</text>
          {/each}

          <!-- Day-of-week labels -->
          {#each Object.entries(ROW_LABELS) as [rowIdx, rowLabel]}
            <text
              x={LEFT_OFFSET - 4}
              y={MONTH_LABEL_H + Number(rowIdx) * STRIDE + CELL / 2 + 4}
              text-anchor="end"
              class="dow-label">{rowLabel}</text
            >
          {/each}

          <!-- Grid cells -->
          {#each grid as col, w}
            {#each col as cell, d}
              {@const cx = LEFT_OFFSET + w * STRIDE}
              {@const cy = MONTH_LABEL_H + d * STRIDE}
              <rect
                x={cx}
                y={cy}
                width={CELL}
                height={CELL}
                rx="2"
                style="fill: {LEVEL_FILL[cell.level]}"
                class="cell"
                class:cell-dimmed={cell.dimmed}
                role="img"
                aria-label="{cell.date}: {cell.count} {m.stats_rounds().toLowerCase()}"
                onmouseenter={(e) => showTooltip(e, cell)}
                onmouseleave={() => {
                  tooltip = null;
                }}
              />
            {/each}
          {/each}
        </svg>

        <!-- Cell tooltip (HTML so it matches Tooltip.svelte style and escapes SVG clipping) -->
        {#if tooltip}
          {@const pad = 8}
          {@const w = tooltipEl?.offsetWidth ?? 0}
          {@const rawLeft = tooltip.x - w / 2}
          {@const left = Math.max(pad, Math.min(rawLeft, window.innerWidth - w - pad))}
          {@const arrowLeft = tooltip.x - left}
          <div
            bind:this={tooltipEl}
            class="cell-tooltip"
            style="top:{tooltip.y}px;left:{left}px;--arrow-left:{arrowLeft}px"
          >
            {tooltip.text}
          </div>
        {/if}

        <!-- Legend -->
        <div class="legend">
          <span class="legend-label">{m.stats_legend_less()}</span>
          {#each [0, 1, 2, 3] as lvl}
            <div class="legend-cell" style="background: {LEVEL_FILL[lvl]}"></div>
          {/each}
          <span class="legend-label">{m.stats_legend_more()}</span>
        </div>
      </div>
    </div>

    <!-- Lifetime totals -->
    <div class="totals">
      <div class="total-card" style="--delay: 0ms">
        <span class="total-label">{m.stats_total_rounds()}</span>
        <span class="total-value">{heatmap.total_rounds.toLocaleString()}</span>
      </div>
      <div class="total-divider"></div>
      <div class="total-card" style="--delay: 60ms">
        <span class="total-label">{m.stats_focus_hours()}</span>
        <span class="total-value">{fmtHours(heatmap.total_hours)}</span>
      </div>
      <div class="total-divider"></div>
      <div class="total-card" style="--delay: 120ms">
        <span class="total-label">{m.stats_best_streak()}</span>
        <span class="total-value">
          {heatmap.longest_streak > 0 ? heatmap.longest_streak : '—'}
          {#if heatmap.longest_streak > 0}
            <span class="total-unit">{m.stats_days()}</span>
          {/if}
        </span>
      </div>
    </div>

    {#if !hasData}
      <div class="empty-overlay"><span>{m.stats_empty_history()}</span></div>
    {/if}
  {/if}
</div>

<style>
  .view {
    display: flex;
    flex-direction: column;
    height: 100%;
    position: relative;
    animation: app-fade-in 0.2s ease;
  }

  .loading {
    flex: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    color: var(--color-foreground-darker);
    font-size: 0.85rem;
    opacity: 0.7;
  }

  /* ── Heatmap ──────────────────────────────────────────────── */
  .heatmap-section {
    flex: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 16px 24px 8px;
    overflow: hidden;
  }

  .heatmap-wrap {
    display: flex;
    flex-direction: column;
    gap: 8px;
    align-items: flex-start;
    /* 窗口变窄时允许横向滚动，避免右侧月份/格子被裁掉 */
    max-width: 100%;
    overflow-x: auto;
    overflow-y: hidden;
    padding-bottom: 4px;
  }

  /* ── Year navigation ─────────────────────────────────────── */
  .year-nav {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-left: 28px; /* align with heatmap grid left edge */
  }

  .year-label {
    font-size: 0.82rem;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
    letter-spacing: 0.04em;
    color: var(--color-foreground-darker);
    min-width: 3.2em;
    text-align: center;
  }

  .year-btn {
    background: none;
    border: none;
    cursor: pointer;
    color: var(--color-foreground-darker);
    display: flex;
    align-items: center;
    justify-content: center;
    width: 24px;
    height: 24px;
    border-radius: 4px;
    transition:
      color 0.15s,
      background 0.15s;
    padding: 0;
  }

  .year-btn:hover:not(:disabled) {
    color: var(--color-foreground);
    background: var(--color-hover);
  }

  .year-btn:disabled {
    opacity: 0.3;
    cursor: default;
  }

  /* ── Heatmap SVG ─────────────────────────────────────────── */
  .heatmap-svg {
    display: block;
    overflow: visible;
  }

  .cell {
    cursor: default;
    transition: opacity 0.1s;
  }

  .cell:hover:not(.cell-dimmed) {
    opacity: 0.75;
  }

  .cell-dimmed {
    opacity: 0.3;
  }

  .month-label {
    fill: var(--color-foreground-darker);
    font-size: 9px;
    font-weight: 500;
    letter-spacing: 0.03em;
    cursor: default;
  }

  .dow-label {
    fill: var(--color-foreground-darker);
    font-size: 8px;
    letter-spacing: 0.02em;
    cursor: default;
  }

  .cell-tooltip {
    --tooltip-bg: var(
      --color-background-light,
      color-mix(in oklch, var(--color-foreground) 10%, var(--color-background))
    );
    position: fixed;
    transform: translateY(-100%);
    background: var(--tooltip-bg);
    color: var(--color-foreground);
    font-size: 0.72rem;
    line-height: 1.4;
    padding: 5px 9px;
    border-radius: 4px;
    width: max-content;
    max-width: 240px;
    white-space: normal;
    pointer-events: none;
    z-index: 9999;
    box-shadow: 0 2px 8px color-mix(in oklch, black 30%, transparent);
    border: 1px solid color-mix(in oklch, var(--color-foreground) 12%, transparent);
  }

  .cell-tooltip::after {
    content: '';
    position: absolute;
    top: 100%;
    left: var(--arrow-left, 50%);
    transform: translateX(-50%);
    border: 5px solid transparent;
    border-top-color: var(--tooltip-bg);
  }

  /* ── Legend ──────────────────────────────────────────────── */
  .legend {
    display: flex;
    align-items: center;
    gap: 3px;
    margin-left: 28px;
  }

  .legend-label {
    font-size: 9px;
    color: var(--color-foreground-darker);
    padding: 0 3px;
  }

  .legend-cell {
    width: 11px;
    height: 11px;
    border-radius: 2px;
  }

  /* ── Lifetime totals ─────────────────────────────────────── */
  .totals {
    display: flex;
    align-items: stretch;
    border-top: 1px solid var(--color-separator);
    flex-shrink: 0;
  }

  .total-card {
    flex: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 4px;
    padding: 18px 24px;
    animation: card-rise 0.35s cubic-bezier(0.22, 1, 0.36, 1) both;
    animation-delay: var(--delay, 0ms);
  }

  @keyframes card-rise {
    from {
      opacity: 0;
      transform: translateY(6px);
    }
    to {
      opacity: 1;
      transform: translateY(0);
    }
  }

  .total-label {
    font-size: 0.62rem;
    font-weight: 600;
    letter-spacing: 0.1em;
    text-transform: uppercase;
    color: var(--color-foreground-darker);
  }

  .total-value {
    font-size: 1.8rem;
    font-weight: 700;
    font-variant-numeric: tabular-nums;
    letter-spacing: -0.02em;
    color: var(--color-foreground);
    line-height: 1;
    display: flex;
    align-items: baseline;
    gap: 4px;
  }

  .total-unit {
    font-size: 0.85rem;
    font-weight: 400;
    color: var(--color-foreground-darker);
  }

  .total-divider {
    width: 1px;
    background: var(--color-separator);
    align-self: stretch;
    margin: 10px 0;
  }

  /* ── Empty overlay ───────────────────────────────────────── */
  .empty-overlay {
    position: absolute;
    inset: 40px 0 80px 0;
    display: flex;
    align-items: center;
    justify-content: center;
    color: var(--color-foreground-darker);
    font-size: 0.82rem;
    font-style: italic;
    opacity: 0.65;
    pointer-events: none;
  }
</style>
