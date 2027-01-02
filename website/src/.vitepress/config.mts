import { defineConfig } from 'vitepress';

const SITE_URL = 'https://kmpworkmanager.brewkits.dev';

// GitHub's heading ids, so that links such as `page.md#1-setup` work on GitHub and on this site.
const githubSlug = (heading: string): string =>
  heading
    .trim()
    .toLowerCase()
    .replace(/[^\p{L}\p{M}\p{N}\p{Pc}\- ]/gu, '')
    .replace(/ /g, '-');

export default defineConfig({
  title: 'KMP WorkManager',
  description:
    'Background task scheduling for Kotlin Multiplatform over Android WorkManager and iOS BGTaskScheduler — one-off, periodic, exact, and crash-resilient task chains with a zero-Ktor core.',
  lang: 'en-US',
  cleanUrls: true,
  lastUpdated: false,
  ignoreDeadLinks: [/^\/api\//],

  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: '/assets/logo.svg' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'KMP WorkManager · BrewKits' }],
    ['meta', { property: 'og:title', content: 'KMP WorkManager — Background Scheduling for Kotlin Multiplatform' }],
    [
      'meta',
      {
        property: 'og:description',
        content:
          'Unified Android WorkManager 2.10.5 & iOS BGTaskScheduler engine with step-persisted task chains, adaptive time-budget guards, KSP codegen, and a zero-Ktor core.',
      },
    ],
    ['meta', { property: 'og:image', content: `${SITE_URL}/assets/social-preview.png` }],
    ['meta', { property: 'og:image:width', content: '1280' }],
    ['meta', { property: 'og:image:height', content: '640' }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }],
    ['meta', { name: 'twitter:image', content: `${SITE_URL}/assets/social-preview.png` }],
    ['meta', { name: 'theme-color', content: '#7F52FF' }],
  ],

  sitemap: {
    hostname: SITE_URL,
  },

  transformHead({ pageData }) {
    const cleanPath = pageData.relativePath
      .replace(/index\.md$/, '')
      .replace(/\.md$/, '');
    const canonical = `${SITE_URL}/${cleanPath}`;
    return [['link', { rel: 'canonical', href: canonical }]];
  },

  markdown: { anchor: { slugify: githubSlug } },

  themeConfig: {
    logo: '/assets/logo.svg',
    siteTitle: 'KMP WorkManager',

    search: {
      provider: 'local',
    },

    nav: [
      { text: 'Guide', link: '/guide/quickstart', activeMatch: '^/guide/' },
      { text: 'iOS Engine', link: '/guide/IOS_BGTASK_LIMITS' },
      { text: 'Built-in Workers', link: '/guide/BUILTIN_WORKERS_GUIDE' },
      { text: 'API (Dokka)', link: '/api/index.html', target: '_self' },
      {
        text: 'v3.5.4',
        items: [
          { text: 'Changelog', link: '/changelog' },
          { text: 'Release Notes (v3.5.4)', link: '/guide/release-notes/v3.5.4-RELEASE-NOTES' },
          { text: 'Roadmap', link: '/guide/ROADMAP' },
          { text: 'Maven Central', link: 'https://central.sonatype.com/artifact/dev.brewkits/kmpworkmanager' },
          { text: 'klibs.io', link: 'https://klibs.io/project/brewkits/kmpworkmanager' },
        ],
      },
      { text: 'BrewKits ↗', link: 'https://brewkits.dev/libraries/kmpworkmanager' },
    ],

    sidebar: [
      {
        text: 'Getting Started',
        items: [
          { text: 'Quick Start', link: '/guide/quickstart' },
          { text: 'Platform Setup', link: '/guide/platform-setup' },
          { text: 'From Android to iOS', link: '/guide/ios-migration' },
          { text: 'Code Examples', link: '/guide/examples' },
        ],
      },
      {
        text: 'Core Scheduling & API',
        items: [
          { text: 'Task Chains & Recovery', link: '/guide/task-chains' },
          { text: 'Constraints & Triggers', link: '/guide/constraints-triggers' },
          { text: 'API Reference (Guide)', link: '/guide/api-reference' },
          { text: 'KDoc Reference (Dokka)', link: '/api/index.html', target: '_self' },
        ],
      },
      {
        text: 'iOS Engine & App Store',
        items: [
          { text: 'iOS Best Practices', link: '/guide/ios-best-practices' },
          { text: 'BGTask Hard Limits', link: '/guide/IOS_BGTASK_LIMITS' },
          { text: 'Dynamic Task Dispatcher', link: '/guide/ios-dynamic-task-scheduling' },
          { text: 'Background URLSession', link: '/guide/IOS_BACKGROUND_URL_SESSION' },
          { text: 'App Group & Widget Reader', link: '/guide/IOS_APP_GROUP_STORAGE' },
          { text: 'Live Activities & Dynamic Island', link: '/guide/IOS_LIVE_ACTIVITIES' },
          { text: 'Exact Alarm Behavior', link: '/guide/iOS-EXACT-ALARM-GUIDE' },
          { text: 'App Store §2.5.4 Compliance', link: '/guide/APPLE_APP_STORE_REVIEW_GUIDELINES' },
        ],
      },
      {
        text: 'Workers, Android & Security',
        items: [
          { text: 'Built-in Workers (9)', link: '/guide/BUILTIN_WORKERS_GUIDE' },
          { text: 'Android FGS Types', link: '/guide/ANDROID_FGS_GUIDE' },
          { text: 'Security Guide', link: '/guide/SECURITY' },
          { text: 'Threat Model', link: '/guide/THREAT_MODEL' },
        ],
      },
      {
        text: 'Architecture, QA & Operations',
        items: [
          { text: 'System Architecture', link: '/guide/ARCHITECTURE' },
          { text: 'SRE Troubleshooting Runbook', link: '/guide/SRE_RUNBOOK' },
          { text: 'Troubleshooting FAQ', link: '/guide/TROUBLESHOOTING' },
          { text: 'Test Coverage (1,676 Tests)', link: '/guide/COVERAGE' },
          { text: 'Performance Notes', link: '/guide/PERFORMANCE' },
          { text: 'Mutation Testing Notes', link: '/guide/MUTATION-TESTING' },
          { text: 'Roadmap', link: '/guide/ROADMAP' },
        ],
      },
      {
        text: 'Releases & Upgrades',
        collapsed: true,
        items: [
          { text: 'Changelog', link: '/changelog' },
          { text: 'All Release Notes', link: '/guide/release-notes/' },
          { text: 'v3.5.4 Release Notes', link: '/guide/release-notes/v3.5.4-RELEASE-NOTES' },
          { text: 'v3.5.3 Release Notes', link: '/guide/release-notes/v3.5.3-RELEASE-NOTES' },
          { text: 'v3.5.2 Release Notes', link: '/guide/release-notes/v3.5.2-RELEASE-NOTES' },
          { text: 'v3.5.1 Release Notes', link: '/guide/release-notes/v3.5.1-RELEASE-NOTES' },
          { text: 'Migrate to v3.5.0', link: '/guide/MIGRATION_V3.5.0' },
          { text: 'Migrate to v3.3.0 (Koin-free)', link: '/guide/MIGRATION_V3.3.0' },
          { text: 'Migrate to v3.2.0 (Opt-in FGS)', link: '/guide/MIGRATION_V3.2.0' },
          { text: 'Migrate to v3.1.0', link: '/guide/MIGRATION_V3.1.0' },
          { text: 'Migrate to v3.0.0 (Zero-Ktor)', link: '/guide/MIGRATION_V3.0.0' },
          { text: 'Migrate to v2.5.0', link: '/guide/MIGRATION_V2.5.0' },
          { text: 'Migrate to v2.4.0', link: '/guide/MIGRATION_V2.4.0' },
        ],
      },
    ],

    socialLinks: [
      { icon: 'github', link: 'https://github.com/brewkits/kmpworkmanager' },
    ],

    outline: {
      level: [2, 3],
      label: 'On this page',
    },

    footer: {
      message:
        'Part of the <a href="https://brewkits.dev">BrewKits</a> open-source ecosystem · Released under the Apache-2.0 License.',
      copyright: 'Copyright © 2026–2027 BrewKits',
    },
  },
});
