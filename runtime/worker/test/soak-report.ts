// Summarize one sample stream. Keep only the current hour in memory.
import assert from "node:assert/strict"
import { createInterface } from "node:readline"

interface Sample {
  phase: "cold" | "reply" | "idle" | "cancelled" | "complete"
  at: string
  messages: number
  cycles: number
  totalKiB: number
  rust: { pssKiB: number, fds: number }
  node: { pssKiB: number, fds: number } | null
  relay?: { pssKiB: number, fds: number }
  openSessions: number
}

const active: Sample[] = []
let last: Sample | undefined
const mib = (kib: number) => Number((kib / 1024).toFixed(2))

function cycle(idle?: Sample) {
  const pss = active.map(s => s.totalKiB).sort((a, b) => a - b)
  const percentile = (p: number) => pss.length ? mib(pss[Math.ceil(p * pss.length) - 1]!) : null
  const peak = (read: (s: Sample) => number) => active.reduce((max, s) => Math.max(max, read(s)), 0)
  console.log(JSON.stringify({
    cycle: idle?.cycles ?? active[0]!.cycles + 1,
    replies: active.length, activeP50MiB: percentile(0.5), activeP95MiB: percentile(0.95),
    activeMaxMiB: percentile(1), maxRustFds: peak(s => s.rust.fds), maxNodeFds: peak(s => s.node?.fds ?? 0),
    maxSessions: peak(s => s.openSessions), idleMiB: idle ? mib(idle.totalKiB) : null,
    idleFds: idle?.rust.fds ?? null,
    ...(idle?.relay || active[0]?.relay ? {
      maxRelayFds: peak(s => s.relay?.fds ?? 0),
      maxRelayMiB: mib(peak(s => s.relay?.pssKiB ?? 0)),
      idleRelayMiB: idle?.relay ? mib(idle.relay.pssKiB) : null,
      idleRelayFds: idle?.relay?.fds ?? null,
      idleDesktopMiB: idle ? mib(idle.rust.pssKiB) : null,
    } : {}),
  }))
  active.length = 0
}

for await (const line of createInterface({ input: process.stdin })) {
  const sample: Sample = JSON.parse(line)
  assert.ok(last ? last.phase !== "complete" && last.phase !== "cancelled" : sample.phase === "cold")
  if (sample.phase === "reply") {
    assert.ok(sample.node && sample.messages === (last?.messages ?? 0) + 1)
    active.push(sample)
  }
  if (sample.phase === "idle") {
    assert.ok(!sample.node && sample.openSessions === 0)
    cycle(sample)
  }
  last = sample
}
assert.ok(last, "No samples")
if (active.length) cycle()
console.log(JSON.stringify({ lastSample: last.at, phase: last.phase, messages: last.messages, idleCycles: last.cycles }))
