// Test-only instrumentation in two isolated browser contexts on one machine.
(() => {
  const now = () => performance.timeOrigin + performance.now();
  const connections = [];
  const observed = window.perfProbe = {
    produced: [], received: [], decodedMarkers: [], errors: 0, stats, generate,
    senderBudget: () => connections.flatMap(pc => pc.getSenders())
      .find(s => s.track?.kind === "video")?.getParameters().encodings?.[0]?.maxBitrate ?? null,
  };
  window.RTCPeerConnection = class extends window.RTCPeerConnection {
    constructor(...args) {
      super(...args);
      connections.push(this);
      if (window.MediaStreamTrackProcessor) this.addEventListener("track", async ({track}) => {
        if (track.kind !== "video") return;
        // An independent tap before compositor presentation. It never replaces the viewer.
        const reader = new MediaStreamTrackProcessor({track, maxBufferSize: 2}).readable.getReader();
        try {
          while (true) {
            const {done, value} = await reader.read();
            if (done) break;
            try {
              const at = now();
              const id = marker(value, value.displayWidth, value.displayHeight);
              if (id != null) observed.decodedMarkers.push([id, at]);
            } finally { value.close(); }
          }
        } catch { observed.tapFailed = true; }
        finally { reader.releaseLock(); }
      });
    }
  };

  async function stats() {
    for (const pc of connections) {
      if (pc.connectionState !== "connected") continue;
      const reports = await pc.getStats();
      for (const s of reports.values()) {
        if (s.type === "inbound-rtp" && s.kind === "video") {
          return {
            id: s.id, at: now(), timestamp: s.timestamp, frames: s.framesDecoded,
            dropped: s.framesDropped, bytes: s.bytesReceived, packets: s.packetsReceived,
            lost: s.packetsLost, width: s.frameWidth, height: s.frameHeight,
            codec: reports.get(s.codecId)?.mimeType
          };
        }
      }
    }
    throw Error("No connected inbound video stream");
  }

  // 16-bit sequence and its inverse, repeated vertically to survive lossy coding.
  function generate([width, height, fps, paced]) {
    const source = document.createElement("canvas");
    source.width = width;
    source.height = height;
    const ctx = source.getContext("2d", {alpha: false});
    const step = width / 32;
    function draw() {
      const id = observed.produced.length + 1;
      if (id > 65535) throw Error("Sequence exhausted");
      ctx.fillStyle = "#132444";
      ctx.fillRect(0, 0, width, height);
      // Deterministic scrolling content to exercise motion estimation.
      for (let row = 0; row <= height / 50; row++) {
        const y = row * 50 - ((id * 5) % 50);
        const index = row + Math.floor(id / 10);
        ctx.fillStyle = ["#4375cc", "#03baa0", "#b9daef"][index % 3];
        ctx.fillRect(0, y, width * (0.25 + 0.07 * (index % 10)), 38);
      }
      for (let i = 0; i < 32; i++) {
        const bit = ((id >> (i % 16)) & 1) ^ Number(i >= 16);
        ctx.fillStyle = bit ? "white" : "black";
        ctx.fillRect(i * step, 0, step, height / 8);
      }
      observed.produced.push(now());
    }
    navigator.mediaDevices.getDisplayMedia = async () => {
      draw();
      if (paced) {
        observed.raw = source.captureStream(0);
        const [track] = observed.raw.getVideoTracks();
        const tick = () => {
          if (track.readyState === "ended") return;
          draw();
          track.requestFrame();
          requestAnimationFrame(tick);
        };
        requestAnimationFrame(tick);
      } else {
        observed.timer = setInterval(draw, 1000 / fps);
        observed.raw = source.captureStream(fps);
      }
      return observed.raw;
    };
    document.addEventListener("click", event => {
      const label = event.target.closest("button")?.textContent.trim();
      if (label === "Начать показ") observed.start = now();
      if (label === "Завершить сеанс") observed.stop = now();
    }, true);
  }

  const strip = document.createElement("canvas");
  strip.width = 32;
  strip.height = 1;
  const ctx = strip.getContext("2d", {willReadFrequently: true});
  ctx.imageSmoothingEnabled = false;
  let video;
  function sample(_t, metadata) {
    const sampledAt = now();
    if (!video.isConnected) return;
    video.requestVideoFrameCallback(sample);
    const w = video.videoWidth, h = video.videoHeight;
    if (!w || !h) return;
    const id = marker(video,w,h);
    if (id == null) { observed.errors++; return; }
    observed.received.push([id, sampledAt, metadata.presentedFrames, w, h]);
  }
  function marker(frame,w,h) {
    ctx.drawImage(frame, 0, Math.floor(h / 16), w, 1, 0, 0, 32, 1);
    const pixels = ctx.getImageData(0, 0, 32, 1).data;
    let id = 0;
    for (let i = 0; i < 16; i++) {
      const delta = pixels[4*i] - pixels[4*(i+16)];
      if (Math.abs(delta) < 100) {
        return null;
      }
      if (delta > 0) id |= 1 << i;
    }
    return id;
  }

  new MutationObserver(() => {
    if (!video) {
      video = document.querySelector("video");
      if (video) video.requestVideoFrameCallback(sample);
    } else if (!video.isConnected && !observed.removed) {
      observed.removed = now();
    }
  }).observe(document, {subtree:true, childList:true});
})();
