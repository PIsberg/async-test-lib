# Library Distribution Guide

This document explains how the Async Test Library is packaged and distributed for use in other projects.

## Artifact Overview

> **The build is a three-module reactor.** A release publishes three coordinates, all at the same
> version under `se.deversity.async-test-lib`:
>
> | Artifact | Opt-in? | Brings with it |
> |----------|---------|----------------|
> | `async-test-lib` | no — this is the library | junit-jupiter, slf4j-api, apiguardian, common-license-lib |
> | `async-test-agent` | yes | `async-test-lib`, byte-buddy, byte-buddy-agent |
> | `async-test-analysis` | yes | asm (nothing else — it is standalone) |
>
> `async-test-lib` is unchanged as a coordinate, but **no longer contains the agent or the pinning
> scanner**, and therefore no longer drags byte-buddy and asm onto your test classpath. If you used
> `-javaagent:async-test-lib.jar` or referenced `se.deversity.asynctest.agent` /
> `se.deversity.asynctest.analysis` directly, add the matching artifact above — the classes and
> their APIs are unchanged. See [modularization.md](analysis/modularization.md) and [AGENT.md](AGENT.md).

For the main library, each release produces three files:

### 1. **async-test-lib-1.9.1.jar** (Main Library)
- **Contents**: Compiled Java classes + metadata
- **Size**: ~150-200 KB
- **What it includes**:
  - All 169 detector implementations
  - JUnit 5 extension code
  - Diagnostic reporters
  - Thread utilities
- **Used for**: Runtime dependency in tests

### 2. **async-test-lib-1.9.1-sources.jar** (Source Code)
- **Contents**: Complete Java source code + JavaDoc comments
- **Size**: ~300-400 KB
- **What it includes**:
  - All .java files
  - Comments and documentation
  - No compiled classes
- **Used for**: IDE integration, reading source in debugger, understanding implementation

### 3. **async-test-lib-1.9.1-javadoc.jar** (API Documentation)
- **Contents**: Generated HTML API documentation
- **Size**: ~400-500 KB
- **What it includes**:
  - Complete API reference
  - Parameter descriptions
  - Method signatures
  - Usage examples
- **Used for**: IDE tooltips, offline documentation, understanding API

## Distribution Channels

### ✅ GitHub Packages (Current)
- **Status**: Production-ready
- **Access**: Public repository
- **URL**: `https://repo1.maven.org/maven2`
- **Auth**: GitHub token (free for public repos)
- **Availability**: Immediate upon release

**Configuration in user's pom.xml**:
```xml
<repository>
    <id>github</id>
    <url>https://repo1.maven.org/maven2</url>
</repository>

<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-lib</artifactId>
    <version>1.16.0</version>
    <scope>test</scope>
</dependency>
```

### 📦 Maven Central Repository (Future Upgrade)
- **Status**: Recommended for production libraries
- **Benefits**: No authentication needed, widely mirrored, official registry
- **Setup time**: 1-2 weeks (one-time setup)
- **Process**:
  1. Create account at https://central.sonatype.com/
  2. Submit namespace verification (includes JIRA interaction)
  3. Configure GPG signing in pom.xml
  4. Update GitHub Actions to publish to Central
  5. First release takes 24 hours to sync

**User config (if on Central)**:
```xml
<!-- No repository needed - Maven searches Central by default -->
<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-lib</artifactId>
    <version>1.16.0</version>
    <scope>test</scope>
</dependency>
```

### 🔄 Gradle/Ivy Support
Gradle users can depend on the same artifacts:

```gradle
repositories {
    maven {
        url = uri("https://repo1.maven.org/maven2")
        credentials {
            username = System.getenv("GITHUB_USER")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    testImplementation 'se.deversity.async-test-lib:async-test-lib:1.16.0'
}
```

## Release Artifacts

Each version produces:

```
GitHub Releases Page (PIsberg/async-test-lib/releases)
├── v1.9.1 (Release)
│   ├── async-test-lib-1.9.1.jar (Primary artifact)
│   ├── async-test-lib-1.9.1-sources.jar (Source code)
│   ├── async-test-lib-1.9.1-javadoc.jar (Documentation)
│   └── Release notes with installation instructions
│
└── Maven Repository (GitHub Packages)
    ├── Automatically published on tag push
    ├── Available immediately
    └── Users reference via groupId:artifactId:version
```

## Artifact Dependencies

What `async-test-lib` puts on a consumer's test classpath: JUnit Jupiter (api and engine),
`slf4j-api`, `apiguardian-api`, and the first-party `common-license-lib`. The optional
`async-test-agent` and `async-test-analysis` artifacts carry Byte Buddy and ASM respectively;
neither is transitive from the library. [DEPENDENCIES.md](DEPENDENCIES.md) lists every
third-party library, why it is used, and where its version is declared - versions live only in
the root `pom.xml` properties block, so none are repeated here.

## File Structure in Distribution

```
async-test-lib-1.9.1.jar
├── se/deversity/asynctest/
│   ├── AsyncTest.class
│   ├── AsyncTestExtension.class
│   ├── runner/
│   │   └── ConcurrencyRunner.class
│   └── diagnostics/
│       ├── DeadlockDetector.class
│       ├── RaceConditionDetector.class
│       ├── VisibilityMonitor.class
│       └── ... (18 more detectors)
├── META-INF/
│   ├── MANIFEST.MF (with version info)
│   └── services/
│       └── org.junit.jupiter.api.extension.Extension
│           (Contains: se.deversity.asynctest.AsyncTestExtension)
└── ... (resources)

async-test-lib-1.9.1-sources.jar
└── se/deversity/asynctest/
    ├── AsyncTest.java
    ├── AsyncTestExtension.java
    └── ... (all .java files)

async-test-lib-1.9.1-javadoc.jar
├── index.html
├── com/
│   └── github/
│       └── asynctest/
│           ├── AsyncTest.html
│           ├── AsyncTestExtension.html
│           └── ... (javadoc for all public classes)
├── allclasses.html
├── package-list
└── ... (javadoc resources)
```

## Versioning Strategy

### Semantic Versioning (https://semver.org/)

- **1.1.0** - Initial release
- **1.1.0** - Bug fixes (patch)
- **1.1.0** - New features, backward compatible (minor)
- **2.0.0** - Breaking changes (major)

### Version Numbering Examples

| Version | Type | Changes |
|---------|------|---------|
| 1.1.0 → 1.1.0 | Patch | Bug fix in deadlock detection |
| 1.1.0 → 1.1.0 | Minor | Add new detector for memory leaks |
| 1.1.0 → 2.0.0 | Major | Change @AsyncTest parameter names |

### LTS (Long Term Support)
- 1.0.x series: Supported for 2 years
- 1.1.x series: Supported for 18 months
- Newer versions: Supported for 12 months

## Installation Methods for End Users

### Method 1: Maven (Recommended)
```xml
<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-lib</artifactId>
    <version>1.16.0</version>
    <scope>test</scope>
</dependency>
```

### Method 2: Gradle
```gradle
testImplementation 'se.deversity.async-test-lib:async-test-lib:1.16.0'
```

### Method 3: Gradle Kotlin DSL
```kotlin
testImplementation("se.deversity.async-test-lib:async-test-lib:1.16.0")
```

### Method 4: Manual JAR Download
1. Visit: https://github.com/PIsberg/async-test-lib/releases
2. Download: async-test-lib-1.9.1.jar
3. Add to classpath manually
4. (Not recommended - use Maven/Gradle instead)

## Artifact Integrity

### Checksums
Each artifact on Maven Central carries the two checksums Central requires:
- **SHA-1** checksum
- **MD5** checksum

SHA-256 and SHA-512 files are not uploaded (#1391): Central lists them as optional, and every file
counts against the organization's monthly Central limit. For a stronger check than MD5 or SHA-1,
verify the GPG signature below, or the cosign signature published with each GitHub release
([RELEASE.md](RELEASE.md)).

```bash
sha1sum async-test-lib-1.9.1.jar
# Compare with async-test-lib-1.9.1.jar.sha1 from Maven Central
```

### Cryptographic Signing
(When using Maven Central)
- Artifacts signed with GPG
- Users can verify with public key
- Ensures authenticity and integrity

## Performance Characteristics

### Startup Time Impact
- Library load time: ~50-100ms
- Extension registration: ~10-20ms
- First test run: ~200ms overhead

### Memory Usage
- Loaded classes: ~2-3 MB
- Per-test overhead: ~1-5 MB (depends on thread count)

### Network Download
- Main JAR (no deps): ~150 KB
- With JUnit dependencies: ~1-2 MB total
- Sources JAR: ~350 KB
- Javadoc JAR: ~450 KB

## Compatibility Matrix

| Java Version | Status | Notes |
|--------------|--------|-------|
| Java 17 | Supported | LTS version |
| Java 21 | **Required** | Compiler target (due to virtual threads) |
| Java 23 | Supported | Latest at release time |
| Java 25+ | Likely Compatible | No known incompatibilities |

| JUnit Version | Status |
|---------------|--------|
| JUnit 5.9.x | Supported |
| JUnit 5.10.x | **Required** (currently 5.10.2) |
| JUnit 5.11.x | Compatible (forward) |

## Troubleshooting Distribution Issues

### Issue: Artifact not found
**Solution**: Verify correct version, check repository URL, clear Maven cache:
```bash
rm -rf ~/.m2/repository/se/deversity/async-test-lib/
mvn clean install
```

### Issue: Authentication failure
**Solution**: Set GitHub token:
```bash
export GITHUB_TOKEN=ghp_xxxxxxxxxxxx
# Or configure in .m2/settings.xml
```

### Issue: Dependency conflicts
**Solution**: Exclude conflicting JUnit version:
```xml
<dependency>
    <groupId>se.deversity.async-test-lib</groupId>
    <artifactId>async-test-lib</artifactId>
    <version>1.16.0</version>
    <exclusions>
        <exclusion>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter-api</artifactId>
        </exclusion>
    </exclusions>
</dependency>
```

## Maintenance

### Updates
- Publish security updates immediately
- Patch releases for bug fixes
- Minor releases quarterly
- Major releases annually

### Support Lifecycle
- Current version: Full support (12 months)
- Previous major: Security fixes only (6 months)
- Older versions: Community support only

## Privacy and Usage Analytics

- GitHub Packages provides download statistics
- No tracking of user data
- Library itself doesn't phone home
- Diagnostic reports are local-only

## License Distribution

Each artifact includes:
- LICENSE file (PolyForm Noncommercial License 1.0.0)
- NOTICE file (dependencies)
- License headers in source files

Non-commercial users must comply with the PolyForm Noncommercial License 1.0.0 terms. Commercial
use needs an annual licence key; see the README's [License](../README.md#license) section.
