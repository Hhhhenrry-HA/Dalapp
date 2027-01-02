// Type-check once, then publish only the files emitted by this compilation.
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync, mkdirSync, rmSync } from 'node:fs';
import { dirname, relative, resolve, sep } from 'node:path';
import ts from 'typescript';

const root = import.meta.dirname;
const destination = resolve(root, 'dist');
const diagnostics = (issues: readonly ts.Diagnostic[]) => {
  throw new Error(ts.formatDiagnosticsWithColorAndContext(issues, {
    getCanonicalFileName: name => name,
    getCurrentDirectory: () => root,
    getNewLine: () => '\n',
  }));
};
const config = ts.getParsedCommandLineOfConfigFile(resolve(root, 'tsconfig.json'), {}, {
  ...ts.sys, onUnRecoverableConfigFileDiagnostic: issue => diagnostics([issue]),
});
if (!config || config.errors.length) diagnostics(config?.errors ?? []);
if (!config) throw new Error('Missing web compiler configuration');

const assets = new Map<string, string>();
const program = ts.createProgram(config.fileNames, config.options);
const result = program.emit(undefined, (path, data) => {
  const name = relative(destination, path).split(sep).join('/');
  if (!/^(?:[a-z0-9_-]+\/)*[a-z0-9_-]+\.js$/i.test(name)) throw new Error('Unexpected output: ' + name);
  assets.set(name, data);
});
if (result.emitSkipped) diagnostics([...ts.getPreEmitDiagnostics(program), ...result.diagnostics]);
if (!assets.has('app.js')) throw new Error('Missing desktop entry');

const read = (file: string) => readFileSync(resolve(root, 'public', file), 'utf8');
const hash = (bytes: string) => createHash('sha256').update(bytes).digest('hex');
const template = read('index.html');
assets.set('desk.css', read('desk.css'));
const names = [...assets.keys()].sort();
const files = Object.fromEntries(names.map(path => [path, hash(assets.get(path)!)]));
const version = hash(template + JSON.stringify(files));

// No partial build is consumable; the host requires a matching manifest.
rmSync(destination, { force: true, recursive: true });
for (const [name, bytes] of assets) {
  const path = resolve(destination, version, name);
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, bytes);
}
writeFileSync(resolve(destination, 'index.html'), template.replaceAll('@VERSION@', version));
writeFileSync(resolve(destination, 'manifest.json'), JSON.stringify({ version, files }) + '\n');
console.log('Dalapp Web ' + version);
