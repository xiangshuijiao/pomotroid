<script lang="ts">
  import { onMount } from 'svelte';
  import { error as logError } from '@tauri-apps/plugin-log';
  import {
    getFocusTask,
    confirmFocusTask,
    cancelFocusTask,
    onFocusTaskRequired,
    searchMyJiraIssues,
    type JiraIssue,
    type FocusTaskSnapshot,
  } from '$lib/ipc';
  import * as m from '$paraglide/messages.js';

  let dialog: HTMLDialogElement;
  let task = $state('');
  let issue = $state('');
  let warning = $state('');
  let busy = $state(false);
  let failure = $state('');
  let choices = $state<JiraIssue[]>([]);
  let nextPageToken = $state<string | null>(null);
  let searching = $state(false);
  let searched = $state(false);
  let queryFailure = $state('');
  let queryEpoch = 0;

  function update(state: FocusTaskSnapshot) {
    if (state.required) {
      if (!dialog.open) {
        queryEpoch++;
        choices = [];
        nextPageToken = null;
        searching = false;
        searched = false;
        queryFailure = '';
        warning = '';
        task = state.task;
        issue = state.issue;
        failure = '';
        dialog.showModal();
      }
    } else if (dialog.open) {
      queryEpoch++;
      searching = false;
      dialog.close();
    }
  }

  onMount(() => {
    let disposed = false;
    let unlisten: (() => void) | undefined;
    void (async () => {
      try {
        const cleanup = await onFocusTaskRequired(update);
        if (disposed) {
          cleanup();
          return;
        }
        unlisten = cleanup;
        const state = await getFocusTask();
        if (!disposed) update(state);
      } catch (e) {
        await logError(`[focus] failed to initialize prompt: ${e}`);
      }
    })();
    return () => {
      disposed = true;
      queryEpoch++;
      unlisten?.();
    };
  });

  async function loadIssues(append = false) {
    if (searching || busy) return;
    const epoch = queryEpoch;
    const token = append ? nextPageToken : null;
    searching = true;
    queryFailure = '';
    if (!append) {
      choices = [];
      nextPageToken = null;
      searched = false;
    }
    try {
      const page = await searchMyJiraIssues(token);
      if (epoch !== queryEpoch || !dialog.open) return;
      const seen = new Set(choices.map((choice) => choice.key));
      choices = [
        ...choices,
        ...page.issues.filter((choice) => {
          if (seen.has(choice.key)) return false;
          seen.add(choice.key);
          return true;
        }),
      ];
      nextPageToken = page.next_page_token;
      searched = true;
    } catch (e) {
      if (epoch === queryEpoch && dialog.open) queryFailure = String(e);
      await logError(`[focus] Jira task search failed: ${e}`);
    } finally {
      if (epoch === queryEpoch) searching = false;
    }
  }

  async function submit(event: SubmitEvent) {
    event.preventDefault();
    if (busy || !task.trim() || !issue.trim()) return;
    busy = true;
    failure = '';
    try {
      const result = await confirmFocusTask(task, issue);
      warning = result.warning ?? '';
      dialog.close();
    } catch (e) {
      failure = String(e);
      await logError(`[focus] cannot start focus: ${e}`);
    } finally {
      busy = false;
    }
  }

  async function cancel(event?: Event) {
    event?.preventDefault();
    if (busy) return;
    try {
      await cancelFocusTask();
    } catch (e) {
      failure = String(e);
      await logError(`[focus] cannot cancel prompt: ${e}`);
    }
  }
</script>

<dialog bind:this={dialog} oncancel={cancel} aria-labelledby="focus-task-title">
  <form onsubmit={submit}>
    <h2 id="focus-task-title">{m.focus_task_title()}</h2>
    <p>{m.focus_task_hint()}</p>
    <label for="focus-top1">{m.focus_task_label()}</label>
    <input id="focus-top1" bind:value={task} required disabled={busy} autocomplete="off" />
    <label for="focus-jira">{m.tempo_issue_label()}</label>
    <input
      id="focus-jira"
      bind:value={issue}
      required
      disabled={busy}
      autocomplete="off"
      placeholder="ABC-123 / 123456"
    />
    <div class="jira-picker">
      <button type="button" disabled={busy || searching} onclick={() => loadIssues()}>
        {searching ? m.jira_search_loading() : m.jira_search_mine()}
      </button>
      {#if queryFailure}<p role="alert" class="failure">{queryFailure}</p>{/if}
      {#if choices.length}
        <p class="picker-hint">{m.jira_search_hint()}</p>
        <ul class="jira-choices" aria-label={m.jira_search_mine()}>
          {#each choices as choice (choice.key)}
            <li>
              <button
                type="button"
                class="jira-choice"
                class:selected={issue.trim().toUpperCase() === choice.key}
                aria-pressed={issue.trim().toUpperCase() === choice.key}
                disabled={busy}
                title={choice.summary}
                onclick={() => {
                  issue = choice.key;
                }}
              >
                <span class="choice-heading"
                  ><strong>{choice.key}</strong><span>{choice.status}</span></span
                >
                <span class="choice-summary">{choice.summary}</span>
              </button>
            </li>
          {/each}
        </ul>
      {:else if searched && !nextPageToken && !searching}
        <p class="picker-hint">{m.jira_search_empty()}</p>
      {/if}
      {#if nextPageToken}
        <button type="button" disabled={busy || searching} onclick={() => loadIssues(true)}>
          {m.jira_search_more()}
        </button>
      {/if}
    </div>
    {#if failure}<p role="alert" class="failure">{failure}</p>{/if}
    <div class="actions">
      <button type="button" disabled={busy} onclick={() => cancel()}>{m.focus_task_cancel()}</button
      >
      <button type="submit" disabled={busy || !task.trim() || !issue.trim()}
        >{busy ? m.tempo_submitting() : m.focus_task_start()}</button
      >
    </div>
  </form>
</dialog>
{#if warning}
  <div class="tempo-warning" role="alert">
    <p>{m.tempo_failed_continuing()}: {warning}</p>
    <button
      onclick={() => {
        warning = '';
      }}>{m.focus_task_cancel()}</button
    >
  </div>
{/if}

<style>
  dialog {
    position: fixed;
    inset: 0;
    margin: auto;
    width: min(420px, calc(100vw - 32px));
    height: fit-content;
    max-height: calc(100vh - 32px);
    overflow: auto;
    box-sizing: border-box;
    border: 1px solid var(--color-separator);
    border-radius: 24px;
    padding: 28px;
    background: var(--color-background);
    color: var(--color-foreground);
    box-shadow: 0 24px 80px rgba(0, 0, 0, 0.35);
  }
  dialog::backdrop {
    background: radial-gradient(
      circle at 50% 30%,
      color-mix(in oklch, var(--color-focus-round) 22%, transparent),
      rgba(0, 0, 0, 0.72)
    );
    backdrop-filter: blur(6px);
  }
  h2 {
    margin: 0 0 12px;
    font-size: 1.25rem;
    font-weight: 800;
    color: var(--color-focus-round);
    text-align: center;
  }
  p {
    font-size: 0.82rem;
    line-height: 1.6;
    margin-bottom: 20px;
    opacity: 0.75;
  }
  label {
    display: block;
    margin-bottom: 8px;
    font-size: 0.82rem;
    font-weight: 600;
  }
  input {
    width: 100%;
    box-sizing: border-box;
    padding: 10px 12px;
    border: 1px solid var(--color-separator);
    border-radius: 10px;
    background: color-mix(in oklch, var(--color-foreground) 4%, transparent);
    color: var(--color-foreground);
    font: inherit;
    font-size: 0.85rem;
    margin-bottom: 16px;
  }
  input:focus {
    outline: 2px solid var(--color-focus-round);
    outline-offset: 2px;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: 12px;
    margin-top: 20px;
  }
  button {
    padding: 10px 16px;
    font: inherit;
    font-size: 0.85rem;
    font-weight: 600;
    border: 1px solid var(--color-separator);
    border-radius: 22px;
    background: none;
    color: var(--color-foreground);
    cursor: pointer;
  }
  button[type='submit'] {
    background: var(--color-focus-round);
    border-color: var(--color-focus-round);
    color: var(--color-background);
  }
  button:hover:not(:disabled) {
    filter: brightness(1.1);
  }
  button:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .failure {
    color: var(--color-focus-round);
  }
  .jira-picker {
    display: grid;
    gap: 8px;
  }
  .jira-picker > button {
    justify-self: start;
    padding: 6px 12px;
    font-size: 0.78rem;
  }
  .jira-picker p {
    margin: 0;
  }
  .jira-choices {
    list-style: none;
    display: grid;
    gap: 8px;
    max-height: 220px;
    overflow-y: auto;
  }
  .jira-choice {
    width: 100%;
    border-radius: 10px;
    padding: 10px 12px;
    text-align: left;
    background: color-mix(in oklch, var(--color-foreground) 4%, transparent);
  }
  .jira-choice.selected {
    border-color: var(--color-focus-round);
  }
  .choice-heading {
    display: flex;
    flex-wrap: wrap;
    justify-content: space-between;
    gap: 4px 12px;
    font-size: 0.75rem;
  }
  .choice-heading > span {
    opacity: 0.7;
    font-weight: 400;
  }
  .choice-summary {
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 3;
    line-clamp: 3;
    overflow: hidden;
    margin-top: 6px;
    font-weight: 400;
    line-height: 1.5;
    overflow-wrap: anywhere;
  }
  @media (max-width: 360px), (max-height: 400px) {
    dialog {
      padding: 16px;
    }
    p {
      margin-bottom: 12px;
    }
  }
  .tempo-warning {
    position: fixed;
    inset: 48px 12px auto;
    z-index: 1000;
    padding: 12px;
    border: 1px solid var(--color-focus-round);
    background: var(--color-background);
    color: var(--color-foreground);
  }
</style>
