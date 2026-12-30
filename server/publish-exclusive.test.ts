import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";

const tempDirs: string[] = [];
function tempDir() {
  const dir = mkdtempSync(join(tmpdir(), "omb-publish-excl-"));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.resetModules();
  for (const dir of tempDirs.splice(0)) rmSync(dir, { recursive: true, force: true });
});

describe("publishExclusive Android SELinux fallback", () => {
  it("falls back to COPYFILE_EXCL when linkSync throws EACCES on android, and refuses to overwrite", async () => {
    const eacces = Object.assign(new Error("permission denied, link"), { code: "EACCES", errno: -13, syscall: "link" });
    vi.doMock("node:fs", async (importOriginal) => {
      const actual = await importOriginal<typeof import("node:fs")>();
      return { ...actual, linkSync: () => { throw eacces; } };
    });
    const originalPlatform = process.platform;
    Object.defineProperty(process, "platform", { value: "android", configurable: true });
    try {
      const { publishExclusiveSync } = await import("./publish-exclusive.ts");
      const dir = tempDir();
      const src = join(dir, "src");
      const dst = join(dir, "dst");
      writeFileSync(src, "first");
      publishExclusiveSync(src, dst);
      expect(readFileSync(dst, "utf8")).toBe("first");

      writeFileSync(src, "second");
      expect(() => publishExclusiveSync(src, dst)).toThrow(/EEXIST/);
      expect(readFileSync(dst, "utf8")).toBe("first");
    } finally {
      Object.defineProperty(process, "platform", { value: originalPlatform, configurable: true });
    }
  });

  it("rethrows EACCES on non-android platforms", async () => {
    const eacces = Object.assign(new Error("permission denied, link"), { code: "EACCES", errno: -13, syscall: "link" });
    vi.doMock("node:fs", async (importOriginal) => {
      const actual = await importOriginal<typeof import("node:fs")>();
      return { ...actual, linkSync: () => { throw eacces; } };
    });
    const { publishExclusiveSync } = await import("./publish-exclusive.ts");
    const dir = tempDir();
    const src = join(dir, "src");
    const dst = join(dir, "dst");
    writeFileSync(src, "payload");
    expect(() => publishExclusiveSync(src, dst)).toThrow(/permission denied, link/);
  });

  it("falls back to async copyFile(COPYFILE_EXCL) when fs.promises.link throws EACCES on android", async () => {
    const eacces = Object.assign(new Error("permission denied, link"), { code: "EACCES", errno: -13, syscall: "link" });
    vi.doMock("node:fs/promises", async (importOriginal) => {
      const actual = await importOriginal<typeof import("node:fs/promises")>();
      return { ...actual, link: async () => { throw eacces; } };
    });
    const originalPlatform = process.platform;
    Object.defineProperty(process, "platform", { value: "android", configurable: true });
    try {
      const { publishExclusive } = await import("./publish-exclusive.ts");
      const dir = tempDir();
      const src = join(dir, "src");
      const dst = join(dir, "dst");
      writeFileSync(src, "hello");
      await publishExclusive(src, dst);
      expect(readFileSync(dst, "utf8")).toBe("hello");
      await expect(publishExclusive(src, dst)).rejects.toThrow(/EEXIST/);
    } finally {
      Object.defineProperty(process, "platform", { value: originalPlatform, configurable: true });
    }
  });
});
