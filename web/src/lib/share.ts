import { api, server } from "./api";
import { Notes } from "./crypto";
import type { FileInfo } from "./types";

/**
 * Public links to files. The address is /s/<token>#<the file's key>. Browsers never send what is after the #, so the
 * server finds the file and can't read it. Revoking makes it forget the token.
 */
export interface Share {
  token: string;
  file_id: string;
  message_id: string;
  created_at: number;
}

export const listShares = () => api<Share[]>("GET", "/api/shares");
export const revokeShare = (fileId: string) => api("DELETE", `/api/files/${fileId}/share`);

export const shareLink = (f: FileInfo, token: string) => `${server.url || location.origin}/s/${token}#${f.key}`;

/** What the file is gets encrypted like a note, only with the file's own key. */
export const createShare = async (f: FileInfo) =>
  (await api<{ token: string }>("PUT", `/api/files/${f.id}/share`, { data: new Notes(f.key).seal("share", { body: "", files: [f] }) })).token;

/** For whoever got the link. Throws something else than ApiError and TypeError when the key is wrong. */
export async function openShare(token: string, key: string): Promise<{ file: FileInfo; data: string; report?: string }> {
  // The cloud also says where to write about illegal files.
  const { data, report } = await api<{ data: string; report?: string }>("GET", `/api/shares/${token}`);
  return { file: { ...new Notes(key).open("share", data).files[0], key }, data, report };
}
