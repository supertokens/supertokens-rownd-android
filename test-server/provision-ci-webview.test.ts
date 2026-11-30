import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

test("a tampered provider is rejected before installation", () => {
  const work = mkdtempSync(path.join(os.tmpdir(), "rownd-provider-test-"));
  try {
    const tools = path.join(work, "sdk/build-tools/35.0.0");
    mkdirSync(tools, { recursive: true });
    const executable = (name: string, body: string) => writeFileSync(name, `#!/bin/bash\n${body}\n`, { mode: 0o755 });
    executable(path.join(tools, "apksigner"), "exit 0");
    executable(path.join(work, "curl"), 'while [ "$1" != "-o" ]; do shift; done; printf tampered > "$2"');
    executable(path.join(work, "adb"), 'printf "%s\\n" "$*" >> "$ADB_LOG"\ncase "$*" in *ro.build.version.sdk*) echo 26;; *ro.product.cpu.abilist*) echo x86;; *sys.boot_completed*) echo 1;; "shell service check "*) echo "Service ${4}: found";; esac');
    const log = path.join(work, "adb.log");
    const result = spawnSync("/bin/bash", [path.resolve("test-server/provision-ci-webview.sh")], {
      env: { ...process.env, PATH: `${work}:${process.env.PATH}`, ANDROID_HOME: path.join(work, "sdk"), ADB_LOG: log },
      encoding: "utf8",
    });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /SHA-256 verification failed/);
    assert.doesNotMatch(readFileSync(log, "utf8"), /install|set-webview-implementation/);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
});

for (const brokenPipe of [true, false]) test(brokenPipe ? "recovers from a broken streamed install using non-streaming installation" : "does not retry unrelated install failures", () => {
  const work = mkdtempSync(path.join(os.tmpdir(), "rownd-provider-test-"));
  try {
    const tools = path.join(work, "sdk/build-tools/37.0.0");
    mkdirSync(tools, { recursive: true });
    const executable = (name: string, body: string) => writeFileSync(name, `#!/bin/bash\n${body}\n`, { mode: 0o755 });
    executable(path.join(tools, "apksigner"), "echo 'V3.0 Signer: certificate SHA-256 digest: 6faf3c4140407473400934d117815a21af1cfefc5c0bee61c858bc3d72ba6fe5'");
    executable(path.join(tools, "aapt"), 'echo "package: name=\x27com.google.android.webview\x27"');
    executable(path.join(work, "curl"), 'while [ "$1" != "-o" ]; do shift; done; printf fixture > "$2"');
    executable(path.join(work, "shasum"), "cat >/dev/null; exit 0");
    executable(path.join(work, "adb"), `printf "%s\\n" "$*" >> "$ADB_LOG"\ncase "$*" in *ro.build.version.sdk*) echo 29;; *ro.product.cpu.abilist*) echo x86;; *sys.boot_completed*) echo 1;; "shell service check "*) echo "Service \${4}: found";; "install -r "*) echo "${brokenPipe ? "cmd: Failure calling service package: Broken pipe (32)" : "INSTALL_FAILED_UPDATE_INCOMPATIBLE"}" >&2; exit 1;; esac`);
    const log = path.join(work, "adb.log");
    const result = spawnSync("/bin/bash", [path.resolve("test-server/provision-ci-webview.sh")], {
      env: { ...process.env, PATH: `${work}:${process.env.PATH}`, ANDROID_HOME: path.join(work, "sdk"), ADB_LOG: log },
      encoding: "utf8",
    });
    const calls = readFileSync(log, "utf8");
    assert.match(calls, /install -r /);
    if (brokenPipe) {
      assert.equal(result.status, 0, result.stderr);
      assert.match(calls, /install -r [^\n]*\n(?:[^\n]*\n)*shell service check package\n(?:[^\n]*\n)*install --no-streaming -r /);
      assert.match(calls, /set-webview-implementation/);
    } else {
      assert.notEqual(result.status, 0);
      assert.doesNotMatch(calls, /install --no-streaming|set-webview-implementation/);
    }
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
});

test("fails clearly when the package service never becomes available", () => {
  const work = mkdtempSync(path.join(os.tmpdir(), "rownd-provider-test-"));
  try {
    const tools = path.join(work, "sdk/build-tools/37.0.0");
    mkdirSync(tools, { recursive: true });
    const executable = (name: string, body: string) => writeFileSync(name, `#!/bin/bash\n${body}\n`, { mode: 0o755 });
    executable(path.join(tools, "apksigner"), "echo 'V3.0 Signer: certificate SHA-256 digest: 6faf3c4140407473400934d117815a21af1cfefc5c0bee61c858bc3d72ba6fe5'");
    executable(path.join(tools, "aapt"), 'echo "package: name=\x27com.google.android.webview\x27"');
    executable(path.join(work, "curl"), 'while [ "$1" != "-o" ]; do shift; done; printf fixture > "$2"');
    executable(path.join(work, "shasum"), "cat >/dev/null; exit 0");
    executable(path.join(work, "adb"), 'printf "%s\\n" "$*" >> "$ADB_LOG"\ncase "$*" in *ro.build.version.sdk*) echo 29;; *ro.product.cpu.abilist*) echo x86;; *sys.boot_completed*) echo 1;; "shell service check package") echo "Service package: not found";; "shell service check "*) echo "Service ${4}: found";; esac');
    const log = path.join(work, "adb.log");
    const result = spawnSync("/bin/bash", [path.resolve("test-server/provision-ci-webview.sh")], {
      env: { ...process.env, PATH: `${work}:${process.env.PATH}`, ANDROID_HOME: path.join(work, "sdk"), ADB_LOG: log, WEBVIEW_PROVISION_SERVICE_TIMEOUT_SECONDS: "0" },
      encoding: "utf8",
    });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /were not ready within 0s/);
    assert.doesNotMatch(readFileSync(log, "utf8"), /install|set-webview-implementation/);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
});

for (const { signerPrefix, digest, accepted } of [
  { signerPrefix: "Signer #1", digest: "6faf3c4140407473400934d117815a21af1cfefc5c0bee61c858bc3d72ba6fe5", accepted: true },
  { signerPrefix: "V3.0 Signer:", digest: "6faf3c4140407473400934d117815a21af1cfefc5c0bee61c858bc3d72ba6fe5", accepted: true },
  { signerPrefix: "V3.0 Signer:", digest: "wrong", accepted: false },
  { signerPrefix: "V3.0 Signer:", digest: "6faf3c4140407473400934d117815a21af1cfefc5c0bee61c858bc3d72ba6fe5\nV3.0 Signer: certificate SHA-256 digest: wrong", accepted: false },
]) {
  test(`${accepted ? "accepts" : "rejects"} ${signerPrefix} certificate ${accepted ? "matching" : "not matching"} the trusted signer`, () => {
    const work = mkdtempSync(path.join(os.tmpdir(), "rownd-provider-test-"));
    try {
      const tools = path.join(work, "sdk/build-tools/37.0.0");
      mkdirSync(tools, { recursive: true });
      const executable = (name: string, body: string) => writeFileSync(name, `#!/bin/bash\n${body}\n`, { mode: 0o755 });
      executable(path.join(tools, "apksigner"), `echo '${signerPrefix} certificate SHA-256 digest: ${digest}'`);
      executable(path.join(tools, "aapt"), 'echo "package: name=\x27com.google.android.webview\x27"');
      executable(path.join(work, "curl"), 'while [ "$1" != "-o" ]; do shift; done; printf fixture > "$2"');
      executable(path.join(work, "shasum"), "cat >/dev/null; exit 0");
      executable(path.join(work, "adb"), 'printf "%s\\n" "$*" >> "$ADB_LOG"\ncase "$*" in *ro.build.version.sdk*) echo 29;; *ro.product.cpu.abilist*) echo x86;; *sys.boot_completed*) echo 1;; "shell service check "*) echo "Service ${4}: found";; esac');
      const log = path.join(work, "adb.log");
      const result = spawnSync("/bin/bash", [path.resolve("test-server/provision-ci-webview.sh")], {
        env: { ...process.env, PATH: `${work}:${process.env.PATH}`, ANDROID_HOME: path.join(work, "sdk"), ADB_LOG: log },
        encoding: "utf8",
      });
      if (accepted) {
        assert.equal(result.status, 0, result.stderr);
        assert.match(readFileSync(log, "utf8"), /install -r/);
      } else {
        assert.notEqual(result.status, 0);
        assert.match(result.stderr, /signer verification failed/);
        assert.doesNotMatch(readFileSync(log, "utf8"), /install -r/);
      }
    } finally {
      rmSync(work, { recursive: true, force: true });
    }
  });
}
