// The native WebRTC congestion controller still owns the actual send rate.
// This slower loop caps it using the selected ICE pair and encoder feedback.
export type VideoSample = {
  route: string;
  packets: number;
  available?: number;
  sent?: number;
  rtt?: number;
  queue?: number;
  encode?: number;
  cpu: boolean;
  encodedFps?: number;
};

export class VideoBudget {
  private rate: number;
  private ceiling: number;
  private route?: string;
  private previous?: VideoSample;
  private rising = 0;
  private clean = 0;
  constructor(pixels: number) {
    this.ceiling = Math.round(Math.max(550_000, Math.min(6_000_000, pixels * 2.5)));
    this.rate = Math.round(Math.max(550_000, Math.min(3_500_000, pixels * 1.25)));
  }

  get bitrate() { return this.rate; }
  resetEvidence() {
    this.previous = undefined;
    this.clean = this.rising = 0;
  }

  sample(s: VideoSample) {
    if (s.route !== this.route) {
      this.route = s.route;
      this.resetEvidence();
    }
    // Static screens and missing statistics must not trigger recovery probes.
    if (s.packets < 20) {
      this.resetEvidence();
      return this.rate;
    }
    const p = this.previous;
    this.previous = s;
    this.rising = p?.rtt != null && s.rtt != null && p?.queue != null && s.queue != null &&
      s.rtt - p.rtt >= 0.015 && s.queue - p.queue >= 0.005 ? this.rising + 1 : 0;
    // Leave room for RTP overhead, audio and interactive messages.
    const estimate = s.available != null && Number.isFinite(s.available) && s.available > 0
      ? Math.max(300_000, Math.round(s.available * .8)) : undefined;
    // A long but stable route is not evidence of congestion.
    // MotionScale handles encoder pressure. Repeated CPU-only cuts destroy text quality.
    const pressure = (s.queue ?? 0) >= .05 || this.rising >= 2;
    if (pressure || (estimate != null && estimate < this.rate * .85)) {
      this.rate = Math.max(300_000, Math.round(Math.min(this.rate * .78, estimate ?? Infinity)));
      this.clean = this.rising = 0;
    } else {
      const stable = !s.cpu && s.rtt != null && s.rtt > 0 && s.rtt < .12 &&
        s.queue != null && s.queue < .025 && (s.encode == null || s.encode < .014) &&
        estimate != null && estimate >= this.rate * 1.2 &&
        s.sent != null && s.sent >= this.rate * .75;
      this.clean = stable ? this.clean + 1 : 0;
      if (this.clean >= 8) {
        this.rate = Math.round(Math.min(this.ceiling, estimate!, this.rate * 1.12));
        this.clean = 0;
      }
    }
    return this.rate;
  }
}

type Counter = { id: string; time: number; packets: number; frames: number; bytes?: number;
  sendDelay?: number; encodeTime?: number; route: string };

export class VideoSampler {
  private before?: Counter;
  reset() { this.before = undefined; }
  read(report: RTCStatsReport): VideoSample | undefined {
    const rows = new Map<string, Record<string, unknown>>();
    report.forEach(r => rows.set(r.id, r as unknown as Record<string, unknown>));
    const stream = [...rows.values()].find(r => r.type === "outbound-rtp" && (r.kind ?? r.mediaType) === "video");
    const number = (r: Record<string, unknown> | undefined, key: string) => {
      const v = r?.[key];
      return typeof v === "number" && Number.isFinite(v) && v >= 0 ? v : undefined;
    };
    const byId = (id: unknown) => typeof id === "string" ? rows.get(id) : undefined;
    const pair = byId(byId(stream?.transportId)?.selectedCandidatePairId);
    const packets = number(stream, "packetsSent"), time = number(stream, "timestamp");
    if (!stream || packets == null || time == null || !pair || typeof pair.id !== "string") {
      this.before = undefined;
      return;
    }
    const now: Counter = {id: String(stream.id), time, packets, frames: number(stream,"framesEncoded") ?? 0,
      bytes: number(stream,"bytesSent"), sendDelay: number(stream,"totalPacketSendDelay"), encodeTime: number(stream,"totalEncodeTime"), route: pair.id};
    const old = this.before;
    this.before = now;
    if (!old || old.id !== now.id || old.route !== now.route || time <= old.time ||
        time - old.time > 5000 || packets < old.packets || now.frames < old.frames) return;
    const average = (a: number | undefined, b: number | undefined, n: number) =>
      a != null && b != null && a >= b && n >= 10 ? (a - b) / n : undefined;
    return {route: now.route, packets: packets - old.packets, rtt: number(pair,"currentRoundTripTime"),
      available: number(pair,"availableOutgoingBitrate"),
      sent: now.bytes != null && old.bytes != null && now.bytes >= old.bytes ?
        (now.bytes - old.bytes) * 8000 / (time - old.time) : undefined, cpu: stream.qualityLimitationReason === "cpu",
      encodedFps: (now.frames - old.frames) * 1000 / (time - old.time),
      encode: average(now.encodeTime, old.encodeTime, now.frames - old.frames),
      queue: average(now.sendDelay, old.sendDelay, packets - old.packets)};
  }
}

// Allow sustained high-resolution motion to trade pixels for frame time.
// Keep the original track, masks and local preview untouched.
export class MotionScale {
  private pressure = 0;
  private stable = 0;
  private scale = 1;
  private route?: string;
  reset() { this.pressure = this.stable = 0; }

  sample(sample: VideoSample | undefined, motion: boolean, pixels: number) {
    if (!motion || pixels <= 1280 * 720) {
      this.reset();
      return this.scale = 1;
    }
    if (sample?.route !== this.route) {
      this.route = sample?.route;
      this.reset();
    }
    if (!sample || sample.packets < 20 || (sample.encodedFps ?? 0) < 10) {
      this.reset();
      return this.scale;
    }
    const hot = sample.cpu || (sample.encode ?? 0) > .0167;
    this.pressure = hot ? this.pressure + 1 : 0;
    this.stable = !hot && (sample.encode ?? Infinity) < .011 ? this.stable + 1 : 0;
    if (this.pressure >= 3) {
      this.scale = Math.min(1.5, Math.sqrt(pixels / (1280 * 720)));
      this.reset();
    } else if (this.stable >= 12) {
      this.scale = 1;
      this.reset();
    }
    return this.scale;
  }
}

// Serial stats queries and parameter writes. Cancel before the owning call closes.
export function tuneVideo(pc: RTCPeerConnection, active: () => boolean) {
  let stopped = false, timer: ReturnType<typeof setTimeout>;
  const sampler = new VideoSampler();
  const scaling = new MotionScale();
  let lastScale = 1, pixels = 0;
  let budget: VideoBudget | undefined, applied = 0, lastPreference = "";
  async function tick() {
    try {
      if (stopped || !active()) return;
      if (pc.connectionState !== "connected") {
        sampler.reset(); scaling.reset();
        budget?.resetEvidence();
        return;
      }
      const sender = pc.getSenders().find(s => s.track?.kind === "video");
      if (!sender?.track || !sender.track.enabled) {
        sampler.reset(); scaling.reset();
        budget?.resetEvidence();
        return;
      }
      const {width = 1280, height = 720} = sender.track.getSettings();
      if (!budget || pixels !== width * height) {
        pixels = width * height;
        budget = new VideoBudget(pixels);
        applied = 0;
        sampler.reset();
        scaling.reset();
      }
      const sample = sampler.read(await sender.getStats());
      if (stopped || !active() || !sender.track?.enabled) return;
      if (!sample) budget.resetEvidence();
      const rate = sample ? budget.sample(sample) : budget.bitrate;
      const preference = sender.track.contentHint === "motion" ? "maintain-framerate" : "maintain-resolution";
      const scale = scaling.sample(sample, preference === "maintain-framerate", width * height);
      if (scale === lastScale && applied && Math.abs(rate - applied) / applied < .08 && preference === lastPreference) return;
      const params = sender.getParameters();
      if (params.encodings.length !== 1) return;
      params.degradationPreference = preference;
      params.encodings[0].maxBitrate = rate;
      if (scale !== lastScale) params.encodings[0].scaleResolutionDownBy = scale;
      try {
        await sender.setParameters(params);
        lastScale = scale;
      } catch (error) {
        // An implementation may support bitrate caps but reject spatial scaling.
        if (scale === lastScale || stopped || !active() || !sender.track?.enabled) throw error;
        const fallback = sender.getParameters();
        if (fallback.encodings.length !== 1) return;
        fallback.encodings[0].maxBitrate = rate;
        await sender.setParameters(fallback);
      }
      applied = rate;
      lastPreference = preference;
    } catch {
      sampler.reset(); scaling.reset();
      budget?.resetEvidence();
      // Leave existing WebRTC parameters in place if tuning is unavailable.
    }
    finally { if (!stopped && active()) timer = setTimeout(tick, 1000); }
  }
  timer = setTimeout(tick, 0);
  return () => { stopped = true; clearTimeout(timer); };
}
