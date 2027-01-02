# Threat model

What the library defends against, what it leaves to the host app, and which test proves each
claim. Written against v3.5.2. Policy and vulnerability reporting: [SECURITY.md](./SECURITY.md).

**Trusted:** the host app's own code, including its workers, and the operating system.
**Not trusted:** the network, HTTP servers and their redirects, and any URL, file path, task id
or tag that reaches the library from outside the app.

A jailbroken or rooted device, or an attacker already running code inside the app's process, is
out of scope: both can read and change everything the app can.

"—" in the last column means no automated test covers the claim; it comes from reading the code.

## Scheduler

| STRIDE | Threat | Status | Test |
|---|---|---|---|
| Spoofing | Another app fires the exact-alarm receiver | Defended: `DefaultAlarmReceiver` is declared `exported="false"`. A receiver you write yourself needs the same | — |
| Tampering | Another app alters an alarm's `PendingIntent` | Defended: `FLAG_IMMUTABLE` | — |
| Repudiation | No record of what ran | Partial: `getExecutionHistory()` keeps recent results. It is a diagnostic log, not tamper-evident, and old records are pruned | — |
| Info disclosure | Task input readable at rest | **Not defended by the library.** `inputJson` is stored as plain text; see [Secrets](#secrets-in-task-input) | — |
| Denial of service | A chain that crashes the app every time it runs | iOS: abandoned after 5 crashes without a completed step | `V350BugFixesIosTest` |
| Denial of service | Unbounded queue growth | iOS: refused above 1,000 entries. Android: WorkManager's limits | `V250ReplaceChainMutexRaceTest` |
| Elevation | A worker does something harmful | **Not defended.** Workers are app code and run with all of the app's rights | — |

## Persistence

| STRIDE | Threat | Status | Test |
|---|---|---|---|
| Tampering | A task or chain id such as `../../x` escapes the storage directory (iOS) | Defended: ids are encoded into a single file name | `StorageSecurityTest`, `V331PathTraversalTest` |
| Tampering | Two different ids share one file | Defended: the encoding is reversible | `V331PathTraversalTest` |
| Tampering | Queue file damaged by a crash or disk error (iOS) | Detected with CRC32; a damaged record is skipped, all others are kept. CRC32 is **not** protection against deliberate changes | `AppendOnlyQueueCrcCorruptionTest`, `QueueCorruptionTest` |
| Info disclosure | Files read from a locked device (iOS) | Encrypted until the first unlock after a restart, and readable by the app from then on, because background tasks have to run while the device is locked | — |
| Info disclosure | Another app of the same team reads the App Group container (iOS) | **Not defended.** Everything in the container, including `inputJson`, is readable **and writable** by every app and extension with that entitlement | — |
| Tampering | An extension corrupts the app's state (iOS) | Avoided by using `IosSharedTaskReader`, which never writes. Nothing stops an extension from writing by other means | `V351SharedTaskReaderTest` |
| Denial of service | Running the scheduler in two processes on one container | **Not supported and not detected** — see [IOS_APP_GROUP_STORAGE.md](./IOS_APP_GROUP_STORAGE.md) | — |

## HTTP workers

"HTTP workers" are those in `kmpworkmanager-http`. "Background transfers" are the iOS
`IosBackgroundDownloadWorker` and `IosBackgroundUploadWorker`, which hand the work to the system.

| STRIDE | Threat | Status | Test |
|---|---|---|---|
| Spoofing | A server with a certificate from a compromised or rogue CA | Optional: `HttpClientProvider.configurePinning()`, in addition to normal validation. Since 3.5.2 it covers background transfers | `TlsPinningTest`, `TlsPinningSpkiTest`, `V351BackgroundTrustGateTest` |
| Spoofing | A pinned background transfer continues after a relaunch without pins | Defended: rejected | `V351BackgroundTrustGateTest` |
| Tampering | Requests altered on the way, or forged | Optional: `hmacSigning`. File uploads cannot sign the body, so there the signature covers the URL only | `HmacRequestSigningTest`, `V351RequestAuthTest` |
| Tampering | A captured signed request is sent again | **Server's job:** set `includeTimestamp` and reject old timestamps there | — |
| Tampering | A file path such as `../../x` or `/etc/…` | Defended for obvious patterns by `validateFilePath`. It does not confine paths to one directory; the OS sandbox does that | `SecurityValidatorTest` |
| Info disclosure | SSRF: a URL pointing at localhost, a private range or cloud metadata | Defended, including encoded and IPv6 forms | `SecurityValidatorTest`, `SecurityValidatorPropertyTest` |
| Info disclosure | SSRF through a redirect | HTTP workers: every hop is checked. **Background transfers: not defended** — iOS follows redirects itself, without asking the app | `SecureRedirectFollowingTest` |
| Info disclosure | SSRF through DNS: a public name that resolves to a private address, including DNS rebinding | **Not defended.** Only the text of the URL is checked, not the address it resolves to | — |
| Info disclosure | Credentials sent to another host by a redirect | HTTP workers: at another origin, `http` instead of `https` included, only known harmless headers are sent. Background transfers: up to iOS | `SecureRedirectFollowingTest` |
| Info disclosure | Credentials in a URL reaching logs or history | Query strings and `user:password@` are redacted. **Background transfers up to 3.5.2: not redacted** — the whole URL is logged at `INFO`. For presigned URLs, set `logLevel` to `WARN` there | `BugFixes_v238_ReviewTest`, `V350BugFixesTest`, `V353BackgroundSessionTest` |
| Info disclosure | Plain-text `http://` | **Allowed by the library.** Block it with App Transport Security (iOS) or Network Security Config (Android) | — |
| Denial of service | An endless response body | Defended for HTTP workers by size limits. Background transfers have no limit | — |

## Secrets in task input

Task input has to survive a restart, so it is written to disk: by WorkManager in its database (and
large input in `noBackupFilesDir`, the input of exact alarms in `SharedPreferences`) on Android, and as JSON files on iOS. That includes what built-in
workers take in their config: `hmacSigning.secretKey`, tokens in `headers`, and the
`tokenRefresh` body.

The app sandbox is the only protection. If that is not enough for a given secret:

- Write your own worker that reads the secret from Keystore or Keychain when it runs, and pass
  only an identifier in `inputJson`.
- Prefer short-lived tokens over long-lived keys.
- With `appGroupIdentifier`, assume every app and extension in the group can read the input.

## What the host app should do

1. Do not build URLs, file paths or worker names from untrusted input. The library's checks are a
   second line of defence.
2. For a URL whose host the user controls, resolve and check the address yourself, or send the
   request through a proxy that does.
3. Block plain-text HTTP at platform level.
4. Configure pins on every launch, before `IosBackgroundUrlSessionManager.handleBackgroundEvents`.
