import { build } from 'esbuild';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { readFileSync, writeFileSync } from 'node:fs';
const root = dirname(fileURLToPath(import.meta.url));
const output = join(root, '../src/main/resources/static/disposable-wallet.bundle.js');
const result = await build({ absWorkingDir: root, entryPoints: ['src/disposable-wallet.js'], outfile: output,
  bundle: true, platform: 'browser', target: 'es2022', format: 'iife', globalName: 'MandateSandboxWallet', minify: true,
  metafile: true, legalComments: 'eof', banner: { js: '/* Generated from web/src/disposable-wallet.js. Test-funds-only wallet; see disposable-wallet.NOTICES.txt. */' } });
const packages = [...new Set(Object.keys(result.metafile.inputs).map(path => path.match(/(?:^|\/)node_modules\/((?:@[^/]+\/)?[^/]+)/)?.[1]).filter(Boolean))].sort();
const notices = packages.map(name => {
  const folder = join(root, 'node_modules', name);
  const metadata = JSON.parse(readFileSync(join(folder, 'package.json'), 'utf8'));
  const candidates = ['LICENSE', 'LICENSE.txt', 'LICENSE.md', 'LICENSE-MIT'];
  let license;
  for (const file of candidates) { try { license = readFileSync(join(folder, file), 'utf8'); break; } catch {} }
  if (!license) throw new Error('Missing third-party license: ' + name);
  for (const extra of ['NOTICE', 'NOTICE.txt', 'CopyrightNotice.txt']) { try { license += '\n' + readFileSync(join(folder, extra), 'utf8'); } catch {} }
  return name + ' ' + metadata.version + '\n\n' + license.trimEnd();
});
writeFileSync(join(root, '../src/main/resources/static/disposable-wallet.NOTICES.txt'), notices.join('\n\n------------------------------\n\n') + '\n');
