// ai-sandbox/server — single Gradle subproject hosting the Java
// management server (UC03). Two executable jars are produced from one
// source tree:
//
//   * `aisandbox-server.jar` — Spring Boot bootstrapper.
//   * `aisandboxctl.jar`     — plain CLI (picocli + BouncyCastle); built
//                              via a second Boot-loader fat jar so we
//                              avoid a separate fat-jar plugin.
//
// Two jars, one source tree, two main classes. The full source set is
// repackaged into each fat jar — wasteful but acceptable for an MVP.

// UC07 § Feature E — `.deb` pipeline. jdeb 1.14's published jar at
// Maven Central contains ONLY the Maven plugin entry points and the
// Ant task class `org.vafer.jdeb.ant.DebAntTask` (empirically verified
// via `unzip -l` on the upstream artifact: no `org.vafer.jdeb.gradle.
// JdebTask` exists in 1.14). We therefore put jdeb on the buildscript
// classpath, register it as an Ant task, and drive it from a Gradle
// task via `ant.withGroovyBuilder { … }`. This keeps the build pure-
// Java (no dpkg-deb dependency on the build host) and matches jdeb's
// documented "Ant task" surface.
buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        // Pinned literal — version is duplicated in
        // gradle/libs.versions.toml (`jdeb = "1.14"`) for documentation.
        // Gradle's `libs.*` accessor is not reliably available inside a
        // subproject's buildscript block, so we use the literal here.
        // Drift between the two is caught by reviewers, not the build.
        classpath("org.vafer:jdeb:1.14")
    }
}

import org.apache.tools.ant.filters.ReplaceTokens
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dep.mgmt)
    alias(libs.plugins.spotless)
}

group = "com.aisandbox"
version = (project.findProperty("ai_sandbox_server_version") ?: "0.0.0-SNAPSHOT").toString()
description = "ai-sandbox mTLS management server (UC03)"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
    }
    withSourcesJar()
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:${libs.versions.springBoot.get()}")
    }
}

dependencies {
    implementation(libs.spring.boot.starter.webflux)
    implementation(libs.spring.boot.starter.validation)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.netty.handler)
    implementation(libs.netty.codec.http2)
    implementation(libs.springdoc.webflux.ui)
    implementation(libs.bouncycastle.prov)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.pty4j)
    implementation(libs.logstash.logback.encoder)
    implementation(libs.jackson.dataformat.yaml)
    implementation(libs.picocli)
    // UC04 § B3 — `aisandboxctl client invite` encodes the {u,t,exp,pin}
    // payload into a QR (ASCII to stdout or PNG to --out). The dep was
    // already pinned in libs.versions.toml for the :android module
    // (ZXing chosen over ML Kit for guaranteed-zero GMS deps); reusing
    // the same artifact on the server saves vendoring ~1000 lines of
    // the Nayuki QR-Code-generator.
    implementation(libs.zxing.core)

    annotationProcessor(libs.spring.boot.configuration.processor)
    annotationProcessor(libs.picocli.codegen)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.reactor.test)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.junit)
    testImplementation(libs.assertj.core)
    testImplementation(libs.archunit.junit5)
    testImplementation(libs.awaitility)
    testImplementation(libs.testcontainers.core)
    testImplementation(libs.testcontainers.junit)
    // UC09 § AC4 — EnrollmentPinAlgorithmTest wires a real OkHttp client
    // with CertificatePinner configured from a freshly-issued QR pin and
    // performs an end-to-end POST /v1/enrollment. The :android module
    // already pins OkHttp at libs.okhttp (5.3.2); reusing the same
    // version-catalog entry keeps server-side and Android-side OkHttp
    // versions aligned (matters for the SPKI-pin contract under test).
    testImplementation(libs.okhttp)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(libs.versions.java.get().toInt())
    options.compilerArgs.addAll(
        listOf(
            "-Xlint:all",
            "-Xlint:-serial",
            "-parameters",
        ),
    )
}

spotless {
    java {
        target("src/main/java/**/*.java", "src/test/java/**/*.java")
        palantirJavaFormat()
        removeUnusedImports()
        endWithNewline()
    }
}
// Detach spotlessCheck from `check` so a clean `:server:build` doesn't
// require the formatter download on first run. CI runs `:spotlessCheck`
// explicitly.
tasks.named("check") {
    setDependsOn(dependsOn.filter {
        when (it) {
            is TaskProvider<*> -> it.name != "spotlessCheck"
            is String -> it != "spotlessCheck"
            is Task -> it.name != "spotlessCheck"
            else -> true
        }
    })
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    systemProperty("file.encoding", "UTF-8")
    // QA owns integration tests; the *.java naming convention (*IT.java)
    // discriminates so the ordinary `:test` run doesn't execute them.
    exclude("**/*IT.class")
    // Diagnostic: print each test as it STARTS so a hang is identifiable
    // from the CI log — the last "started" line with no matching
    // passed/failed is the hung test. (Pairs with the per-method timeout
    // in src/test/resources/junit-platform.properties, which fails a
    // genuine hang fast instead of letting it eat the whole job timeout.)
    testLogging {
        events("started", "passed", "failed", "skipped")
        showStandardStreams = false
    }
}

val integrationTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs Testcontainers-based integration tests (StreamBridgeIT et al)."
    useJUnitPlatform()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    include("**/*IT.class")
    systemProperty("file.encoding", "UTF-8")
    if (System.getenv("AI_SANDBOX_DIND") != "1") {
        enabled = false
    }
}

// ── UC-17 real-Docker integration step ──────────────────────────────────────
//
// Drives `server/ci/real-docker-integration.sh` against the just-built
// fat-jars. The script boots a real Reactor-Netty server, issues mTLS
// curls against /v1/healthz and /v1/sessions*, and asserts the server
// log is clean of the three forbidden post-commit-UOE patterns
// ("UnsupportedOperationException", "ServerHttpResponse already
// committed", "Unmapped exception in REST flow"). This catches the
// UC-17 regression class that unit tests structurally cannot
// (MockServerWebExchange never reaches COMMITTED; synthetic mid-stream
// Flux errors never trigger the Mono.then header-write path).
//
// Gated on AI_SANDBOX_REAL_DOCKER_IT=1 so the default `:server:test`
// and `:server:integrationTest` lanes stay independent of host Docker
// + passwordless sudo. CI sets the env var explicitly on the
// real-docker-integration job; local invocations require the operator
// to opt in the same way.
//
// stdout + stderr from the script (and from the embedded server boot)
// land under `build/real-docker-integration-test/` so the GH Actions
// `actions/upload-artifact@v4` step can grab them on failure.
val realDockerIntegrationTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Boots a real server JAR + docker compose project and asserts no post-commit UOE log lines."
    dependsOn("bootJar", "aisandboxctlJar")
    workingDir = rootProject.projectDir
    executable = "bash"
    args = listOf("server/ci/real-docker-integration.sh")
    // Pass through every AI_SANDBOX_* env var the script may consult
    // (the script honours AI_SANDBOX_SERVER_PORT today; future tweaks
    // can plug in without re-wiring this task). RUNNER_TEMP is honoured
    // too so GH Actions can pin the scratch tree under $RUNNER_TEMP.
    environment("AI_SANDBOX_REAL_DOCKER_IT", System.getenv("AI_SANDBOX_REAL_DOCKER_IT") ?: "")
    if (System.getenv("AI_SANDBOX_SERVER_PORT") != null) {
        environment("AI_SANDBOX_SERVER_PORT", System.getenv("AI_SANDBOX_SERVER_PORT")!!)
    }
    if (System.getenv("RUNNER_TEMP") != null) {
        environment("RUNNER_TEMP", System.getenv("RUNNER_TEMP")!!)
    }
    if (System.getenv("AI_SANDBOX_REAL_DOCKER_IT") != "1") {
        enabled = false
    }
}

// ── UC-17 real-Docker onboarding / uid-alignment step ────────────────────────
//
// Drives `server/ci/real-docker-onboarding.sh`, which builds ai-context:latest,
// lays down a uid-4242-owned scratch server tree, spawns a session via the real
// `spawn.sh` in install mode (AI_SANDBOX_RUN_AS_USER=4242:0), and asserts the
// container stays Up + the uid-4242 bootstrap probes pass (passwd self-register,
// ~/.claude written, template seeded, ssh config, readable 0600 git-key). This
// catches the UC-17 uid-misalignment regression class — which the unit/Spring
// tests cannot reach because they never run a real container as a non-1000 uid.
//
// No jar dependency: the path under test is the host scripts + the container
// entrypoint, not the server fat-jar. Gated on AI_SANDBOX_REAL_DOCKER_IT=1 like
// realDockerIntegrationTest; the script itself does not re-check the env var.
val realDockerOnboardingTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Spawns a session as a non-1000 uid via spawn.sh and asserts uid-aligned bootstrap (UC-17)."
    workingDir = rootProject.projectDir
    executable = "bash"
    args = listOf("server/ci/real-docker-onboarding.sh")
    environment("AI_SANDBOX_REAL_DOCKER_IT", System.getenv("AI_SANDBOX_REAL_DOCKER_IT") ?: "")
    if (System.getenv("RUNNER_TEMP") != null) {
        environment("RUNNER_TEMP", System.getenv("RUNNER_TEMP")!!)
    }
    if (System.getenv("AI_SANDBOX_REAL_DOCKER_IT") != "1") {
        enabled = false
    }
}

// ── UC-91 real-Docker cross-session transcript isolation step ────────────────
//
// Drives `server/ci/real-docker-uc91-isolation.sh`, which spawns TWO real
// sessions via the production compose + the per-session `~/.claude/projects`
// (`claude-projects-<N>`) bind, writes a transcript in session A, and asserts
// session B's projects dir never contains it — the durable two-container guard
// for the UC-91 conversation-bleed fix (Approach B). A unit test cannot reach
// this: the sessions are separate, PID-isolated containers, and a dev sandbox's
// leaky /proc would false-positive a /proc-based check; only the filesystem-level
// behavioral assertion across two real containers is trustworthy.
//
// Needs `ai-context:latest` (built by realDockerOnboardingTest) → ordered after
// it. No jar dependency: the path under test is the host scripts + compose mount
// layout, not the server fat-jar. Gated on AI_SANDBOX_REAL_DOCKER_IT=1 like its
// siblings; the script itself does not re-check the env var.
val realDockerUc91IsolationTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Spawns two sessions and asserts per-session ~/.claude/projects isolation (UC-91)."
    mustRunAfter(realDockerOnboardingTest)
    workingDir = rootProject.projectDir
    executable = "bash"
    args = listOf("server/ci/real-docker-uc91-isolation.sh")
    environment("AI_SANDBOX_REAL_DOCKER_IT", System.getenv("AI_SANDBOX_REAL_DOCKER_IT") ?: "")
    if (System.getenv("RUNNER_TEMP") != null) {
        environment("RUNNER_TEMP", System.getenv("RUNNER_TEMP")!!)
    }
    if (System.getenv("AI_SANDBOX_REAL_DOCKER_IT") != "1") {
        enabled = false
    }
}

// ── UC-102 real-Docker spawn-inject + bypass-detection verification ──────────
//
// Drives `server/ci/real-docker-uc102-verification.sh`, which boots a real
// container of ai-context:latest via the PRODUCTION entrypoint and asserts the
// two UC-102 fixes END-TO-END in that container: (a) procps gives ps/pgrep under
// the arbitrary host uid, (b) CLAUDE_PID resolves to the session's own claude and
// its /proc cmdline carries --dangerously-skip-permissions, (c) the legacy
// ps-grep bypass check reports ON, (d) the /proc/$CLAUDE_PID/cmdline check reports
// ON, (h) the nested $$/$1 quoting is correct (CLAUDE_PID == claude PID, literal
// `claude --session-id` preserved), plus (e) message delivered+submitted+in
// transcript, (f) no-project injects nothing, (g) a live AskUserQuestion overlay
// blocks injection — the (e)/(f)/(g) trio needs an authenticated ~/.claude seed
// (AI_SANDBOX_CLAUDE_CONFIG_SEED) and otherwise SKIPS loudly. It also reports the
// AC9 open question (does 2.1.337 set CLAUDE_PID natively). A unit test cannot
// reach any of this: the fix is in the container ENV + the real pinned-version
// TUI, not the server JAR.
//
// Needs `ai-context:latest` → ordered after realDockerOnboardingTest. Gated on
// AI_SANDBOX_REAL_DOCKER_IT=1 like its siblings; the script does not re-check it.
val realDockerUc102VerificationTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Boots one session and proves UC-102 spawn-inject + bypass detection in a real container."
    mustRunAfter(realDockerOnboardingTest)
    workingDir = rootProject.projectDir
    executable = "bash"
    args = listOf("server/ci/real-docker-uc102-verification.sh")
    environment("AI_SANDBOX_REAL_DOCKER_IT", System.getenv("AI_SANDBOX_REAL_DOCKER_IT") ?: "")
    if (System.getenv("RUNNER_TEMP") != null) {
        environment("RUNNER_TEMP", System.getenv("RUNNER_TEMP")!!)
    }
    if (System.getenv("AI_SANDBOX_CLAUDE_CONFIG_SEED") != null) {
        environment("AI_SANDBOX_CLAUDE_CONFIG_SEED", System.getenv("AI_SANDBOX_CLAUDE_CONFIG_SEED")!!)
    }
    if (System.getenv("AI_SANDBOX_REAL_DOCKER_IT") != "1") {
        enabled = false
    }
}

// ── OAS generation (docs-only profile) ──────────────────────────────────────
val generateOpenApiDocs by tasks.registering(JavaExec::class) {
    group = "documentation"
    description = "Boots the server with --docs-only and dumps /v1/openapi.yaml to server/openapi.yaml."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.aisandbox.server.docs.OpenApiDumpMain")
    args = listOf(
        "--spring.profiles.active=docs-only",
        "--output=${projectDir}/openapi.yaml",
    )
    jvmArgs = listOf("-Xms128m", "-Xmx512m", "-Dfile.encoding=UTF-8")
}

// ── Server fat jar ──────────────────────────────────────────────────────────
springBoot {
    mainClass.set("com.aisandbox.server.ServerApplication")
}

tasks.named<BootJar>("bootJar") {
    archiveBaseName.set("aisandbox-server")
    archiveClassifier.set("")
    // UC05 § AC20 — systemd ExecStart points at /opt/ai-sandbox-server/lib/
    // aisandbox-server.jar. Drop the version from the filename; the version
    // still lives in the manifest's Implementation-Version (auto-populated
    // by Spring Boot's BootJar from project.version) and in the release zip
    // filename. AC32's "rm -rf /opt/.../lib && re-unzip" upgrade depends on
    // the install-path being version-free.
    archiveVersion.set("")
    // Override the default Implementation-Title ("server", from the Gradle
    // subproject name) so an operator running `unzip -p ... MANIFEST.MF`
    // can tell the two fat jars apart.
    manifest { attributes("Implementation-Title" to "aisandbox-server") }
    doLast {
        val jar = archiveFile.get().asFile
        val manifest = providers.exec {
            commandLine("unzip", "-p", jar.absolutePath, "META-INF/MANIFEST.MF")
        }.standardOutput.asText.get()
        check(manifest.contains("Implementation-Version:")) {
            "bootJar manifest is missing Implementation-Version (jar=$jar). " +
                "Spring Boot should have populated it from project.version."
        }
    }
}

// Disable the plain `jar` to avoid producing an unrunnable artifact.
tasks.named<Jar>("jar") {
    enabled = false
}

// ── CLI fat jar — uses Spring Boot's BootJar with a different main ──────────
val aisandboxctlJar by tasks.registering(BootJar::class) {
    group = "build"
    description = "Builds aisandboxctl.jar (picocli CLI; same classpath, different main)."
    archiveBaseName.set("aisandboxctl")
    archiveClassifier.set("")
    // UC05 § AC20 — same rationale as bootJar above; the install path
    // /opt/ai-sandbox-server/lib/aisandboxctl.jar must not encode the version.
    archiveVersion.set("")
    mainClass.set("com.aisandbox.server.cli.AisandboxctlCommand")
    classpath(sourceSets["main"].runtimeClasspath)
    targetJavaVersion.set(JavaVersion.toVersion(libs.versions.java.get()))
    // Same rationale as bootJar — distinguishable manifest title for
    // operators inspecting either jar.
    manifest { attributes("Implementation-Title" to "aisandboxctl") }
    doLast {
        val jar = archiveFile.get().asFile
        val manifest = providers.exec {
            commandLine("unzip", "-p", jar.absolutePath, "META-INF/MANIFEST.MF")
        }.standardOutput.asText.get()
        check(manifest.contains("Implementation-Version:")) {
            "aisandboxctlJar manifest is missing Implementation-Version (jar=$jar). " +
                "Spring Boot should have populated it from project.version."
        }
    }
}

tasks.named("assemble") {
    dependsOn(aisandboxctlJar)
}

// ── Release bundle ───────────────────────────────────────────────────────────
//
// UC05 § A — single point of bundling. The release zip is self-contained:
// jars + OAS + reference config + systemd unit + the entire UC02 host-
// script set (POSIX shell; UC-27 — Linux-only, no PowerShell) + the
// container build context. Operators
// unzip to /opt/ai-sandbox-server/ and never need to clone the repo.
//
// Determinism (AC9): preserveFileTimestamps=false zeroes out mtimes inside
// the zip; reproducibleFileOrder=true sorts entries lexicographically.
// Combined with the LF/CRLF normalization in /.gitattributes, re-running
// the same tag produces a byte-identical zip.
val releaseBundle by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Assembles the self-contained operator zip (jars + host scripts + Compose context + systemd + docs)."
    dependsOn("bootJar", aisandboxctlJar)
    archiveBaseName.set("ai-sandbox-server")
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("release"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    // UC05 § AC2,AC20 — exact filenames, no wildcards. With
    // `archiveVersion.set("")` the jars now build at fixed names; a glob
    // like `aisandbox-server*.jar` would additionally pick up any stale
    // versioned artifacts left over from earlier builds (or sources jars
    // created by `withSourcesJar()`) and ship a duplicate-jar zip.
    from(layout.buildDirectory.dir("libs")) {
        include("aisandbox-server.jar", "aisandboxctl.jar")
        into("lib")
    }
    from("$projectDir/openapi.yaml") { into(".") }
    from("$projectDir/STREAM_PROTOCOL.md") { into(".") }
    from("$projectDir/README.md") { into(".") }
    from("$projectDir/sample-config.yaml") { into(".") }
    from("$projectDir/systemd") { into("systemd") }
    // UC-84 — the root-owned self-updater script. Shipped under updater/ in the
    // operator zip (the .deb installs it to /opt/ai-sandbox-server/updater/),
    // separate from host/. Executable bit preserved like the host scripts.
    from(rootProject.file("ai-sandbox-updater.sh")) {
        into("updater")
        filePermissions { unix("rwxr-xr-x") }
    }
    // UC05 § AC3,AC5 — POSIX shell scripts shipped under host/ with mode 0755.
    from(rootProject.file("spawn.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("clean.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("lifecycle.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("attach.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("lib.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("setup.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("entrypoint.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    // UC-27 — the shared raw-mode devtools selector. devtools-select.sh is the
    // standalone entry the Java install-time CLI shells out to
    // (<install-dir>/host/devtools-select.sh); it sources lib.sh + devtools-ui.sh
    // from the same host/ dir. devtools.d/ holds the auto-discovered capability
    // manifests — both the selector AND the container build context need them
    // (SandboxDockerfile does `COPY devtools.d/`, and the bundled build context
    // is host/).
    from(rootProject.file("devtools-select.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("devtools-ui.sh")) {
        into("host")
        filePermissions { unix("rwxr-xr-x") }
    }
    from(rootProject.file("devtools.d")) { into("host/devtools.d") }
    // UC-27 — PowerShell support removed; the project is Linux-only. The .ps1
    // mirrors are gone (no Windows installer is in scope).
    // UC05 § AC5,AC6 — container build context. SandboxDockerfile sources
    // entrypoint.sh from the same dir; docker-compose.yml references
    // SandboxDockerfile by relative path; co-locating in host/ preserves
    // both relationships.
    from(rootProject.file("docker-compose.yml")) { into("host") }
    from(rootProject.file("SandboxDockerfile")) { into("host") }
    // UC22 § AC13 — the KVM override compose file must ship beside
    // docker-compose.yml. spawn.sh resolves it as
    // `$(dirname AI_SANDBOX_COMPOSE_FILE)/docker-compose.kvm.yml`; for a
    // server-spawned / .deb / zip session AI_SANDBOX_COMPOSE_FILE points at
    // host/docker-compose.yml, so without this file the override silently
    // can't be layered and /dev/kvm passthrough never happens (AC13 fails).
    from(rootProject.file("docker-compose.kvm.yml")) { into("host") }
    // UC-26 § AC5,AC7 — the DinD override compose file must ship beside
    // docker-compose.yml exactly like the UC22 KVM override above. When `dind`
    // is enabled, lib.sh's inject_devtool_spawn_env resolves it as
    // `$(dirname AI_SANDBOX_COMPOSE_FILE)/docker-compose.dind.yml` and appends
    // it to AI_SANDBOX_EXTRA_COMPOSE_FILES; for a server-spawned / .deb / zip
    // session AI_SANDBOX_COMPOSE_FILE points at host/docker-compose.yml, so
    // without this file the override silently can't be layered (the
    // `/dev/fuse` passthrough + apparmor/seccomp unconfined opts never apply)
    // and `aisandbox-dind start` cannot bring up the rootless daemon.
    from(rootProject.file("docker-compose.dind.yml")) { into("host") }
    // UC-101 § AC1,AC3 — the host GPU passthrough override must ship beside
    // docker-compose.yml exactly like the KVM/DinD overrides above. spawn.sh's
    // inject_host_gpu_passthrough resolves it as
    // `$(dirname AI_SANDBOX_COMPOSE_FILE)/docker-compose.gpu.yml` and appends it
    // to AI_SANDBOX_EXTRA_COMPOSE_FILES on a GPU-capable Linux host; for a
    // server-spawned / .deb / zip session AI_SANDBOX_COMPOSE_FILE points at
    // host/docker-compose.yml, so without this file the override silently can't
    // be layered and host-wide GPU passthrough never happens.
    from(rootProject.file("docker-compose.gpu.yml")) { into("host") }
    // UC05 § AC5,AC6 — SandboxDockerfile:42 does `COPY git-hooks/ /etc/git-hooks/`,
    // so git-hooks/ is part of the container build context and must ship in host/.
    // Exec bit preserves the convention (matches entrypoint.sh above); the
    // Dockerfile's `chmod +x` on line 43 would survive without it, but keeping
    // the bit set is the host-script pattern and avoids surprises if the chmod
    // is ever removed.
    from(rootProject.file("git-hooks")) {
        into("host/git-hooks")
        filePermissions { unix("rwxr-xr-x") }
    }
    // UC22 § AC8,AC13 — SandboxDockerfile does `COPY container-bin/aisandbox-emulator …`,
    // so container-bin/ is part of the container build context (build context =
    // host/ for a bundled `docker compose build`) and must ship in host/.
    // Mirrors the git-hooks/ packaging above; aisandbox-emulator is an
    // executable in-container helper, so the +x bit is preserved.
    from(rootProject.file("container-bin")) {
        into("host/container-bin")
        filePermissions { unix("rwxr-xr-x") }
    }
    // UC08 § AC2 — the zip ships the same POSIX shell wrapper as the
    // .deb, at bin/aisandboxctl (extracts to /opt/ai-sandbox-server/bin/
    // aisandboxctl). The README's Install section asks the operator to
    // `sudo ln -s /opt/ai-sandbox-server/bin/aisandboxctl /usr/local/bin/
    // aisandboxctl` after unzip — the .deb install path symlinks
    // /usr/bin/aisandboxctl automatically, the zip-install path does not.
    // Same byte-identical wrapper body either way (asserted by the .deb
    // smoke test and the ReleaseBundleTest sibling check).
    from("$projectDir/wrapper/aisandboxctl") {
        into("bin")
        filePermissions { unix("rwxr-xr-x") }
    }
}

// ── Debian package (.deb) — UC07 Feature E ───────────────────────────────────
//
// Two-stage pipeline, decoupled so that file-mode preservation is
// trivial and the actual jdeb invocation stays declarative:
//
//   prepDebStaging  →  build/deb-staging/   (Gradle Copy task, per-pattern
//                                            unix() permissions)
//   debPackage      →  build/distributions/ai-sandbox-server_<v>_amd64.deb
//                      (Ant `deb` task; data block of type=directory
//                       walks the staging tree preserving FS modes)
//
// The staging tree is laid out exactly as the .deb will install it
// (rooted as if at /, with `opt/`, `lib/`, etc. children), so the jdeb
// data block needs only a single prefix-less mapper. Maintainer
// scripts live under server/debian/ on the source tree; jdeb's
// `control` attribute picks them up and rewrites them into the deb's
// control archive.

val debStagingDir = layout.buildDirectory.dir("deb-staging")
val debControlStagingDir = layout.buildDirectory.dir("deb-control")

// Templated copy of server/debian/ — `control` carries the @aiSandboxServerVersion@
// token which gets substituted with project.version. Maintainer scripts
// (postinst/prerm/postrm) are byte-copied with their +x mode preserved.
val prepDebControl by tasks.registering(Copy::class) {
    group = "distribution"
    description = "Stages server/debian/ to build/deb-control/ with @aiSandboxServerVersion@ interpolated."
    val captured = project.version.toString()
    inputs.property("aiSandboxServerVersion", captured)

    from("$projectDir/debian") {
        include("control")
        // `filter(ReplaceTokens, …)` substitutes @aiSandboxServerVersion@ →
        // project.version. Using `expand()` instead would clash with the
        // `${shlibs:Depends}` syntax Debian's control format reserves.
        filter(ReplaceTokens::class, mapOf("tokens" to mapOf("aiSandboxServerVersion" to captured)))
    }
    from("$projectDir/debian") {
        // UC-17 — the debconf `config` script is a maintainer script and must
        // be executable, exactly like postinst/prerm/postrm.
        include("postinst", "prerm", "postrm", "config")
        filePermissions { unix("rwxr-xr-x") }
    }
    from("$projectDir/debian") {
        // UC-17 — the debconf `templates` file is data (questions + types), not
        // a script; ship it 0644.
        include("templates")
        filePermissions { unix("rw-r--r--") }
    }
    into(debControlStagingDir)
}

val prepDebStaging by tasks.registering(Copy::class) {
    group = "distribution"
    description = "Stages the .deb install tree under build/deb-staging/ with the right per-file unix modes."
    dependsOn("bootJar", aisandboxctlJar, generateOpenApiDocs)
    into(debStagingDir)

    // /opt/ai-sandbox-server/lib/*.jar
    from(layout.buildDirectory.dir("libs")) {
        include("aisandbox-server.jar", "aisandboxctl.jar")
        into("opt/ai-sandbox-server/lib")
        filePermissions { unix("rw-r--r--") }
    }

    // /opt/ai-sandbox-server/*.md / openapi.yaml / sample-config.yaml
    from("$projectDir/openapi.yaml") {
        into("opt/ai-sandbox-server")
        filePermissions { unix("rw-r--r--") }
    }
    from("$projectDir/STREAM_PROTOCOL.md") {
        into("opt/ai-sandbox-server")
        filePermissions { unix("rw-r--r--") }
    }
    from("$projectDir/README.md") {
        into("opt/ai-sandbox-server")
        filePermissions { unix("rw-r--r--") }
    }
    from("$projectDir/sample-config.yaml") {
        into("opt/ai-sandbox-server")
        filePermissions { unix("rw-r--r--") }
    }

    // /opt/ai-sandbox-server/host/* — POSIX shell scripts at 0755,
    // the compose context at 0644. (UC-27 — Linux-only; no .ps1 mirrors.)
    // UC-27 — devtools-select.sh / devtools-ui.sh are the shared raw-mode
    // selector (the Java CLI shells out to host/devtools-select.sh).
    val hostExecutables = listOf(
        "spawn.sh", "clean.sh", "lifecycle.sh", "attach.sh", "lib.sh", "setup.sh", "entrypoint.sh",
        "devtools-select.sh", "devtools-ui.sh")
    hostExecutables.forEach { name ->
        from(rootProject.file(name)) {
            into("opt/ai-sandbox-server/host")
            filePermissions { unix("rwxr-xr-x") }
        }
    }
    // UC-27 — devtools.d/ capability manifests. Needed both by the selector and
    // by the container build context (SandboxDockerfile does `COPY devtools.d/`).
    from(rootProject.file("devtools.d")) {
        into("opt/ai-sandbox-server/host/devtools.d")
        filePermissions { unix("rw-r--r--") }
    }
    val hostData = listOf(
        // UC22 § AC13 — docker-compose.kvm.yml must ship beside
        // docker-compose.yml so spawn.sh can layer the /dev/kvm override for
        // .deb-installed / server-spawned sessions; mode 0644 like the other
        // compose context files.
        // UC-26 § AC5,AC7 — docker-compose.dind.yml ships alongside for the
        // same reason: lib.sh layers it onto AI_SANDBOX_EXTRA_COMPOSE_FILES
        // when `dind` is enabled, so a .deb / server-spawned session needs it
        // present beside host/docker-compose.yml or the DinD override never
        // applies. Mode 0644 like the other compose context files.
        // UC-101 § AC1,AC3 — docker-compose.gpu.yml ships alongside for the same
        // reason: spawn.sh's inject_host_gpu_passthrough layers it onto
        // AI_SANDBOX_EXTRA_COMPOSE_FILES on a GPU-capable Linux host, so a .deb /
        // server-spawned session needs it beside host/docker-compose.yml or the
        // host-wide GPU override never applies. Mode 0644.
        "docker-compose.yml", "docker-compose.kvm.yml", "docker-compose.dind.yml", "docker-compose.gpu.yml", "SandboxDockerfile",
    )
    hostData.forEach { name ->
        from(rootProject.file(name)) {
            into("opt/ai-sandbox-server/host")
            filePermissions { unix("rw-r--r--") }
        }
    }
    // git-hooks/ — preserve exec bit (matches releaseBundle).
    from(rootProject.file("git-hooks")) {
        into("opt/ai-sandbox-server/host/git-hooks")
        filePermissions { unix("rwxr-xr-x") }
    }
    // UC22 § AC8,AC13 — container-bin/ is in the container build context
    // (SandboxDockerfile COPYs container-bin/aisandbox-emulator); ship it in
    // host/ so a bundled `docker compose build` resolves the COPY. Preserve
    // the +x bit on aisandbox-emulator (matches git-hooks/ above).
    from(rootProject.file("container-bin")) {
        into("opt/ai-sandbox-server/host/container-bin")
        filePermissions { unix("rwxr-xr-x") }
    }

    // /lib/systemd/system/*.{service,path} — Debian-canonical location for
    // distro-provided units (vs /etc/systemd/system/ which is reserved for
    // local-admin overrides per systemd.unit(5)). Copies the whole systemd/
    // dir so ai-sandbox-server.service AND the UC-84 self-update units
    // (ai-sandbox-updater.service + ai-sandbox-updater.path) all land here at
    // 0644 (block-2 in jdeb; these are data files, not *.sh scripts).
    from("$projectDir/systemd") {
        into("lib/systemd/system")
        filePermissions { unix("rw-r--r--") }
    }

    // UC-84 — /opt/ai-sandbox-server/updater/ai-sandbox-updater.sh — the
    // root-owned, parameter-free self-updater. Lives in a dedicated dir,
    // SEPARATE from host/ (which the server can shell out to) and NOT in
    // HostScriptLocator, so the server has no exec path to it. *.sh → 0755 via
    // jdeb block-1 (named-pattern), matching the host scripts.
    from(rootProject.file("ai-sandbox-updater.sh")) {
        into("opt/ai-sandbox-server/updater")
        filePermissions { unix("rwxr-xr-x") }
    }

    // /usr/bin/aisandboxctl — UC08 § AC1. Thin POSIX shell wrapper that
    // execs `/usr/bin/java -jar /opt/ai-sandbox-server/lib/aisandboxctl.jar`
    // so operators can type `aisandboxctl …` instead of the long form.
    // The .deb owns /usr/bin/aisandboxctl directly; the zip-install path
    // ships the same wrapper under bin/ at the bundle root and asks the
    // operator to symlink it onto PATH (see `releaseBundle` below).
    from("$projectDir/wrapper/aisandboxctl") {
        into("usr/bin")
        filePermissions { unix("rwxr-xr-x") }
    }
}

val debPackage by tasks.registering {
    group = "distribution"
    description = "Builds ai-sandbox-server_<version>_amd64.deb via jdeb's Ant task."
    dependsOn(prepDebStaging, prepDebControl)

    val outFile = layout.buildDirectory
        .file("distributions/ai-sandbox-server_${project.version}_amd64.deb")
    val controlDir = debControlStagingDir
    val stagingRoot = debStagingDir
    val pkgVersion = project.version.toString()

    inputs.dir(stagingRoot)
    inputs.dir(controlDir)
    inputs.property("version", pkgVersion)
    outputs.file(outFile)

    doLast {
        // Ensure parent dir exists — jdeb does NOT mkdir for destfile.
        outFile.get().asFile.parentFile.mkdirs()

        // Register and invoke the jdeb Ant task. The DebAntTask's
        // public setters (`setDestfile`, `setControl`, `setVerbose`,
        // `addData(Data)`) are empirically confirmed via javap on
        // jdeb-1.14.jar; the Data type extends PatternSet (so it
        // carries `include`/`exclude` sub-elements) and adds
        // `src`/`type`/`addMapper(Mapper)`; the Mapper type carries
        // `type`/`prefix`/`filemode`/`dirmode`/`user`/`group`.
        //
        // ---- Per-file mode model (CI regression caught 2026-05-19) ----
        // jdeb's DataProducerDirectory does NOT read FS modes; every
        // file entry starts from `Producers.defaultFileEntryWithName`
        // which hardcodes mode 0644. The Mapper only OVERRIDES this if
        // its `filemode` is set (>-1). My first cut left filemode
        // unset and relied on FS-mode preservation; the result was
        // uniform 0644, breaking +x on every host script and crashing
        // boot at HostScriptLocator.validate.
        //
        // Fix: two `<data type=directory>` blocks over the SAME staging
        // tree, with disjoint include/exclude patterns and explicit
        // fileMode mappers.
        //   * Block 1 — *.sh + git-hooks/pre-commit → filemode=755.
        //   * Block 2 — everything else            → filemode=644.
        // Directory entries (e.g. opt/, opt/ai-sandbox-server/, host/)
        // come from Block 2's getIncludedDirectories() ONLY — Block 1's
        // patterns are file-shaped, so DirectoryScanner reports zero
        // matching directories. No duplicate-entry collisions in the
        // resulting tar.
        // ---- Named-file include exception (UC08) ----
        // /usr/bin/aisandboxctl is a wrapper shim with no .sh suffix —
        // adding it to Block 1 via an explicit `include name="usr/bin/
        // aisandboxctl"` (with a matching `exclude` on Block 2) keeps
        // the +x bit without broadening the *.sh pattern to /usr/bin.
        // Future single-file executables under similar paths should
        // follow the same named-file include/exclude pattern.
        //
        // Ant has its own classloader and does NOT see the buildscript
        // classpath by default — taskdef must be told where jdeb lives.
        // The buildscript's `classpath` configuration carries every
        // dependency declared in `buildscript { dependencies { ... } }`
        // (including transitives), so we hand that whole FileCollection
        // to Ant as the colon-separated path attribute.
        val jdebClasspath = buildscript.configurations
            .getByName("classpath")
            .asPath
        ant.withGroovyBuilder {
            "taskdef"(
                "name" to "deb",
                "classname" to "org.vafer.jdeb.ant.DebAntTask",
                "classpath" to jdebClasspath,
            )
            "deb"(
                "destfile" to outFile.get().asFile,
                "control" to controlDir.get().asFile,
                "verbose" to false,
            ) {
                // Block 1 — executable bits (0755).
                "data"(
                    "src" to stagingRoot.get().asFile,
                    "type" to "directory",
                ) {
                    "include"("name" to "**/*.sh")
                    "include"("name" to "**/git-hooks/pre-commit")
                    "include"("name" to "usr/bin/aisandboxctl")
                    // UC22 — the in-container emulator helper has no .sh suffix
                    // (it is COPYd into the image at /usr/local/bin/ and exec'd
                    // by the in-sandbox agent); a named-file include keeps its
                    // +x bit without broadening the *.sh pattern. Same
                    // include/exclude pattern as usr/bin/aisandboxctl above.
                    "include"("name" to "**/container-bin/aisandbox-emulator")
                    // UC-26 — the in-container DinD helper is exec'd by
                    // entrypoint.sh (install/start) and by `reconfigure --doctor`;
                    // it has no .sh suffix, so a named-file include keeps its +x
                    // bit in the .deb (jdeb defaults every file to 0644). Mirrors
                    // aisandbox-emulator above.
                    "include"("name" to "**/container-bin/aisandbox-dind")
                    "mapper"(
                        "type" to "perm",
                        "user" to "root",
                        "group" to "root",
                        "filemode" to "755",
                    )
                }
                // Block 2 — data files (0644) + every directory entry.
                "data"(
                    "src" to stagingRoot.get().asFile,
                    "type" to "directory",
                ) {
                    "exclude"("name" to "**/*.sh")
                    "exclude"("name" to "**/git-hooks/pre-commit")
                    "exclude"("name" to "usr/bin/aisandboxctl")
                    "exclude"("name" to "**/container-bin/aisandbox-emulator")
                    // UC-26 — keep aisandbox-dind out of the 0644 block (it is
                    // 0755 via Block 1's named-file include above).
                    "exclude"("name" to "**/container-bin/aisandbox-dind")
                    "mapper"(
                        "type" to "perm",
                        "user" to "root",
                        "group" to "root",
                        "filemode" to "644",
                    )
                }
            }
        }

        logger.lifecycle("Built .deb: ${outFile.get().asFile} (version $pkgVersion)")
    }
}

// Wire .deb into `assemble` so a plain `:server:assemble` produces it
// alongside the two jars. `:server:build` includes `assemble`, so CI's
// existing `./gradlew :server:build` invocation automatically picks
// the .deb up. The release zip (`releaseBundle`) is unchanged.
tasks.named("assemble") {
    dependsOn(debPackage)
}

tasks.register("printVersion") {
    doLast { println(project.version) }
}
