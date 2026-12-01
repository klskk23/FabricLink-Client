import { describe, expect, it } from "vitest";
import { mergeLogs } from "./app";
import { applyEvent, mergeSnapshot } from "../pages/Diagnostics";
import { seriesPoints } from "../components/RateChart";
import type { Run } from "../types";

const reply = (seq: number) => ({ run_id: "r1", seq, status: "reply" as const, rtt_ms: seq });
const entry = (seq: number) => ({ seq, time: "2026-11-30T00:00:00Z", line: `line ${seq}` });

describe("mergeLogs", () => {
  it("appends new lines and merges out-of-order ones by sequence", () => {
    expect(mergeLogs([entry(1), entry(2)], [entry(3)]).map((e) => e.seq)).toEqual([1, 2, 3]);
    expect(mergeLogs([entry(1), entry(3)], [entry(2), entry(3)]).map((e) => e.seq)).toEqual([1, 2, 3]);
  });
  it("keeps the newest 5000 lines", () => {
    const many = Array.from({ length: 5001 }, (_, i) => entry(i + 1));
    const merged = mergeLogs([], many);
    expect(merged).toHaveLength(5000);
    expect(merged[0].seq).toBe(2);
  });
});

describe("diagnostic runs", () => {
  const run: Run = {
    run_id: "r1", kind: "ping", target: "www.example.com", address: "203.0.113.10",
    path: { kind: "local", interface: "eth0", forced: false }, status: "running", started_at: 0, replies: [], summary: null,
  };

  it("applies events once each, in order", () => {
    let r = applyEvent(run, { type: "diagnostics_ping", data: reply(2) });
    r = applyEvent(r, { type: "diagnostics_ping", data: reply(1) });
    r = applyEvent(r, { type: "diagnostics_ping", data: reply(2) });
    expect(r.replies?.map((x) => x.seq)).toEqual([1, 2]);
    r = applyEvent(r, { type: "diagnostics_done", data: { run_id: "r1", kind: "ping", status: "completed", summary: null } });
    expect(r.status).toBe("completed");
  });

  it("fills gaps from a snapshot without undoing a finished state", () => {
    const done = applyEvent({ ...run, replies: [reply(1)] }, { type: "diagnostics_done", data: { run_id: "r1", kind: "ping", status: "cancelled", summary: null } });
    const merged = mergeSnapshot(done, { ...run, status: "running", replies: [reply(1), reply(2), reply(3)] });
    expect(merged.replies?.map((x) => x.seq)).toEqual([1, 2, 3]);
    expect(merged.status).toBe("cancelled");
  });
});

describe("rate chart", () => {
  it("puts the newest sample on the right edge and clamps to the scale", () => {
    const pts = seriesPoints([0, 50, 200], 100);
    expect(pts).toHaveLength(3);
    expect(pts[2][0]).toBe(600);
    expect(pts[0][1]).toBe(120);
    expect(pts[2][1]).toBe(4);
  });
});
