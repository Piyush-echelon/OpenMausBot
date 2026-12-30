import { spawnSync } from "node:child_process";
import { rmSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { packageWinArch } from "./prepare-browser.mjs";
import { resolveCliSpawn } from "../server/env-path.ts";

export function prepareWindowsPackage({
  platform = process.platform,
  arch = process.arch,
  env = process.env,
  spawn = spawnSync,
  root = join(dirname(fileURLToPath(import.meta.url)), ".."),
} = {}) {
  // Electron and native modules are selected from the host architecture.
  // Cross-building from x64 would silently omit the target's staged resources.
  packageWinArch(platform, arch, { ...env, OMB_PACKAGE_WIN_ARCH: "arm64" });
  rmSync(join(root, "dist-native", "cua-win32-x64"), { recursive: true, force: true });
  const pnpm = resolveCliSpawn("pnpm", ["package:prepare"]);
  return spawn(pnpm.command, pnpm.args, {
    env: { ...env, OMB_PACKAGE_WIN_ARCH: "arm64", OMB_DUCKDB_ARCH: "arm64" },
    stdio: "inherit",
  });
}

export function packageWindowsArm64({
  platform = process.platform,
  arch = process.arch,
  env = process.env,
  spawn = spawnSync,
} = {}) {
  packageWinArch(platform, arch, { ...env, OMB_PACKAGE_WIN_ARCH: "arm64" });
  const eb = resolveCliSpawn("electron-builder", [
    "--win",
    "nsis",
    "msiWrapped",
    "zip",
    "--arm64",
    "--publish",
    "never",
    "-c.nsis.artifactName=OpenMausBot-${version}-arm64-setup.${ext}",
    "-c.msiWrapped.artifactName=OpenMausBot-${version}-arm64-setup.${ext}",
  ]);
  return spawn(eb.command, eb.args, { env, stdio: "inherit" });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const result = process.argv.includes("--pack") ? packageWindowsArm64() : prepareWindowsPackage();
  if (result.error) throw result.error;
  process.exitCode = result.status ?? 1;
}
