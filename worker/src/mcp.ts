// MCP server: a fixed set of tools. What a device can do comes from its manifest.

import { McpServer } from "@modelcontextprotocol/server";
import { getMcpAuthContext } from "agents/mcp/server";
import { z } from "zod";
import * as db from "./db";
import { emergencyStop, hub, listDeviceSummaries } from "./devices";
import type { Env, UserProps } from "./env";
import { type ActionSpec, agentMayRead, agentMayReadEvent, agentMayReadSomeEvents, DEVICE_ID_RE, type DeviceResult, MAX_TIMEOUT_MS, type McpContent, SCPI_ACTION, toMcpContent } from "./protocol";
import { MAX_BATCH, scpiBatch } from "./scpibatch";

type ToolResult = { content: McpContent[]; isError?: boolean };

function text(t: string, isError = false): ToolResult {
  return { content: [{ type: "text", text: t }], ...(isError ? { isError: true } : {}) };
}

function json(data: unknown): ToolResult {
  return text(JSON.stringify(data, null, 1));
}

function deviceResult(r: DeviceResult): ToolResult {
  const content = toMcpContent(r.content);
  if (!r.ok) {
    content.unshift({ type: "text", text: `Error: ${r.error ?? "unknown error"}` });
    return { content, isError: true };
  }
  if (content.length === 0) content.push({ type: "text", text: "OK" });
  return { content };
}

/** Up to so many actions, describe_device answers with every schema at once. */
const FULL_ACTIONS = 20;

/** An action without its schema: enough to choose it. */
function briefAction(a: ActionSpec): Record<string, unknown> {
  const req = new Set(a.input_schema?.required ?? []);
  const args = Object.keys(a.input_schema?.properties ?? {}).map((n) => (req.has(n) ? `${n}*` : n));
  return {
    name: a.name,
    description: a.description,
    ...(args.length ? { args: args.join(", ") } : {}),
    ...(a.mutating ? { mutating: true } : {}),
    ...(a.access && a.access !== "normal" ? { access: a.access } : {}),
    ...(a.check_action ? { check_action: a.check_action } : {}),
  };
}

/** What describe_device lists at first, and what it says about the actions it leaves out (advanced). */
export function listed(actions: ActionSpec[]): { actions: ActionSpec[]; note: string } {
  const more = actions.filter((a) => a.advanced).map((a) => a.name);
  return {
    actions: actions.filter((a) => !a.advanced),
    note: more.length
      ? `Not listed, as they are for testing and service and not for everyday use: ${more.join(", ")}. Only when the user asks for such a test, or when the normal actions do not do on this device: describe_device(device_id, actions: [...]) tells what they do.`
      : "",
  };
}

const deviceIdSchema = z.string().regex(DEVICE_ID_RE).describe("Device id, as returned by list_devices");

export function createServer(env: Env): McpServer {
  const server = new McpServer({ name: "benchlink", version: "0.1.0" });
  const caller = () => {
    const props = getMcpAuthContext()?.props as UserProps | undefined;
    return props?.login ?? "unknown";
  };
  // the AI agent's name as its OAuth client registered (tokens from before this have none)
  const client = () => {
    const props = getMcpAuthContext()?.props as UserProps | undefined;
    return typeof props?.client === "string" ? props.client : null;
  };

  async function ensureDevice(id: string): Promise<string | null> {
    return (await db.getDevice(env.DB, id)) ? null : `unknown device '${id}'. Use list_devices.`;
  }

  server.registerTool(
    "list_devices",
    {
      description: "List the lab devices connected to benchlink: id, kind, model, online state, last_seen, read-only flag, and gateway_id: the phone or PC an instrument is plugged into (null for a device of its own).",
      inputSchema: z.object({}),
      annotations: { readOnlyHint: true },
    },
    async () => json(await listDeviceSummaries(env, undefined, true)),
  );

  server.registerTool(
    "describe_device",
    {
      description:
        "Describe a device: its description and the actions it supports, with JSON-schema parameters and whether each action changes the instrument (mutating). Call this before using `call`. " +
        "For a device with many actions the first answer has only their names, descriptions and argument names; ask again with `actions` for the full schemas of those you need.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        actions: z.array(z.string().max(64)).min(1).max(64).optional().describe("Names of actions: answers with only these, each with its full schema"),
      }),
      annotations: { readOnlyHint: true },
    },
    async ({ device_id, actions: wanted }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      const row = await db.getDevice(env.DB, device_id);
      const s = await hub(env, device_id).status(device_id);
      if (!s.manifest) return text(`device '${device_id}' has never connected, so its actions are unknown`, true);
      const actions = [...s.manifest.actions];
      if (s.manifest.supports_scpi) actions.push(s.scpi_access === "normal" ? SCPI_ACTION : { ...SCPI_ACTION, access: s.scpi_access });
      if (wanted) {
        const unknown = wanted.filter((n) => !actions.some((a) => a.name === n));
        return json({
          device_id,
          online: s.online,
          actions: actions.filter((a) => wanted.includes(a.name)),
          ...(unknown.length ? { unknown_actions: unknown, available: actions.map((a) => a.name) } : {}),
        });
      }
      const { actions: usual, note: more } = listed(actions);
      const brief = usual.length > FULL_ACTIONS;
      return json({
        device_id,
        vendor: s.manifest.vendor,
        model: s.manifest.model,
        kind: s.manifest.kind,
        description: s.manifest.description,
        online: s.online,
        last_seen: s.last_seen,
        read_only: !!row?.read_only,
        supports_scpi: s.manifest.supports_scpi,
        ...(s.manifest.traits ? { traits: s.manifest.traits } : {}),
        ...(s.manifest.telemetry ? { telemetry_channels: s.manifest.telemetry } : {}),
        actions: brief ? usual.map(briefAction) : usual,
        notes: [
          brief ? `This device has ${usual.length} actions, so only names, descriptions and argument names are listed here (* = required). Before you call one, get its full schema with describe_device(device_id, actions: ["name", ...]).` : "",          "Run actions with call(device_id, action, args). Use the scpi tool for raw SCPI.",
          more,
          s.manifest.supports_scpi && s.scpi_access === "explicit" ? "Raw SCPI: queries are free; a command that changes the instrument needs confirm: true, only when the user explicitly asked for exactly that change." : "",
          "access (missing = normal): 'explicit' needs confirm: true in call, only when the user explicitly asked for this exact change; 'dashboard' only a person in the dashboard; 'none' nobody through benchlink.",
          s.manifest.telemetry ? "This device sends telemetry: read it with get_telemetry." : "",
          s.manifest.traits?.includes("camera/1")
            ? "This is a camera: capture returns a picture. If capture has access 'explicit', take pictures only when the user asked for them (confirm: true); if it is 'normal', you may take pictures whenever they help (free is the default; the owner can set ask first or off). Where capture has crop, take only the part you need (e.g. an instrument's display) and read it yourself; wait_for_change (where offered) answers when that part changes, so you need not poll."
            : "",
          s.manifest.traits?.includes("audio/1")
            ? "This is a microphone: record_audio returns a WAV recording (audio content), a summary with the level and the loudest frequency over time (beeps, tones, a hum) and a spectrogram picture; for more than about 10 s pass timeout_ms of at least seconds × 1000 + 20000. If record_audio has access 'explicit', record only when the user asked for it (confirm: true); if it is 'normal' (the default), you may record whenever it helps."
            : "",
          s.manifest.traits?.includes("audio_out/1")
            ? "This device has a signal output (a phone's headset jack): play and sweep run in the background until stop; frequency_response (where offered) measures an audio circuit between the jack's output and its microphone input. The output is AC only, about 1 V at most; mind what is connected."
            : "",
          s.manifest.traits?.includes("bluetooth/1")
            ? "This device has Bluetooth: scan lists devices nearby, and any of them can be used (ble_services, ble_read, ble_listen; ble_write and serial are writes). Bytes are hex; UUIDs may be short (180f)."
            : "",
          s.manifest.traits?.includes("measure/1")
            ? "This phone measures on its own (measure/1): measure (waits, up to ~4.5 min; pass timeout_ms of the duration × 1000 + 20000) or measure_start with measure_status / measure_result / measure_stop. Give a preset (measure_presets lists them: stopwatches by sound, shock, camera; drop height; pitch; vibration spectrum; pendulum; spring; elevator; rotation by sound, by camera and flashlight, stroboscope; LED blinking) or your own pipeline of steps (formula, events, timer, stats, frequency, spectrum, slope, smooth, derivative, integral, baseline) over the inputs get_info lists. The phone computes at full rate and returns numbers; ask measure_presets with a name to see a whole pipeline as an example."
            : "",
          s.manifest.traits?.includes("session/1")
            ? "This phone records sessions (session/1): session_start (sensors, and audio, location and the signal strength of one device where the user wants them, up to 60 min), session_mark for a moment, session_stop. The files stay on the phone; a person downloads them in the dashboard. Read them in steps: session_info, then session_sensors / session_audio / session_location / session_signal of the whole session as an overview, then only the time range you need. All times are seconds since the session's start."
            : "",
          s.manifest.traits?.includes("series/1")
            ? "This phone takes picture series (series/1): to watch a display for minutes to hours, series_start with crop on the display (every_s, or on_change where offered) instead of many captures; the phone goes on by itself. Look at the first picture it answers with, then read with series_sheet: the whole series first, then the range you need, then single pictures with series_picture. It works while the series runs. For a quick movement, clip_record (where offered) films a few seconds at the camera's highest frame rate; its frames are read the same way, each with its exact time. For what is far too faint or slow for one picture (stars, light trails), long_exposure (where offered) collects light for seconds to hours in the background; the newest picture is the result so far."
            : "",
          row?.read_only ? "This device is read-only: mutating actions and non-query SCPI commands are refused." : "",
        ].filter(Boolean),
      });
    },
  );

  server.registerTool(
    "call",
    {
      description:
        "Run one of a device's actions (see describe_device). Returns text, JSON (as text) or images. Requests to one device run one at a time. " +
        "Actions with access 'explicit' (e.g. changing hard limits, or anything the owner set to ask first) need confirm: true, which you may only set when the user explicitly asked for exactly this in the current conversation. " +
        "Actions with access 'dashboard' can only be run by a person in the benchlink dashboard.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        action: z.string().min(1).max(64).describe("Action name from describe_device"),
        args: z.record(z.string(), z.unknown()).optional().describe("Arguments object matching the action's input_schema"),
        timeout_ms: z.number().int().min(100).max(MAX_TIMEOUT_MS).optional().describe("Default 30000"),
        confirm: z
          .boolean()
          .optional()
          .describe("Only for actions with access 'explicit', and only when the user explicitly asked for exactly this change. Never set it on your own initiative."),
      }),
    },
    async ({ device_id, action, args, timeout_ms, confirm }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      if (action === "emergency_stop") {
        const r = await emergencyStop(env, device_id, caller(), "call", client());
        return deviceResult(r[device_id]);
      }
      const r = await hub(env, device_id).call({ deviceId: device_id, action, args: args ?? {}, timeoutMs: timeout_ms, caller: caller(), client: client(), tool: "call", source: "mcp", confirmed: confirm === true });
      return deviceResult(r);
    },
  );

  server.registerTool(
    "scpi",
    {
      description:
        "Send raw SCPI to a device that supports SCPI. Queries (header ending in '?', e.g. *IDN?) return the answer; other commands return OK. On read-only devices only queries are allowed. " +
        "Where the owner set the device to ask first (describe_device: scpi has access 'explicit'), commands that are not queries need confirm: true, which you may only set when the user explicitly asked for exactly this. " +
        `Several commands: pass commands (a list, at most ${MAX_BATCH}) instead of command; each is sent in turn and, with check_errors (default true), the instrument's error queue (:SYSTem:ERRor?) is read after it, because many instruments report an invalid command only there. The batch stops at the first failure unless stop_on_error is false. The result lists each command with its answer or error.`,
      inputSchema: z.object({
        device_id: deviceIdSchema,
        command: z.string().min(1).max(4096).optional(),
        commands: z.array(z.string().min(1).max(4096)).min(1).max(MAX_BATCH).optional(),
        check_errors: z.boolean().optional().describe("with commands: read :SYSTem:ERRor? after each command (default true)"),
        stop_on_error: z.boolean().optional().describe("with commands: stop at the first failed command (default true)"),
        timeout_ms: z.number().int().min(100).max(MAX_TIMEOUT_MS).optional(),
        confirm: z.boolean().optional().describe("Only where scpi has access 'explicit', and only when the user explicitly asked for exactly these changes. Never set it on your own initiative."),
      }),
    },
    async ({ device_id, command, commands, check_errors, stop_on_error, timeout_ms, confirm }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      if ((command === undefined) === (commands === undefined)) return text("give either command or commands", true);
      const one = (cmd: string) => {
        const args: Record<string, unknown> = { command: cmd };
        if (timeout_ms) args.timeout_ms = timeout_ms;
        return hub(env, device_id).call({ deviceId: device_id, action: "scpi", args, timeoutMs: timeout_ms ? timeout_ms + 1000 : undefined, caller: caller(), client: client(), tool: "scpi", source: "mcp", confirmed: confirm === true });
      };
      if (command !== undefined) return deviceResult(await one(command));
      const r = await scpiBatch(one, commands!, check_errors !== false, stop_on_error !== false);
      const summary = { sent: r.entries.filter((e) => !e.skipped).length, failed: r.failed, results: r.entries };
      return { content: [{ type: "text", text: JSON.stringify(summary, null, 1) }, ...toMcpContent(r.images)], ...(r.failed ? { isError: true } : {}) };
    },
  );

  server.registerTool(
    "emergency_stop",
    {
      description:
        "Put one device, or all devices (\"all\"), into its safe state immediately (e.g. generator or supply outputs off). Bypasses the request queue.",
      inputSchema: z.object({ device_id: z.union([z.literal("all"), deviceIdSchema]) }),
      annotations: { destructiveHint: false, idempotentHint: true },
    },
    async ({ device_id }) => {
      if (device_id !== "all") {
        const err = await ensureDevice(device_id);
        if (err) return text(err, true);
      }
      const results = await emergencyStop(env, device_id, caller(), "emergency_stop", client());
      const summary = Object.fromEntries(
        Object.entries(results).map(([id, r]) => [id, r.ok ? { ok: true, result: toMcpContent(r.content).map((c) => (c.type === "text" ? c.text : "[image]")).join("\n") } : { ok: false, error: r.error }]),
      );
      const allOk = Object.values(results).every((r) => r.ok);
      return { content: [{ type: "text", text: JSON.stringify(summary, null, 1) }], ...(allOk ? {} : { isError: true }) };
    },
  );

  server.registerTool(
    "get_audit_log",
    {
      description: "Recent requests sent to devices (newest first): time, caller, device, tool/action, arguments, result and duration.",
      inputSchema: z.object({
        device_id: deviceIdSchema.optional(),
        limit: z.number().int().min(1).max(500).optional().describe("Default 50"),
      }),
      annotations: { readOnlyHint: true },
    },
    async ({ device_id, limit }) => {
      const rows = await db.readAudit(env.DB, device_id, limit ?? 50);
      return json(rows.map((r) => ({ ...r, ok: !!r.ok })));
    },
  );

  server.registerTool(
    "get_telemetry",
    {
      description:
        "Measurements a device streams continuously (e.g. voltage and current of a power supply), for a time range. " +
        "Each channel comes as raw samples (t_s = seconds since 'from', v) or, when there are more than max_points, as min/max/mean per bucket (t0_s, bucket_s, v_min, v_max, v_mean). " +
        "'latest' is the newest sample.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        channels: z.array(z.string().max(64)).max(32).optional().describe("Channel names (default: all)"),
        minutes: z.number().min(0.1).max(7 * 24 * 60).optional().describe("Time range ending now, default 10 (ignored with since)"),
        since: z.string().optional().describe("ISO time, start of the range"),
        until: z.string().optional().describe("ISO time, end of the range (default now)"),
        max_points: z.number().int().min(2).max(2000).optional().describe("Default 100"),
      }),
      annotations: { readOnlyHint: true },
    },
    async ({ device_id, channels, minutes, since, until, max_points }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      const toMs = until ? Date.parse(until) : Date.now();
      const fromMs = since ? Date.parse(since) : toMs - (minutes ?? 10) * 60_000;
      if (!Number.isFinite(fromMs) || !Number.isFinite(toMs) || fromMs >= toMs) return text("invalid time range: use ISO times with since < until", true);
      const s = await hub(env, device_id).status(device_id);
      const t = await hub(env, device_id).telemetry({ fromMs, toMs, maxPoints: max_points ?? 100, channels });
      const may = <T>(o: Record<string, T>) => Object.fromEntries(Object.entries(o).filter(([n]) => agentMayRead(s.manifest, s.category_access, n)));
      const asked = channels ?? (s.manifest?.telemetry ?? []).map((c) => c.name);
      const withheld = asked.filter((n) => !agentMayRead(s.manifest, s.category_access, n));
      if (withheld.length && withheld.length === asked.length) return text("the owner does not let AI agents read these values (the device's page in the benchlink dashboard: Manage, AI agents). Ask the user.", true);
      return json({ ...t, channels: may(t.channels), latest: t.latest ? { ...t.latest, values: may(t.latest.values) } : null, ...(withheld.length ? { withheld_by_owner: withheld } : {}) });
    },
  );

  server.registerTool(
    "get_events",
    {
      description:
        "Events a device reported (newest first), e.g. a setpoint refused by a hard limit, a protection trip or a finished sequence. Levels: info, warning, alarm.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        level: z.enum(["info", "warning", "alarm"]).optional().describe("Minimum level (default: all)"),
        limit: z.number().int().min(1).max(100).optional().describe("Default 20"),
      }),
      annotations: { readOnlyHint: true },
    },
    async ({ device_id, level, limit }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      const s = await hub(env, device_id).status(device_id);
      if (!agentMayReadSomeEvents(s.manifest, s.category_access)) return text("the owner does not let AI agents use this device (access: dashboard). Ask the user to look in the benchlink dashboard.", true);
      const ev = (await hub(env, device_id).events(100, level)).filter((e) => agentMayReadEvent(s.manifest, s.category_access, e.name)).slice(0, limit ?? 20);
      return json(ev.map((e) => ({ ...e, level: e.level ?? "info" })));
    },
  );

  return server;
}
