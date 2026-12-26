// Some browsers only expose these APIs in dedicated workers. Keep canvas capture
// as the baseline and never substitute the original display track on errors.
type FrameAPI = {
  MediaStreamTrackProcessor?: new (init: {track: MediaStreamTrack; maxBufferSize: number}) =>
    { readable: ReadableStream<VideoFrame> };
  MediaStreamTrackGenerator?: new (init: {kind: "video"}) =>
    MediaStreamTrack & { writable: WritableStream<VideoFrame> };
};

export function realtimeVideo(source: MediaStreamTrack,
  render: (frame: VideoFrame) => VideoFrame | null, fail: () => void,
  idleInterval: (frame: VideoFrame) => number = () => 0) {
  const {MediaStreamTrackProcessor: Processor, MediaStreamTrackGenerator: Generator} =
    globalThis as unknown as FrameAPI;
  if (!Processor || !Generator || !globalThis.VideoFrame) return;
  const output = new Generator({kind: "video"});
  const writer = output.writable.getWriter();
  try {
    const reader = new Processor({track:source, maxBufferSize:1}).readable.getReader();
    let closed = false;
    let lastTimestamp = 0;
    let pending: VideoFrame | undefined;
    let timer: number | undefined;
    let lastWrite = -Infinity;
    let writing = false;
    function discard() {
      clearTimeout(timer);
      timer = undefined;
      pending?.close();
      pending = undefined;
    }
    function blank() {
      discard();
      lastWrite = -Infinity;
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
      discard();
      output.stop();
      void reader.cancel().catch(() => {});
      void writer.abort().catch(() => {});
    }
    // One frame may be in the writer and one waiting. Never queue raw frames
    // behind a slow encoder. Render at dispatch so the latest masks apply.
    function dispatch() {
      if (closed || writing || !pending) return;
      const delay = idleInterval(pending) - (performance.now() - lastWrite);
      if (delay > 0) {
        if (timer == null) timer = window.setTimeout(() => {
          timer = undefined;
          dispatch();
        }, Math.ceil(delay));
        return;
      }
      clearTimeout(timer);
      timer = undefined;
      const input = pending;
      pending = undefined;
      lastTimestamp = input.timestamp;
      try {
        const frame = render(input);
        if (!frame) return;
        lastWrite = performance.now();
        writing = true;
        void writer.write(frame).catch(() => {
          if (!closed) { close(); fail(); }
        }).finally(() => {
          frame.close();
          writing = false;
          dispatch();
        });
      } catch {
        close();
        fail();
      } finally { input.close(); }
    }
    void (async () => {
      while (!closed) {
        const {done, value} = await reader.read();
        if (done) break;
        if (closed) { value.close(); break; }
        pending?.close();
        pending = value;
        dispatch();
      }
      if (!closed) fail();
    })().catch(() => { if (!closed) fail(); }).finally(close);
    return {stream:new MediaStream([output]), close, blank, discard};
  } catch {
    output.stop();
    return;
  }
}
