#!/usr/bin/env node
// Stage the self-contained Android tablet bundle into apps/android-tablet/app/src/main/:
//   - jniLibs/arm64-v8a/  : Apache-2.0 Node 24.22.1 (with node:sqlite), libc++_shared.so,
//                           PIE launcher libdshnode.so, and librg.so (16 KB aligned).
//   - assets/omb-ui/      : Built React/Vite frontend (dist/)
//   - assets/omb-server/  : Built self-contained Node server (dist-server/)
//
// Everything staged here is gitignored so large binaries never bloat the repo.
import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import { cpSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const ANDROID_ROOT = resolve(SCRIPT_DIR, "..");
const REPO_ROOT = resolve(ANDROID_ROOT, "..", "..");
const APP_MAIN = join(ANDROID_ROOT, "app", "src", "main");
const CACHE_DIR = join(ANDROID_ROOT, ".cache", "node24-android");

const NODE_RELEASE_TAG = "native-node24.22.1-c5b68634a6";
const NODE_ARCHIVE_NAME = `${NODE_RELEASE_TAG}.tar.gz`;
const NODE_ARCHIVE_URL = `https://github.com/jackwener/DSH-Android/releases/download/${NODE_RELEASE_TAG}/${NODE_ARCHIVE_NAME}`;
const NODE_ARCHIVE_SHA256 = "0296ea617f56333bde16bf152806ac624605dd18142fb92b94f7f196723cde76";

const KEEP_LIBS = ["libnode.so", "libc++_shared.so", "libdshnode.so", "librg.so"];

function sha256File(filePath) {
  return createHash("sha256").update(readFileSync(filePath)).digest("hex");
}

function run(cmd, args, opts = {}) {
  const result = spawnSync(cmd, args, { stdio: "inherit", ...opts });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(`${cmd} ${args.join(" ")} exited with ${result.status}`);
}

async function downloadNodeArchive() {
  mkdirSync(CACHE_DIR, { recursive: true });
  const archivePath = join(CACHE_DIR, NODE_ARCHIVE_NAME);
  if (existsSync(archivePath) && sha256File(archivePath) === NODE_ARCHIVE_SHA256) {
    console.log(`Using cached verified ${NODE_ARCHIVE_NAME}`);
    return archivePath;
  }
  console.log(`Downloading ${NODE_ARCHIVE_URL} ...`);
  const response = await fetch(NODE_ARCHIVE_URL, { redirect: "follow", signal: AbortSignal.timeout(180_000) });
  if (!response.ok) throw new Error(`Download failed: HTTP ${response.status}`);
  const bytes = Buffer.from(await response.arrayBuffer());
  const actual = createHash("sha256").update(bytes).digest("hex");
  if (actual !== NODE_ARCHIVE_SHA256) {
    throw new Error(`SHA-256 mismatch for ${NODE_ARCHIVE_NAME}: expected ${NODE_ARCHIVE_SHA256}, got ${actual}`);
  }
  writeFileSync(archivePath, bytes);
  console.log(`Verified ${NODE_ARCHIVE_NAME} (${(bytes.length / 1024 / 1024).toFixed(1)} MB)`);
  return archivePath;
}

function ensureWebAndServerBuilds() {
  const distDir = join(REPO_ROOT, "dist");
  const distServerDir = join(REPO_ROOT, "dist-server");
  if (!existsSync(join(distDir, "index.html"))) {
    console.log("Building UI bundle (vite build)...");
    run("pnpm", ["exec", "vite", "build"], { cwd: REPO_ROOT });
  }
  if (!existsSync(join(distServerDir, "index.js"))) {
    console.log("Building server bundle (pnpm build:server)...");
    run("pnpm", ["run", "build:server"], { cwd: REPO_ROOT });
  }
  return { distDir, distServerDir };
}

async function main() {
  const archivePath = await downloadNodeArchive();
  const extractDir = join(CACHE_DIR, "extracted");
  rmSync(extractDir, { recursive: true, force: true });
  mkdirSync(extractDir, { recursive: true });
  run("tar", ["-xzf", archivePath, "-C", extractDir]);

  const jniOut = join(APP_MAIN, "jniLibs", "arm64-v8a");
  rmSync(jniOut, { recursive: true, force: true });
  mkdirSync(jniOut, { recursive: true });
  for (const lib of KEEP_LIBS) {
    const src = join(extractDir, "arm64-v8a", lib);
    if (!existsSync(src)) throw new Error(`Missing expected library in archive: ${lib}`);
    cpSync(src, join(jniOut, lib));
  }
  console.log(`Staged ${KEEP_LIBS.join(", ")} -> ${jniOut}`);

  const { distDir, distServerDir } = ensureWebAndServerBuilds();
  const assetsDir = join(APP_MAIN, "assets");
  const uiOut = join(assetsDir, "omb-ui");
  const serverOut = join(assetsDir, "omb-server");
  rmSync(uiOut, { recursive: true, force: true });
  rmSync(serverOut, { recursive: true, force: true });
  mkdirSync(assetsDir, { recursive: true });
  cpSync(distDir, uiOut, { recursive: true });
  cpSync(distServerDir, serverOut, { recursive: true });

  const pkg = JSON.parse(readFileSync(join(REPO_ROOT, "package.json"), "utf8"));
  const contentHash = createHash("sha256")
    .update(readFileSync(join(uiOut, "index.html")))
    .update(readFileSync(join(serverOut, "index.js")))
    .digest("hex")
    .slice(0, 12);
  const stamp = `${pkg.version}+${NODE_RELEASE_TAG}+${contentHash}`;
  writeFileSync(join(assetsDir, "omb-runtime-version.txt"), `${stamp}\n`);
  console.log(`Staged UI + server assets (stamp: ${stamp})`);
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
