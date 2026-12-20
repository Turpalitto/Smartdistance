"""Measure Smartdistance SurfaceView presentation cadence on an authorized ADB receiver."""
import argparse
import json
import math
import shlex
import subprocess
import time

NS = 1_000_000_000


def timestamps(dump):
    # FrameTracker columns are desired, actual, ready. Pending fences use INT64_MAX.
    result = set()
    for line in dump.splitlines():
        fields = line.split()
        if len(fields) == 3 and all(item.isdecimal() for item in fields):
            actual = int(fields[1])
            if 0 < actual < 2**63 - 1:
                result.add(actual)
    return result


def summarize(events, start, seconds):
    end = start + seconds * NS
    frames = sorted({t for t in events if start < t <= end})
    counts = [0] * seconds
    for t in frames:
        counts[(t - start - 1) // NS] += 1
    # Include a final stall, even if the stream stopped completely.
    edges = [start, *frames, end]
    gaps = sorted(b-a for a, b in zip(edges, edges[1:]) if b > a)
    return dict(seconds=seconds, fps=round(len(frames) / seconds, 3),
                frames_per_second=counts, min_fps=min(counts),
                p95_gap_ms=round(gaps[math.ceil(.95 * len(gaps))-1] / 1e6, 3),
                max_gap_ms=round(gaps[-1] / 1e6, 3))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device if several devices are connected")
    parser.add_argument("--seconds", type=int, default=60, choices=range(5, 3601), metavar="5..3600")
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])

    def sf(*params):
        command = shlex.join(["dumpsys", "SurfaceFlinger", *params])
        return subprocess.check_output([*adb, "shell", command], timeout=5, text=True)

    layers = [s for s in sf("--list").splitlines() if "SurfaceView" in s and
              "com.remotedroid" in s and "BLAST" in s]
    if not layers:
        layers = [s for s in sf("--list").splitlines() if "SurfaceView" in s and "com.remotedroid" in s]
    if len(layers) != 1:
        raise SystemExit("Expected one Smartdistance video surface. Open an active receiver.")
    layer = layers[0]
    prior = timestamps(sf("--latency", layer))
    if not prior:
        raise SystemExit("No presentation timestamps. Check device support and playback.")
    time.sleep(.5)
    sample = timestamps(sf("--latency", layer))
    if not sample or max(sample) <= max(prior):
        raise SystemExit("Start continuous motion before measuring.")
    start = max(sample)
    events = set()
    deadline = time.monotonic() + args.seconds + .5
    while time.monotonic() < deadline:
        time.sleep(.4)
        current = timestamps(sf("--latency", layer))
        if not current or not current.intersection(sample):
            raise SystemExit("Lost surface or timing history. Discarding incomplete run.")
        events.update(current)
        sample = current
    print(json.dumps(summarize(events, start, args.seconds)))


if __name__ == "__main__":
    main()
