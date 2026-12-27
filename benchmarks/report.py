"""Export one JSON result per topology and load level, including partial results."""
import argparse
import csv
import json
from pathlib import Path
import re

parser = argparse.ArgumentParser()
parser.add_argument("--out", type=Path, required=True)
parser.add_argument("results", type=Path, nargs="+")
args = parser.parse_args()
runs = {}
for path in args.results:
    run = json.loads(path.read_text())
    key = (run["target"], run["nodes"])
    if key in runs:
        parser.error(f"choose one result per load and node count {key}")
    # The log records a snapshot when publish() returns. The JSON includes later arrivals.
    log = path.with_name(path.stem + "-client.log")
    snapshots = {}
    if log.exists():
        for line in log.read_text().splitlines():
            match = re.fullmatch(r"(?:warmup|serial|burst) (\d+): HTTP .+ ms, received (\d+), ACK (\d+), elapsed (.+)", line)
            if match:
                seq, received, acks, elapsed = match.groups()
                snapshots[int(seq)] = [int(received), int(acks), elapsed]
    runs[key] = (run, snapshots)

args.out.mkdir(parents=True, exist_ok=True)
counters = ("expected", "received", "missing", "duplicates", "confirmed", "http_failures",
            "id_mismatch", "rejected_acks", "duplicate_acks")
latencies = ("delivery_p50_ms", "delivery_p95_ms", "delivery_p99_ms", "delivery_max_ms")


def delivery(row):
    values = row.get("delivery_ms") or {}
    return [values.get(q) for q in ("p50", "p95", "p99", "p100")]


with (args.out / "summary.csv").open("x", newline="") as summary, \
     (args.out / "waves.csv").open("x", newline="") as detail:
    totals = csv.writer(summary, lineterminator="\n")
    waves = csv.writer(detail, lineterminator="\n")
    totals.writerow(["nodes", "connections", "phase", "ready", "dial_errors", "ramp_s", "hold_s",
                     "live_at_end", "unanswered_pings", "client_problems", *counters, *latencies,
                     "ack_p99_ms", "node1_p95_ms", "node2_p95_ms", "node1_peak_rss_mib",
                     "node2_peak_rss_mib", "redis_peak_rss_mib", "client_peak_rss_mib"])
    waves.writerow(["nodes", "connections", "phase", "seq", "accepted", "http_ms",
                    "received", "duplicates", "acks", *latencies, "received_at_wait_end",
                    "acks_at_wait_end", "wait_elapsed"])
    for (count, nodes), (run, snapshots) in sorted(runs.items()):
        peaks = [run["peak_rss_mib"].get(k) for k in ("node1", "node2", "redis", "client")]
        phases = ("warmup", "serial", "burst") if "serial" in run else ("ramp",)
        for phase in phases:
            row = run.get(phase, {})
            by_node = row.get("by_node_ms", [None, None])
            totals.writerow([
                nodes, count, phase, run["ready"], run["dial_errors"], round(run["ramp_ms"] / 1000, 3),
                round(run["held_ms"] / 1000, 3) if "held_ms" in run else None,
                run["end_live"], run.get("unanswered_pings"), sum(run["problems"].values()),
                *[row.get(k) for k in counters], *delivery(row), (row.get("ack_ms") or {}).get("p99"),
                *[(s or {}).get("p95") for s in by_node], *peaks,
            ])
            for wave in row.get("waves", []):
                waves.writerow([nodes, count, phase, wave["seq"], wave["accepted"], wave["http_ms"],
                                wave["received"], wave["duplicates"], wave["acks"], *delivery(wave),
                                *snapshots.get(wave["seq"], (None, None, None))])
