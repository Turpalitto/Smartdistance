// Some browsers only expose these APIs in dedicated workers. Keep canvas capture
// as the baseline and never substitute the original display track on errors.
type FrameAPI = {
  MediaStreamTrackProcessor?: new (init: {track: MediaStreamTrack; maxBufferSize: number}) =>
    { readable: ReadableStream<VideoFrame> };
  MediaStreamTrackGenerator?: new (init: {kind: "video"}) =>
    MediaStreamTrack & { writable: WritableStream<VideoFrame> };
};

export function realtimeVideo(source: MediaStreamTrack,
  render: (frame: VideoFrame) => VideoFrame | null, fail: () => void) {
  const {MediaStreamTrackProcessor: Processor, MediaStreamTrackGenerator: Generator} =
    globalThis as unknown as FrameAPI;
  if (!Processor || !Generator || !globalThis.VideoFrame) return;
  const output = new Generator({kind: "video"});
  const writer = output.writable.getWriter();
  try {
    const reader = new Processor({track:source, maxBufferSize:1}).readable.getReader();
    let closed = false;
    let lastTimestamp = 0;
    function blank() {
      if (closed) return;
      const black = document.createElement("canvas");
      black.width = 320; black.height = 180;
      const ctx = black.getContext("2d", {alpha:false})!;
      ctx.fillStyle = "#000";
      ctx.fillRect(0,0,320,180);
      const frame = new VideoFrame(black, {timestamp: ++lastTimestamp});
      void writer.write(frame).catch(() => { if (!closed) fail(); }).finally(() => frame.close());
    }
    function close() {
      if (closed) return;
      closed = true;
      output.stop();
      void reader.cancel().catch(() => {});
      void writer.abort().catch(() => {});
    }
    void (async () => {
      while (!closed) {
        const {done, value} = await reader.read();
        if (done) break;
        try {
          if (closed) break;
          lastTimestamp = value.timestamp;
          const frame = render(value);
          if (!frame) continue;
          try { await writer.write(frame); }
          finally { frame.close(); }
        } finally { value.close(); }
      }
      if (!closed) fail();
    })().catch(() => { if (!closed) fail(); }).finally(close);
    return {stream:new MediaStream([output]), close, blank};
  } catch {
    output.stop();
    return;
  }
}
