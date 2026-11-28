// Static preview server for the built frontend.
//
// The desktop app needs a signed binary to run on Windows machines with Smart
// App Control enabled. This server lets you exercise the real, unmodified
// frontend (including the floating ball) in a browser by serving `build/` with
// a Tauri IPC mock injected into every page.

import { createServer } from 'node:http';
import { readFile, readdir, stat } from 'node:fs/promises';
import { extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(new URL('.', import.meta.url));
const repoRoot = resolve(here, '..', '..');
const buildDir = join(repoRoot, 'build');
const themesDir = join(repoRoot, 'static', 'themes');

const port = Number(process.env.PORT ?? 4321);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.woff2': 'font/woff2',
  '.mp3': 'audio/mpeg',
  '.ico': 'image/x-icon',
};

const MOCK_TAG = '<script src="/preview/mock.js"></script>';

async function readThemeList() {
  const files = (await readdir(themesDir)).filter((f) => f.endsWith('.json'));
  const themes = [];
  for (const file of files) {
    const theme = JSON.parse(await readFile(join(themesDir, file), 'utf8'));
    themes.push({ name: theme.name, colors: theme.colors, is_custom: false });
  }
  return themes.sort((a, b) => a.name.localeCompare(b.name));
}

async function isFile(path) {
  try {
    return (await stat(path)).isFile();
  } catch {
    return false;
  }
}

function injectMock(html) {
  return html.includes(MOCK_TAG) ? html : html.replace('</head>', `${MOCK_TAG}</head>`);
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url ?? '/', `http://${req.headers.host ?? 'localhost'}`);
  const pathname = decodeURIComponent(url.pathname);

  const send = (status, body, type) => {
    res.writeHead(status, { 'content-type': type, 'cache-control': 'no-store' });
    res.end(body);
  };

  try {
    if (pathname === '/preview/themes.json') {
      return send(200, JSON.stringify(await readThemeList()), MIME['.json']);
    }

    if (pathname === '/preview/mock.js') {
      return send(200, await readFile(join(here, 'mock.js')), MIME['.js']);
    }

    // The launcher lives at /preview/; app routes are served from the root so
    // that SvelteKit's router sees the paths it expects (/floating, /settings).
    if (pathname === '/preview' || pathname === '/preview/') {
      return send(200, await readFile(join(here, 'public', 'index.html')), MIME['.html']);
    }

    if (extname(pathname)) {
      const file = join(buildDir, normalize(pathname));
      if (file.startsWith(buildDir) && (await isFile(file))) {
        return send(200, await readFile(file), MIME[extname(file)] ?? 'application/octet-stream');
      }
    }

    // Every other route is a SPA entry point: serve index.html with the mock.
    const index = join(buildDir, 'index.html');
    if (!(await isFile(index))) {
      return send(
        500,
        'build/index.html not found. Run `npm run build` first, then restart this server.',
        'text/plain; charset=utf-8'
      );
    }
    return send(200, injectMock(await readFile(index, 'utf8')), MIME['.html']);
  } catch (error) {
    return send(500, `Preview server error: ${error}`, 'text/plain; charset=utf-8');
  }
});

server.listen(port, '127.0.0.1', () => {
  console.log(`Pomotroid preview running at http://127.0.0.1:${port}/preview/`);
  console.log(`Serving built frontend from ${buildDir}`);
});
