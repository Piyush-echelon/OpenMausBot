// Atomic create-if-not-exists file publish with Android SELinux fallback.
// Android untrusted_app denies hardlinks (link/linkSync) inside app_data_file
// with EACCES, while O_CREAT|O_EXCL (COPYFILE_EXCL) works atomically.
import { constants, copyFileSync, linkSync } from "node:fs";
import { copyFile, link } from "node:fs/promises";

const LINK_FALLBACK_CODES = new Set(["EPERM", "ENOTSUP", "EOPNOTSUPP", "EXDEV", "ENOSYS", "EINVAL", "EMLINK"]);

function shouldFallback(error: unknown): boolean {
  const code = (error as NodeJS.ErrnoException | null)?.code;
  if (!code) return false;
  return LINK_FALLBACK_CODES.has(code) || (code === "EACCES" && process.platform === "android");
}

export function publishExclusiveSync(from: string, to: string): void {
  try {
    linkSync(from, to);
  } catch (error) {
    if (!shouldFallback(error)) throw error;
    copyFileSync(from, to, constants.COPYFILE_EXCL);
  }
}

export async function publishExclusive(from: string, to: string): Promise<void> {
  try {
    await link(from, to);
  } catch (error) {
    if (!shouldFallback(error)) throw error;
    await copyFile(from, to, constants.COPYFILE_EXCL);
  }
}
