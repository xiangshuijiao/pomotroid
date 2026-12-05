<script lang="ts">
  import { onMount } from 'svelte';
  import { error as logError } from '@tauri-apps/plugin-log';
  import {
    getFocusTask, confirmFocusTask, cancelFocusTask, onFocusTaskRequired,
    type FocusTaskSnapshot,
  } from '$lib/ipc';
  import * as m from '$paraglide/messages.js';

  let dialog: HTMLDialogElement;
  let task = $state('');
  let busy = $state(false);
  let failure = $state('');

  function update(state: FocusTaskSnapshot) {
    if (state.required) {
      if (!dialog.open) {
        task = state.task;
        failure = '';
        dialog.showModal();
      }
    } else if (dialog.open) {
      dialog.close();
    }
  }

  onMount(() => {
    let disposed = false;
    let unlisten: (() => void) | undefined;
    void (async () => {
      try {
        const cleanup = await onFocusTaskRequired(update);
        if (disposed) { cleanup(); return; }
        unlisten = cleanup;
        const state = await getFocusTask();
        if (!disposed) update(state);
      } catch (e) {
        await logError(`[focus] failed to initialize prompt: ${e}`);
      }
    })();
    return () => { disposed = true; unlisten?.(); };
  });

  async function submit(event: SubmitEvent) {
    event.preventDefault();
    if (busy || !task.trim()) return;
    busy = true;
    failure = '';
    try {
      await confirmFocusTask(task);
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
    {#if failure}<p role="alert" class="failure">{failure}</p>{/if}
    <div class="actions">
      <button type="button" disabled={busy} onclick={() => cancel()}>{m.focus_task_cancel()}</button>
      <button type="submit" disabled={busy || !task.trim()}>{m.focus_task_start()}</button>
    </div>
  </form>
</dialog>

<style>
  dialog {
    width: min(420px, calc(100vw - 32px));
    max-height: calc(100vh - 32px);
    box-sizing: border-box;
    border: 1px solid var(--color-foreground);
    border-radius: 16px;
    padding: 24px;
    background: var(--color-background);
    color: var(--color-foreground);
  }
  dialog::backdrop { background: #0009; }
  h2 { margin: 0 0 12px; font-size: 20px; }
  p { font-size: 14px; line-height: 1.5; }
  label { display: block; margin-bottom: 8px; }
  input { width: 100%; box-sizing: border-box; padding: 10px; font: inherit; }
  .actions { display: flex; justify-content: flex-end; gap: 12px; margin-top: 20px; }
  button { padding: 10px 16px; font: inherit; cursor: pointer; }
  button:disabled { opacity: 0.5; cursor: default; }
  .failure { color: var(--color-focus-round); }
</style>
