// RTCStats timestamps are milliseconds, jitter and cumulative buffer delay seconds.
type Sample = {
  id:string; time:number; packets:number; lost:number; emitted:number;
  delay:number; jitter:number; freezes?:number;
};

export class Playout {
  private prior?: Sample;
  private stress = 0;
  private clean = 0;
  target = 0;

  reset() {
    this.prior = undefined;
    this.stress = this.clean = this.target = 0;
  }

  read(now: Sample): {loss?:number; delay?:number} {
    const old = this.prior;
    if (!old || now.id !== old.id || now.time <= old.time || now.time - old.time > 4000 ||
        now.packets < old.packets || now.emitted < old.emitted || now.delay < old.delay) {
      this.reset();
      this.prior = now;
      return {};
    }
    this.prior = now;
    const packets = now.packets - old.packets;
    // Late packet recovery may reduce cumulative packetsLost.
    const lost = Math.max(0, now.lost - old.lost);
    const emitted = now.emitted - old.emitted;
    const delay = emitted > 0 ? 1000 * (now.delay - old.delay) / emitted : undefined;
    const loss = Number.isFinite(packets + lost) && packets + lost > 0 ? lost / (packets + lost) : undefined;
    if (loss == null || packets < 20 || !Number.isFinite(now.jitter) || now.jitter < 0) {
      this.stress = this.clean = 0;
      return {loss,delay};
    }
    const froze = now.freezes != null && old.freezes != null && now.freezes > old.freezes;
    const jitter = now.jitter * 1000;
    const stressed = jitter >= 25 || (jitter >= 10 && (loss >= .015 || froze));
    this.stress = stressed ? this.stress + 1 : 0;
    this.clean = jitter < 8 && loss < .005 && !froze ? this.clean + 1 : 0;
    if (this.stress >= 2) {
      this.target = Math.min(60, Math.max(this.target, Math.ceil(jitter / 10) * 10));
      this.stress = 0;
    } else if (this.clean >= 5) {
      this.target = Math.max(0, this.target - 10);
      this.clean = 0;
    }
    return {loss,delay};
  }
}

export function setPlayout(receiver: RTCRtpReceiver | undefined, ms: number) {
  if (!receiver || receiver.track.kind !== "video" || !("jitterBufferTarget" in receiver)) return false;
  try {
    if (receiver.jitterBufferTarget !== ms) receiver.jitterBufferTarget = ms;
    return true;
  } catch { return false; }
}
