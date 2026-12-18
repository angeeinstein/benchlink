// Several raw SCPI commands in one MCP call (tool scpi, argument commands): each command goes
// through the hub like a single scpi call (read-only check, queue, audit), and with check_errors
// the instrument's error queue (:SYSTem:ERRor?) is read after it. Instruments such as the MHO900
// answer an invalid command with nothing but an entry in that queue.
import type { ContentItem, DeviceResult } from "./protocol";

export const MAX_BATCH = 50;
const MAX_ERRORS_READ = 5; // entries read from the error queue after one command

export interface BatchEntry {
  command: string;
  ok: boolean;
  answer?: string;
  error?: string;
  /** What the instrument's error queue held after the command (none: empty queue). */
  instrument_errors?: string[];
  /** Reading the error queue failed: the command's effect is not verified. */
  error_check_failed?: string;
  skipped?: boolean;
}

/** "0,"No error"" and friends: an empty error queue. */
export function isNoError(text: string): boolean {
  return /^\s*[+]?0\s*(,|$)/.test(text);
}

function answerText(content: ContentItem[]): string {
  return content
    .map((c) => (c.type === "text" ? c.text : c.type === "json" ? JSON.stringify(c.data) : `[${c.mime_type} ${c.type}, attached]`))
    .join("\n");
}

export async function scpiBatch(
  call: (command: string) => Promise<DeviceResult>,
  commands: string[],
  checkErrors = true,
  stopOnError = true,
): Promise<{ entries: BatchEntry[]; images: ContentItem[]; failed: number }> {
  const entries: BatchEntry[] = [];
  const images: ContentItem[] = [];
  let failed = 0;
  let stop = false;
  for (const command of commands) {
    if (stop) {
      entries.push({ command, ok: false, skipped: true });
      continue;
    }
    const r = await call(command);
    const e: BatchEntry = { command, ok: r.ok };
    if (r.ok) e.answer = answerText(r.content);
    else e.error = r.error ?? "unknown error";
    images.push(...r.content.filter((c) => c.type === "image"));
    if (checkErrors) {
      const errs: string[] = [];
      for (let i = 0; i < MAX_ERRORS_READ; i++) {
        const q = await call(":SYSTem:ERRor?");
        if (!q.ok) {
          // unverified is not success: counts as a failure (and stops the batch with stop_on_error)
          e.error_check_failed = q.error ?? "unknown error";
          e.ok = false;
          break;
        }
        const t = answerText(q.content).trim();
        if (!t || isNoError(t)) break;
        errs.push(t);
      }
      if (errs.length) {
        e.instrument_errors = errs;
        e.ok = false;
      }
    }
    if (!e.ok) {
      failed++;
      if (stopOnError) stop = true;
    }
    entries.push(e);
  }
  return { entries, images, failed };
}
