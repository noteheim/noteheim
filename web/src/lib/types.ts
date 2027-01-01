export interface FileInfo {
  id: string;
  name: string;
  mime: string;
  size: number;
  width: number | null;
  height: number | null;
  duration: number | null;
  thumbhash: string | null;
  has_thumb: boolean;
  /** Of a sound: how loud it is from start to end, 48 bytes in Base64. */
  waveform?: string;
  /** A video without a sound track. Missing when it isn't known. */
  silent?: true;
  /** Decrypts the file and its thumbnail. */
  key: string;
}

export interface Preview {
  title: string;
  description: string;
}

/** A message as the server has it. */
export interface WireMessage {
  id: string;
  /** The encrypted `body`, `files`, `preview`, `remind_at`, `pinned_at` and `archived_at`. Missing when deleted, and in answers to whoever has just sent it. */
  data?: string;
  created_at: number;
  edited_at?: number;
  deleted?: true;
  seq: number;
}

export interface Message {
  id: string;
  body: string;
  created_at: number;
  edited_at?: number | null;
  deleted?: boolean;
  /** The account's change number. Absent while the message only exists on this device. */
  seq?: number;
  files: FileInfo[];
  /** Only when the body is a single link. The title is empty until a device that can open pages adds it. */
  preview?: Preview | null;
  /** When to remind, in ms. */
  remind_at?: number | null;
  /** When it was pinned, in ms. */
  pinned_at?: number | null;
  /** When it was put in the archive, in ms. Missing for what is in the chat. */
  archived_at?: number | null;
}

/** A change waiting to reach the server. */
export interface Op {
  /** Position in the queue. */
  n: number;
  kind: "create" | "edit" | "remind" | "pin" | "archive" | "delete";
  id: string;
  body: string;
  files: FileInfo[];
  remind_at?: number | null;
  pinned_at?: number | null;
  /** Null brings it back to the chat. */
  archived_at?: number | null;
  /** Written by the app and not by a person: a transcript, or the end of a live location. It isn't marked as edited, and never replaces what somebody wrote. */
  quiet?: true;
  /** What the note said before this change, so that it can be merged with other changes. */
  base?: string;
  /** Text never waits behind a large upload: each lane is sent in order, independently. */
  lane: "text" | "upload";
  created_at: number;
  /** Written before this device had a server. The note keeps its time there. */
  moved?: true;
  /** Set when the server refused it for good. The user decides what happens next. */
  error?: string;
  /** The account's space is full, and the file that didn't fit needs this many bytes. */
  need?: number;
  /** One of the files is too large for the plan. */
  big?: boolean;
}

export interface Me {
  /** 0 without a server. */
  id: number;
  name: string;
  /** Only on a server of your own. */
  is_admin?: boolean;
  /** Only in the cloud. */
  plan?: PlanName;
  /** The plan is paid by the year, when it could be by the month too. */
  yearly?: boolean;
}
export type PlanName = "free" | "plus" | "power";

/** Whoever uses the desktop app without a server. This device has the only copy of the notes. */
export const NOBODY: Me = { id: 0, name: "" };
