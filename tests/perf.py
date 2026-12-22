"""Run a local video benchmark. See docs/performance.md for setup and limits."""
import argparse
from collections import Counter
import json
import math
import os
import socket
import subprocess
import sys
import time
from contextlib import contextmanager, ExitStack
from pathlib import Path

from playwright.sync_api import sync_playwright


ROOT = Path(__file__).resolve().parents[1]
PROBE = ROOT / "tests" / "perf_probe.js"


@contextmanager
def service(command, port, **env):
    process = subprocess.Popen(command, cwd=ROOT, env={**os.environ, **env},
                               stdout=sys.stderr)
    try:
        for _ in range(120):
            if process.poll() is not None:
                raise RuntimeError(f"Local server exited: {command}")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=.2):
                    break
            except OSError:
                time.sleep(.1)
        else:
            raise TimeoutError(f"Server unavailable on port {port}")
        yield
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def click(page, label):
    page.get_by_role("button", name=label, exact=True).click()


def percentiles(values):
    ordered = sorted(values)
    return {f"p{p}": round(ordered[math.ceil(p * len(values) / 100) - 1], 2)
            for p in (50, 95, 99, 100)}


def measure(browser, size, seconds, fps, paced):
    with ExitStack() as stack:
        host, viewer = [browser.new_page(viewport={"width": 1280, "height": 900})
                        for _ in range(2)]
        errors = []
        for page in [host, viewer]:
            stack.callback(page.context.close)
            page.set_default_timeout(20000)
            page.on("pageerror", lambda exc: errors.append(str(exc)))
            page.add_init_script(path=PROBE)
            page.goto("http://127.0.0.1:5173/")
            page.get_by_text("Ваш ID · В сети").wait_for()
        host.evaluate("size => perfProbe.generate(size)", [*size, fps, paced])
        viewer.get_by_label("ID устройства", exact=True).fill(host.locator(".number").inner_text())
        click(viewer, "Подключиться")
        click(host, "Разрешить")
        click(host, "Показать экран")
        click(host, "Начать показ")
        viewer.wait_for_function("perfProbe.received.length > 0")
        viewer.wait_for_timeout(2000)
        first = viewer.evaluate("perfProbe.stats()")
        viewer.wait_for_timeout(seconds * 1000)
        last = viewer.evaluate("perfProbe.stats()")
        sender_budget = host.evaluate("perfProbe.senderBudget()")
        # Drain the tail for sources drawn just before the end of the sample window.
        viewer.wait_for_timeout(1000)
        click(host, "Завершить сеанс")
        viewer.wait_for_function("!!perfProbe.removed")
        viewer.get_by_text("Ваш ID · В сети").wait_for()
        source = host.evaluate("""() => {
            const {timer, produced, raw, start, stop} = perfProbe;
            clearInterval(timer);
            return {produced, start, stop, ended:raw.getTracks().every(t=>t.readyState==="ended")};
        }""")
        sink = viewer.evaluate("""() => {
            const {received, removed, errors} = perfProbe;
            return {received, removed, errors, decodedMarkers: perfProbe.decodedMarkers, tapFailed: perfProbe.tapFailed};
        }""")
        if errors or not source["ended"] or first["id"] != last["id"]:
            raise RuntimeError(f"Page error, active source or stream replacement: {errors}")
        frames = sink["received"]
        start, end = first["at"], last["at"]
        sent = {i: at for i, at in enumerate(source["produced"], 1) if start <= at < end}
        observed = {}
        for seq, at, *_ in frames:
            if seq in sent:
                observed.setdefault(seq, at)
        delays = [at - sent[seq] for seq, at in observed.items()]
        window = [(at, count) for _, at, count, *_ in frames if start <= at < end]
        sizes = Counter(f'{w}x{h}' for _, at, _, w, h in frames if start <= at < end)
        if len(delays) < 20 or min(delays) < 0 or len(window) < 2:
            raise RuntimeError("Too few valid measurements or inconsistent clocks")
        elapsed = (end - start) / 1000
        stats_sec = (last["timestamp"] - first["timestamp"]) / 1000
        if stats_sec <= 0 or last["frames"] <= first["frames"]:
            raise RuntimeError("No new decoded video frames")
        tap = {seq for seq, _ in sink["decodedMarkers"] if seq in sent}
        return {
            "unique_before_compositor_fps": round(len(tap) / elapsed, 2) if tap and not sink.get("tapFailed") else None,
            "clock": "vsync" if paced else "timer",
            "unique_per_second": [sum(start+1000*i <= t < start+1000*(i+1) for t in observed.values())
                                  for i in range(math.floor(elapsed))],
            "requested_fps": fps, "sender_ceiling_bps": sender_budget, "source_fps": round(len(sent) / elapsed, 2),
            "source": size, "callbacks_by_size": dict(sizes),
            "codec": last.get("codec"), "seconds": round(elapsed, 2),
            "first_video_ms": round(frames[0][1] - source["start"], 2),
            "source_frames": len(sent), "unique_markers": len(delays),
            "unreadable_callbacks_total": sink["errors"],
            "frame_age_ms": percentiles(delays),
            "unique_fps": round(len(delays) / elapsed, 2),
            "decoded_fps": round((last["frames"] - first["frames"]) / stats_sec, 2),
            "presented_fps": round((window[-1][1] - window[0][1]) * 1000 /
                                  (window[-1][0] - window[0][0]), 2),
            "max_observed_gap_ms": round(max(b[0]-a[0] for a, b in zip(window, window[1:])), 2),
            "video_kbps": round((last["bytes"] - first["bytes"]) * 8 / stats_sec / 1000, 2),
            "packets_received": last["packets"] - first["packets"],
            "packets_lost_delta": last["lost"] - first["lost"],
            "dropped_frames_delta": last["dropped"] - first["dropped"],
            "disconnect_ui_ms": round(sink["removed"] - source["stop"], 2),
            "source_ended": source["ended"],
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, default=15, choices=range(3, 601), metavar="3..600")
    parser.add_argument("--vsync", action="store_true", help="Produce one frame per browser refresh")
    parser.add_argument("--fps", type=int, choices=(30,60),default=30)
    parser.add_argument("--runs", type=int, default=1, choices=range(1, 21), metavar="1..20")
    parser.add_argument("--heights", type=int, nargs="+", choices=(360, 720, 1080), default=[720, 1080])
    args = parser.parse_args()
    with ExitStack() as stack:
        stack.enter_context(service(["node", "tests/loopback.cjs"], 9000))
        vite = """
            import {createServer} from "vite";
            const app = await createServer({server: {
                host: "127.0.0.1", port: 5173, strictPort: true, hmr: false, watch: null
            }});
            await app.listen();
        """
        stack.enter_context(service(["node", "--input-type=module", "-e", vite],
                                    5173, VITE_LOCAL_PEER="1", VITE_SELF_HOSTED="0"))
        pw = stack.enter_context(sync_playwright())
        browser = pw.chromium.launch(
            args=["--allow-loopback-in-peer-connection", "--disable-features=WebRtcHideLocalIpsWithMdns"],
            executable_path=os.getenv("CHROMIUM") or None)
        stack.callback(browser.close)
        for run in range(1, args.runs + 1):
            for height in args.heights:
                result = measure(browser, [height * 16 // 9, height], args.seconds, args.fps, args.vsync)
                print(json.dumps({"chromium": browser.version, "run": run, **result}), flush=True)


if __name__ == "__main__":
    main()
