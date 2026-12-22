// Adapt only the sender ceiling. Microphone state is always controlled by the user.
export class AudioBudget {
  rate = 40000;
  private bad = 0;
  private good = 0;
  sample(loss?: number, rtt?: number) {
    const valid = loss != null && loss >= 0 && loss <= 1;
    const slow = rtt != null && Number.isFinite(rtt) && rtt >= .35;
    this.bad = (valid && loss >= .05) || slow ? this.bad + 1 : 0;
    this.good = valid && loss < .015 && rtt != null && rtt >= 0 && rtt < .18 ? this.good + 1 : 0;
    if (this.bad >= 2) { this.rate = Math.max(16000,this.rate - 12000); this.bad = 0; }
    if (this.good >= 6) { this.rate = Math.min(40000,this.rate + 6000); this.good = 0; }
    return this.rate;
  }
}

export function tuneAudio(pc: RTCPeerConnection) {
  let stopped = false, applied = 0;
  const budget = new AudioBudget();
  let timer: ReturnType<typeof setTimeout>;
  async function sample() {
    try {
      const sender = pc.getSenders().find(s => s.track?.kind === "audio");
      if (!sender?.track?.enabled || pc.connectionState !== "connected") {
        budget.sample();
        return;
      }
      const report = await sender.getStats();
      if (stopped || !sender.track?.enabled) return;
      let loss: number | undefined, rtt: number | undefined;
      report.forEach(row => {
        if (row.type === "remote-inbound-rtp" && (row.kind ?? row.mediaType) === "audio") {
          loss = row.fractionLost;
          rtt = row.roundTripTime;
        }
      });
      const rate = budget.sample(loss, rtt);
      if (rate === applied) return;
      const params = sender.getParameters();
      if (params.encodings.length !== 1) return;
      params.encodings[0].maxBitrate = rate;
      await sender.setParameters(params);
      applied = rate;
    } catch { budget.sample(); }
    finally { if (!stopped) timer = setTimeout(sample, 2000); }
  }
  timer = setTimeout(sample, 0);
  return () => { stopped = true; clearTimeout(timer); };
}
