<script lang="ts">
  import { onMount } from 'svelte';
  import { error as logError } from '@tauri-apps/plugin-log';
  import { getTempoConfig, setTempoConfig, clearTempoSubmission, type TempoConfig } from '$lib/ipc';
  import * as m from '$paraglide/messages.js';
  import SettingsToggle from '../SettingsToggle.svelte';

  let config = $state<TempoConfig>({
    enabled: false,
    require_success: false,
    account_id: '',
    jira_url: '',
    jira_email: '',
    token: '',
    jira_token: '',
  });
  let hasToken = $state(false);
  let hasJiraToken = $state(false);
  let pending = $state(false);
  let busy = $state(true);
  let status = $state('');
  let verified = $state(false);

  async function load() {
    const view = await getTempoConfig();
    config = {
      enabled: view.enabled,
      require_success: view.require_success,
      account_id: view.account_id,
      jira_url: view.jira_url,
      jira_email: view.jira_email,
      token: '',
      jira_token: '',
    };
    hasToken = view.has_token;
    hasJiraToken = view.has_jira_token;
    pending = view.pending_submission;
  }
  async function run(action: () => Promise<void>) {
    busy = true;
    status = '';
    try {
      await action();
      await load();
      status = m.tempo_saved();
    } catch (e) {
      status = String(e);
      await logError(`[tempo] configuration operation failed: ${e}`);
    } finally {
      busy = false;
    }
  }
  onMount(() => {
    void run(load);
  });
</script>

<section class="section">
  <div class="group-heading">Jira / Tempo</div>
  <SettingsToggle
    label={m.tempo_enabled()}
    checked={config.enabled}
    disabled={busy}
    onclick={() => {
      config.enabled = !config.enabled;
    }}
  />
  <SettingsToggle
    label={m.tempo_strict()}
    checked={config.require_success}
    disabled={busy}
    onclick={() => {
      config.require_success = !config.require_success;
    }}
  />
  <p class="note">{m.tempo_hint()}</p>
  <form
    onsubmit={(event) => {
      event.preventDefault();
      void run(() => setTempoConfig(config));
    }}
  >
    <fieldset class="fields" disabled={busy}>
      <label class="field"
        >Tempo Token<input
          type="password"
          bind:value={config.token}
          autocomplete="new-password"
          placeholder={hasToken ? m.tempo_secret_saved() : ''}
        /></label
      >
      <label class="field"
        >Jira URL<input
          type="url"
          bind:value={config.jira_url}
          placeholder="https://example.atlassian.net"
        /></label
      >
      <label class="field">Jira Email<input type="email" bind:value={config.jira_email} /></label>
      <label class="field"
        >Jira API Token<input
          type="password"
          bind:value={config.jira_token}
          autocomplete="new-password"
          placeholder={hasJiraToken ? m.tempo_secret_saved() : ''}
        /></label
      >
      <button class="action primary" type="submit">{m.tempo_save()}</button>
    </fieldset>
  </form>
  {#if pending}
    <p class="note" role="alert">{m.tempo_pending_hint()}</p>
    <SettingsToggle
      label={m.tempo_verified()}
      checked={verified}
      disabled={busy}
      onclick={() => {
        verified = !verified;
      }}
    />
    <button
      class="action clear"
      disabled={busy || !verified}
      onclick={() => run(clearTempoSubmission)}>{m.tempo_clear_lock()}</button
    >
  {/if}
  {#if status}<p class="note" role="status">{status}</p>{/if}
</section>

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
    padding: 16px 20px 6px;
  }
  .fields {
    border: none;
    padding: 4px 20px 16px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .field {
    display: flex;
    align-items: center;
    gap: 12px;
    font-size: 0.82rem;
    color: var(--color-foreground);
  }
  .field input {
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
  .field input:focus {
    outline: none;
    border-color: var(--color-focus-round);
  }
  .action {
    padding: 8px 12px;
    border-radius: 8px;
    border: 1px solid var(--color-separator);
    background: color-mix(in oklch, var(--color-foreground) 6%, transparent);
    color: var(--color-foreground);
    font-size: 0.8rem;
    cursor: pointer;
  }
  .action:hover:not(:disabled) {
    filter: brightness(1.1);
  }
  .action:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .primary {
    background: var(--color-focus-round);
    border-color: var(--color-focus-round);
    color: white;
  }
  .clear {
    margin: 10px 20px;
  }
  .note {
    margin: 8px 20px;
    font-size: 0.72rem;
    line-height: 1.6;
    color: var(--color-foreground-darker, var(--color-foreground));
  }
</style>
