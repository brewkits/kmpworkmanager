import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const websiteRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(websiteRoot, '..');

const docsSrcDir = path.join(repoRoot, 'docs');
const guideOutDir = path.join(websiteRoot, 'src', 'guide');
const publicOutDir = path.join(websiteRoot, 'src', 'public');
const assetsSrcDir = path.join(repoRoot, 'assets');
const assetsOutDir = path.join(publicOutDir, 'assets');

function resetDir(dir) {
  fs.rmSync(dir, { recursive: true, force: true });
  fs.mkdirSync(dir, { recursive: true });
}

function transformMarkdown(content, isReleaseNotes = false) {
  let out = content;

  if (isReleaseNotes) {
    // From guide/release-notes/*.md -> ../../README.md is site root
    out = out.replace(/\]\(\.\.\/\.\.\/README\.md(#[^)]*)?\)/g, '](/$1)');
    out = out.replace(/\]\(\.\.\/internal\/TEST-COVERAGE\.md(#[^)]*)?\)/g, '](/guide/COVERAGE$1)');
  } else {
    // From guide/*.md -> ../CHANGELOG.md, ../SECURITY.md, ../README.md, ../kmpworker*
    out = out.replace(/\]\(\.\.\/CHANGELOG\.md(#[^)]*)?\)/g, '](/changelog$1)');
    out = out.replace(/\]\(\.\.\/SECURITY\.md(#[^)]*)?\)/g, '](/guide/SECURITY$1)');
    out = out.replace(/\]\(\.\.\/README\.md(#[^)]*)?\)/g, '](/$1)');
    // Design notes are not part of the site.
    out = out.replace(
      /\]\(\.\/(design\/[^)]*)\)/g,
      '](https://github.com/brewkits/kmpworkmanager/blob/main/docs/$1)'
    );
    out = out.replace(
      /\]\(\.\.\/(kmpworker[^)]*)\)/g,
      '](https://github.com/brewkits/kmpworkmanager/blob/main/$1)'
    );
  }

  // Rewrite relative assets/ paths to /assets/
  out = out.replace(/(src|srcset)="(\.\.\/)?assets\//g, '$1="/assets/');

  return out;
}

// 1. Copy public docs/*.md (excluding internal/ and archive/)
resetDir(guideOutDir);
for (const entry of fs.readdirSync(docsSrcDir, { withFileTypes: true })) {
  if (entry.isFile() && entry.name.endsWith('.md')) {
    const raw = fs.readFileSync(path.join(docsSrcDir, entry.name), 'utf8');
    fs.writeFileSync(path.join(guideOutDir, entry.name), transformMarkdown(raw, false));
  }
}

// 2. Copy docs/release-notes/*.md
const rnSrc = path.join(docsSrcDir, 'release-notes');
if (fs.existsSync(rnSrc)) {
  const rnOut = path.join(guideOutDir, 'release-notes');
  fs.mkdirSync(rnOut, { recursive: true });
  const rnFiles = fs
    .readdirSync(rnSrc)
    .filter((f) => f.endsWith('.md'))
    .sort()
    .reverse();

  for (const file of rnFiles) {
    const raw = fs.readFileSync(path.join(rnSrc, file), 'utf8');
    fs.writeFileSync(path.join(rnOut, file), transformMarkdown(raw, true));
  }

  // Generate clean index page for /guide/release-notes/
  const indexLines = [
    '# Release Notes',
    '',
    'Per-version engineering release notes. For the unified chronological history, see the [Changelog](/changelog).',
    '',
    ...rnFiles.map((f) => {
      const label = f.replace(/-RELEASE-NOTES\.md$/, '');
      return `- [${label}](./${f})`;
    }),
    '',
  ];
  fs.writeFileSync(path.join(rnOut, 'index.md'), indexLines.join('\n'));
}

// 3. Copy root CHANGELOG.md -> website/src/changelog.md
const changelogRaw = fs.readFileSync(path.join(repoRoot, 'CHANGELOG.md'), 'utf8');
const changelogFixed = changelogRaw.replace(
  /\]\(docs\/([^)]+)\)/g,
  '](/guide/$1)'
);
fs.writeFileSync(path.join(websiteRoot, 'src', 'changelog.md'), changelogFixed);

// 4. Copy brand/diagram assets + CNAME + .nojekyll
fs.mkdirSync(publicOutDir, { recursive: true });
resetDir(assetsOutDir);
for (const file of fs.readdirSync(assetsSrcDir)) {
  if (file.endsWith('.svg') || file.endsWith('.png') || file.endsWith('.webp')) {
    fs.copyFileSync(path.join(assetsSrcDir, file), path.join(assetsOutDir, file));
  }
}

fs.writeFileSync(path.join(publicOutDir, 'CNAME'), 'kmpworkmanager.brewkits.dev\n');
fs.writeFileSync(path.join(publicOutDir, '.nojekyll'), '');

// 5. If Dokka HTML was already generated into ../build/dokka/html, mount it at public/api/
const dokkaDir = path.join(repoRoot, 'build', 'dokka', 'html');
const apiOutDir = path.join(publicOutDir, 'api');
fs.rmSync(apiOutDir, { recursive: true, force: true });
if (fs.existsSync(dokkaDir)) {
  fs.cpSync(dokkaDir, apiOutDir, { recursive: true });
  console.log('Mounted Dokka V2 HTML reference into public/api/');
} else {
  fs.mkdirSync(apiOutDir, { recursive: true });
  fs.writeFileSync(
    path.join(apiOutDir, 'index.html'),
    '<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="refresh" content="0; url=/guide/api-reference.html"><title>API Reference</title></head><body>Redirecting to <a href="/guide/api-reference.html">API Reference</a>...</body></html>'
  );
}

console.log('Prepared documentation sources for kmpworkmanager.brewkits.dev.');
