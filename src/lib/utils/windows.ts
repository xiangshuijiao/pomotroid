// Child window helpers shared by the titlebar and the floating ball.
import { WebviewWindow } from '@tauri-apps/api/webviewWindow';
import { isMac } from './platform';

async function focusOrCreate(label: string, options: Record<string, unknown>) {
  const existing = await WebviewWindow.getByLabel(label);
  if (existing) {
    await existing.show();
    await existing.setFocus();
    return;
  }
  new WebviewWindow(label, options);
}

export async function openSettingsWindow() {
  await focusOrCreate('settings', {
    url: '/settings',
    title: 'Pomotroid — Settings',
    width: 720,
    height: 520,
    // On macOS: native decorations + overlay titlebar for rounded corners and
    // traffic light buttons. On other platforms: custom decorations-free window.
    decorations: isMac,
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    titleBarStyle: isMac ? ('Overlay' as any) : undefined,
    hiddenTitle: isMac ? true : undefined,
    resizable: false,
    visible: false,
  });
}

export async function openStatsWindow() {
  await focusOrCreate('stats', {
    url: '/stats',
    title: 'Pomotroid — Statistics',
    width: 840,
    height: 520,
    decorations: isMac,
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    titleBarStyle: isMac ? ('Overlay' as any) : undefined,
    hiddenTitle: isMac ? true : undefined,
    resizable: false,
    visible: false,
  });
}
