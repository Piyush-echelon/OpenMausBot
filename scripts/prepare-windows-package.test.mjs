import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { packageWindowsArm64, prepareWindowsPackage } from "./prepare-windows-package.mjs";

const temporaryDirectories = [];
afterEach(() => {
  for (const directory of temporaryDirectories.splice(0)) fs.rmSync(directory, { recursive: true, force: true });
});

describe("prepareWindowsPackage", () => {
  it("refuses non-arm64 hosts before deleting staged files or spawning pnpm", () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "omb-win-arm64-"));
    temporaryDirectories.push(root);
    const cua = path.join(root, "dist-native", "cua-win32-x64");
    fs.mkdirSync(cua, { recursive: true });
    const spawn = vi.fn();
    expect(() => prepareWindowsPackage({ platform: "win32", arch: "x64", root, spawn })).toThrow(/native arm64 host/);
    expect(() => packageWindowsArm64({ platform: "win32", arch: "x64", spawn })).toThrow(/native arm64 host/);
    expect(fs.existsSync(cua)).toBe(true);
    expect(spawn).not.toHaveBeenCalled();
  });

  it("removes stale x64 CUA output and passes arm64 env vars to pnpm package:prepare", () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "omb-win-arm64-"));
    temporaryDirectories.push(root);
    const cua = path.join(root, "dist-native", "cua-win32-x64");
    fs.mkdirSync(cua, { recursive: true });
    const spawn = vi.fn(() => ({ status: 0 }));
    prepareWindowsPackage({ platform: "win32", arch: "arm64", root, env: { EXISTING: "1" }, spawn });
    expect(fs.existsSync(cua)).toBe(false);
    expect(spawn).toHaveBeenCalledWith(
      expect.any(String),
      expect.arrayContaining(["package:prepare"]),
      expect.objectContaining({
        env: { EXISTING: "1", OMB_PACKAGE_WIN_ARCH: "arm64", OMB_DUCKDB_ARCH: "arm64" },
      }),
    );
  });

  it("passes explicit targets and literal artifactName templates to electron-builder when packing", () => {
    const spawn = vi.fn(() => ({ status: 0 }));
    packageWindowsArm64({ platform: "win32", arch: "arm64", env: {}, spawn });
    expect(spawn).toHaveBeenCalledWith(
      expect.any(String),
      expect.arrayContaining([
        "--win",
        "nsis",
        "msiWrapped",
        "zip",
        "--arm64",
        "--publish",
        "never",
        "-c.nsis.artifactName=OpenMausBot-${version}-arm64-setup.${ext}",
        "-c.msiWrapped.artifactName=OpenMausBot-${version}-arm64-setup.${ext}",
      ]),
      expect.anything(),
    );
  });
});
