# Security Policy

## Supported Versions

Security updates are provided for the latest minor version. We recommend always using the latest stable release.

| Version | Supported | Status |
|---------|-----------|--------|
| 3.5.x   | ✅ Yes    | Current |
| 3.4.x   | ⚠️ Limited | Critical fixes only |
| < 3.4.0 | ❌ No      | Upgrade required |

---

## Reporting a Vulnerability

**Please do not report security vulnerabilities via public GitHub issues.**

### How to Report

Use [GitHub Security Advisories](https://github.com/brewkits/kmpworkmanager/security/advisories/new) — go to the repo's **Security** tab → **Report a vulnerability**. This opens a private advisory visible only to maintainers until a fix is ready.

Include:
- Clear description of the vulnerability
- Steps to reproduce (code snippets, POC)
- Potential impact assessment
- Your preferred disclosure timeline

### Response Process

1. **Acknowledgment**: Within 48 hours
2. **Investigation**: Security assessment (1-5 days)
3. **Fix Development**: Priority patch release
4. **Disclosure**: Security advisory after fix is deployed

We credit security researchers unless they prefer anonymity.

---

## Security Features (v2.3.1+)

What is and is not defended, with the test behind each claim: [THREAT_MODEL.md](./THREAT_MODEL.md).

### 🛡️ SSRF Protection

All built-in network workers (`HttpRequestWorker`, `HttpDownloadWorker`, `ParallelHttpDownloadWorker`, `HttpUploadWorker`, `ParallelHttpUploadWorker`, `HttpSyncWorker`, `IosBackgroundDownloadWorker`, `IosBackgroundUploadWorker`) check the URL before they start. The HTTP workers also check every redirect. The two iOS background workers cannot, because iOS follows redirects of background sessions itself:

**Blocked Targets:**
- **Localhost & Unspecified**: `localhost`, `127.0.0.0/8`, `::1`, `0.0.0.0/8`, `::`, decimal/octal/hex IP encodings, multi-`@` RFC 3986 `UserInfo` tricks
- **Private IPv4**: `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`
- **CGNAT / Carrier & Mesh NAT**: `100.64.0.0/10` (RFC 6598, Tailscale)
- **Link-Local & Cloud IMDS**: `169.254.0.0/16` (AWS/GCP/Azure `169.254.169.254`), Alibaba Cloud `100.100.100.200`, `metadata.google.internal`
- **Private & Mapped IPv6**: `fc00::/7` (ULA), `fe80::/10` (link-local), `fd00:ec2::254` (AWS IPv6 IMDS), IPv4-mapped/compatible IPv6 (`::ffff:a.b.c.d`)
- **Local Domains**: `*.localhost`, `*.local`
- **Invalid Schemes**: Only `http://` and `https://` allowed

**Implementation:**
```kotlin
// What the workers do before a request
if (!SecurityValidator.validateURL(url)) {
    return WorkerResult.Failure("Invalid or unsafe URL")
}
```

### 🔒 Resource Limits

**File Upload Protection:**
- Maximum size: 10MB
- The file is streamed, not loaded into memory

**Request/Response Limits:**
- Request body: 10MB maximum
- Downloads and token responses: 50MB maximum. The transfer stops at the limit
- Fixed, see the constants in `SecurityValidator`

**HTTP Client Management:**
- All HTTP workers share one client and its connections

### 🔐 Data Protection

**Sensitive Data Logging:**
```kotlin
// Query parameters automatically redacted
SecurityValidator.sanitizedURL("https://api.com?key=secret")
// Returns: "https://api.com?[REDACTED]"

// String truncation for logs
SecurityValidator.truncateForLogging(longString, maxLength = 200)
```

All workers log URLs this way. Up to 3.5.2, the iOS background workers logged the whole URL at `INFO`: for presigned URLs
with those versions, set `logLevel` to `WARN`.

**File Path Validation:**
```kotlin
// Refuses "..", also encoded, and system directories such as /etc
SecurityValidator.validateFilePath("/safe/path") // ✅ true
SecurityValidator.validateFilePath("../etc/passwd") // ❌ false
```

---

## Security Best Practices

### For Application Developers

#### 1. URL Validation

**DO:**
```kotlin
// Let the library validate URLs
scheduler.enqueue(
    id = "api-call",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "HttpRequestWorker",
    inputJson = """{"url":"https://api.example.com"}"""
)
```

**DON'T:**
```kotlin
// Don't construct URLs from untrusted user input without validation
val userProvidedUrl = getUserInput() // ⚠️ DANGEROUS
```

**RECOMMENDATION:**
- Whitelist allowed domains
- Validate user input separately
- Use parameterized URLs instead of string concatenation

#### 2. File Operations

**DO:**
```kotlin
// Validate file paths
if (SecurityValidator.validateFilePath(userPath)) {
    // Proceed with file operation
}
```

**DON'T:**
```kotlin
// Don't use user input directly in file paths
val file = File(userProvidedPath) // ⚠️ Path traversal risk
```

#### 3. Sensitive Data

**DO:**
```kotlin
// Task input is stored in plain text. Keep the secret in the Keychain or Keystore and pass a reference
scheduler.enqueue(
    id = "secure-upload",
    trigger = TaskTrigger.OneTime(),
    workerClassName = "SecureUploadWorker",
    inputJson = """{"credentialId":"$credentialId"}"""
)
```

**DON'T:**
```kotlin
// Don't write sensitive data to logs or inputJson
Logger.d("Login", "Password: $password") // ⚠️ NEVER DO THIS
```

#### 4. Network Security

**DO:**
```kotlin
// Prefer HTTPS over HTTP
url = "https://secure-api.com" // ✅ Encrypted

// Pin certificates for critical APIs
HttpClientProvider.configurePinning(...)
```

**DON'T:**
```kotlin
// Don't use HTTP for sensitive operations
url = "http://api.com/login" // ⚠️ Unencrypted
```

#### 5. Dependency Management

**DO:**
```bash
# Inspect resolved dependency trees and rely on GitHub Dependency Submission + CodeQL
./gradlew :kmpworker:dependencies :kmpworker-http:dependencies
```

```kotlin
// Keep KMP WorkManager updated
implementation("dev.brewkits:kmpworkmanager:3.5.4") // ✅ Latest
```

**DON'T:**
```kotlin
// Don't use outdated versions with known vulnerabilities
implementation("dev.brewkits:kmpworkmanager:1.0.0") // ⚠️ Vulnerable
```

---

## Common Security Pitfalls

### 1. SSRF Attacks

**Vulnerability:**
```kotlin
// User provides URL
val url = request.getParameter("url")
// Direct usage without validation
httpClient.get(url) // ⚠️ SSRF vulnerable
```

**Fix:**
```kotlin
// Validate before use
if (SecurityValidator.validateURL(url)) {
    httpClient.get(url)
} else {
    throw SecurityException("Invalid URL")
}
```

### 2. Path Traversal

**Vulnerability:**
```kotlin
// User provides filename
val filename = request.getParameter("file")
// Direct file access
File("/uploads/$filename").read() // ⚠️ Can access ../../../etc/passwd
```

**Fix:**
```kotlin
// Validate and sanitize
val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "")
if (SecurityValidator.validateFilePath(safeName)) {
    File("/uploads/$safeName").read()
}
```

### 3. Sensitive Data Exposure

**Vulnerability:**
```kotlin
// Logging sensitive data
Logger.i("Login", "User password: $password") // ⚠️ Leaked in logs
```

**Fix:**
```kotlin
// Never log sensitive data
Logger.i("Login", "User authenticated successfully") // ✅ Safe
```

### 4. Insecure Deserialization

**Vulnerability:**
```kotlin
// Deserializing untrusted data
val obj = Json.decodeFromString<Task>(untrustedInput) // ⚠️ Risk
```

**Fix:**
```kotlin
// Validate schema and use safe deserialization
val json = Json { ignoreUnknownKeys = true }
try {
    val obj = json.decodeFromString<Task>(input)
    // Validate object state
    require(obj.isValid()) { "Invalid task" }
} catch (e: SerializationException) {
    // Handle deserialization errors
}
```

---

## Secure Configuration Examples

### Android: Network Security Config

```xml
<!-- res/xml/network_security_config.xml -->
<network-security-config>
    <domain-config cleartextTrafficPermitted="false">
        <domain includeSubdomains="true">api.example.com</domain>
        <!-- Certificate pinning for critical APIs -->
        <pin-set>
            <pin digest="SHA-256">base64encodedpublickey==</pin>
        </pin-set>
    </domain-config>
</network-security-config>
```

```xml
<!-- AndroidManifest.xml -->
<application
    android:networkSecurityConfig="@xml/network_security_config">
</application>
```

### iOS: App Transport Security

```xml
<!-- Info.plist -->
<key>NSAppTransportSecurity</key>
<dict>
    <key>NSAllowsArbitraryLoads</key>
    <false/>
    <key>NSExceptionDomains</key>
    <dict>
        <key>api.example.com</key>
        <dict>
            <key>NSIncludesSubdomains</key>
            <true/>
            <key>NSRequiresCertificateTransparency</key>
            <true/>
        </dict>
    </dict>
</dict>
```

---

## Security Checklist

Before deploying to production:

### Code Review
- [ ] All HTTP URLs validated with `SecurityValidator.validateURL()`
- [ ] File paths validated with `SecurityValidator.validateFilePath()`
- [ ] No sensitive data in logs or error messages
- [ ] User input properly sanitized
- [ ] HTTPS used for all external APIs

### Configuration
- [ ] Network Security Config (Android) configured
- [ ] App Transport Security (iOS) enabled
- [ ] Minimum TLS version 1.2+ enforced
- [ ] Certificate pinning for critical endpoints (optional)

### Dependencies
- [ ] All dependencies up to date
- [ ] Dependency graph reviewed (`./gradlew dependencies` + GitHub Dependency Graph / Dependabot alerts)
- [ ] No known vulnerabilities in dependency tree

### Testing
- [ ] SSRF protection tests passing
- [ ] Path traversal tests passing
- [ ] Error handling tests passing
- [ ] Security edge cases covered

### Documentation
- [ ] Security best practices documented for team
- [ ] Incident response plan in place
- [ ] Security contacts updated

---

## Security Audit Results

### v3.4.0 Security Review

**Date:** September 2026

An internal review of the HTTP built-in workers (`kmpworker-http`) found and fixed 3 issues,
and flagged 1 as unverified:

| Finding | File | Fix |
|---------|------|-----|
| Unbounded response body read before JSON parse | `TokenRefresh.kt` (token-refresh flow) | Now reads through a bounded channel loop and aborts once `MAX_RESPONSE_BODY_SIZE` (50MB) is exceeded, instead of buffering the full body unconditionally. |
| Raw URL (with query string) written into persisted execution history | `HttpSyncWorker.kt` | Now uses `SecurityValidator.sanitizedURL()` before persisting, matching `HttpRequestWorker`. |
| No response-size cap on parallel/chunked downloads | `ParallelHttpDownloadWorker.kt` | Added the same `effectiveMaxBytes` check used by `HttpDownloadWorker` to both the chunked and sequential-fallback code paths. |

**Checked for v3.5.2 — not a gap:** Ktor's Darwin engine (read at 3.1.1) refuses every redirect at
the `NSURLSession` level, so the interceptor sees each one. The question as recorded in v3.4.0:
whether the iOS Darwin/NSURLSession engine layer independently
follows a redirect before Ktor's own `followRedirects = false` + `installSecureRedirectFollowing()`
interceptor ever sees it.

---

### v3.5.2 Security Review

**Date:** December 2026

| Finding | File | Fix |
|---------|------|-----|
| Custom secret headers (API keys, signatures) followed a redirect to another host | `SecureRedirectFollowing.kt` | At another origin, only an allowlist of harmless headers is sent. A change of port, or from `https` to `http`, counts as another origin. |
| Limits checked only after the whole body was in memory | download workers, `TokenRefresh.kt` | Bodies are read as a stream, and the transfer stops at the limit. |
| File and field names could add headers to a multipart body | upload workers | Quotes and line breaks are escaped. |

---

### v2.3.1 Security Assessment

**Date:** February 2026
**Auditor:** Internal Security Review

**Findings:**

| Category | Rating | Notes |
|----------|--------|-------|
| SSRF Protection | ✅ PASS | Comprehensive validation implemented |
| Resource Limits | ✅ PASS | File size limits enforced |
| Input Validation | ✅ PASS | Path traversal prevented |
| Data Encryption | ⚠️ N/A | Responsibility of host application |
| Dependency Security | ✅ PASS | All dependencies up to date |
| Error Handling | ✅ PASS | No sensitive data leaked in errors |

**Overall Rating:** 9/10 - Production Ready

**Recommendations:**
1. ✅ Implemented: SSRF protection
2. ✅ Implemented: Resource limits
3. ✅ Implemented: Comprehensive tests
4. 🔄 Ongoing: Regular dependency audits

---

## Additional Resources

- [OWASP Top 10](https://owasp.org/www-project-top-ten/)
- [OWASP Mobile Security](https://owasp.org/www-project-mobile-security/)
- [Android Security Best Practices](https://developer.android.com/topic/security/best-practices)
- [iOS Security Guide](https://support.apple.com/guide/security/welcome/web)
- [Kotlin Security](https://kotlinlang.org/docs/security.html)

---

## Changelog

### v3.5.4 (January 2027)

- Parse errors in logs and in `WorkerResult.Failure` messages no longer quote what was being parsed. Up to
  3.5.3 that quote could hold task input or a token.

### v3.5.3 (January 2027)
- ✅ The iOS background transfer workers no longer log query strings or `user:password@`

### v3.5.2 (December 2026)
- ✅ Custom headers are no longer sent to another origin after a redirect
- ✅ Size limits stop a transfer while it runs
- ✅ File and field names cannot add headers to an upload

### v3.4.0 (September 2026)
- ✅ Fixed unbounded response-body read in token-refresh flow (`TokenRefresh.kt`)
- ✅ Fixed raw URL leaking into execution history in `HttpSyncWorker`
- ✅ Added response-size cap to `ParallelHttpDownloadWorker` (chunked + sequential paths)
- 🔄 Flagged: iOS redirect-handling at the Darwin/NSURLSession layer is unverified

### v2.3.1 (February 2026)
- ✅ Added comprehensive SSRF protection
- ✅ Added 50+ security tests
- ✅ Added file size limits
- ✅ Added URL validation documentation

### v2.3.0 (February 2026)
- Added initial security validation

### Earlier Versions
- See [CHANGELOG.md](../CHANGELOG.md) for full history

---

**Last Updated:** December 2026
**Version:** 3.5.4
**Maintainer:** Nguyễn Tuấn Việt — report vulnerabilities via [GitHub Security Advisories](https://github.com/brewkits/kmpworkmanager/security/advisories/new), not email.
