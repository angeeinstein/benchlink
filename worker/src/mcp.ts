// MCP server: a fixed set of tools. What a device can do comes from its manifest.

import { McpServer } from "@modelcontextprotocol/server";
import { getMcpAuthContext } from "agents/mcp/server";
import { z } from "zod";
import * as db from "./db";
import { emergencyStop, hub, listDeviceSummaries } from "./devices";
import type { Env, UserProps } from "./env";
import { DEVICE_ID_RE, type DeviceResult, MAX_TIMEOUT_MS, SCPI_ACTION, toMcpContent } from "./protocol";

type ToolResult = { content: ({ type: "text"; text: string } | { type: "image"; data: string; mimeType: string })[]; isError?: boolean };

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

const deviceIdSchema = z.string().regex(DEVICE_ID_RE).describe("Device id, as returned by list_devices");

export function createServer(env: Env): McpServer {
  const server = new McpServer({ name: "benchlink", version: "0.1.0" });
  const caller = () => {
    const props = getMcpAuthContext()?.props as UserProps | undefined;
    return props?.login ?? "unknown";
  };

  async function ensureDevice(id: string): Promise<string | null> {
    return (await db.getDevice(env.DB, id)) ? null : `unknown device '${id}'. Use list_devices.`;
  }

  server.registerTool(
    "list_devices",
    {
      description: "List the lab devices connected to benchlink: id, kind, model, online state, last_seen and read-only flag.",
      inputSchema: z.object({}),
      annotations: { readOnlyHint: true },
    },
    async () => json(await listDeviceSummaries(env)),
  );

  server.registerTool(
    "describe_device",
    {
      description:
        "Describe a device: its description and the actions it supports, with JSON-schema parameters and whether each action changes the instrument (mutating). Call this before using `call`.",
      inputSchema: z.object({ device_id: deviceIdSchema }),
      annotations: { readOnlyHint: true },
    },
    async ({ device_id }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      const row = await db.getDevice(env.DB, device_id);
      const s = await hub(env, device_id).status(device_id);
      if (!s.manifest) return text(`device '${device_id}' has never connected, so its actions are unknown`, true);
      const actions = [...s.manifest.actions];
      if (s.manifest.supports_scpi) actions.push(SCPI_ACTION);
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
        actions,
        notes: [
          "Run actions with call(device_id, action, args). Use the scpi tool for raw SCPI.",
          row?.read_only ? "This device is read-only: mutating actions and non-query SCPI commands are refused." : "",
        ].filter(Boolean),
      });
    },
  );

  server.registerTool(
    "call",
    {
      description:
        "Run one of a device's actions (see describe_device). Returns text, JSON (as text) or images. Requests to one device run one at a time.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        action: z.string().min(1).max(64).describe("Action name from describe_device"),
        args: z.record(z.string(), z.unknown()).optional().describe("Arguments object matching the action's input_schema"),
        timeout_ms: z.number().int().min(100).max(MAX_TIMEOUT_MS).optional().describe("Default 30000"),
      }),
    },
    async ({ device_id, action, args, timeout_ms }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      if (action === "emergency_stop") {
        const r = await emergencyStop(env, device_id, caller(), "call");
        return deviceResult(r[device_id]);
      }
      const r = await hub(env, device_id).call({ deviceId: device_id, action, args: args ?? {}, timeoutMs: timeout_ms, caller: caller(), tool: "call" });
      return deviceResult(r);
    },
  );

  server.registerTool(
    "scpi",
    {
      description:
        "Send a raw SCPI command to a device that supports SCPI. Queries (header ending in '?', e.g. *IDN?) return the answer; other commands return OK. On read-only devices only queries are allowed.",
      inputSchema: z.object({
        device_id: deviceIdSchema,
        command: z.string().min(1).max(4096),
        timeout_ms: z.number().int().min(100).max(MAX_TIMEOUT_MS).optional(),
      }),
    },
    async ({ device_id, command, timeout_ms }) => {
      const err = await ensureDevice(device_id);
      if (err) return text(err, true);
      const args: Record<string, unknown> = { command };
      if (timeout_ms) args.timeout_ms = timeout_ms;
      const r = await hub(env, device_id).call({ deviceId: device_id, action: "scpi", args, timeoutMs: timeout_ms ? timeout_ms + 1000 : undefined, caller: caller(), tool: "scpi" });
      return deviceResult(r);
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
      const results = await emergencyStop(env, device_id, caller(), "emergency_stop");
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

  return server;
}
