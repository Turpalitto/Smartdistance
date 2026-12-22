import { makeZip, predictLength } from "client-zip";

// Read sequentially only after the recipient has accepted the offer.
export function folderArchive(files: File[]) {
  if (!files.length || files.length > 10000) throw Error("Выберите от 1 до 10 000 файлов");
  const names = new Set<string>();
  const entries = files.map(input => {
    const name = input.webkitRelativePath.normalize("NFC");
    if (new TextEncoder().encode(name).length > 4096 || !name.includes("/") ||
        name.split("/").some(part => !part || /[. ]$|[\p{Cc}\p{Cf}<>:"\\|?*]/u.test(part)) ||
        names.has(name.toLowerCase())) throw Error("В папке есть несовместимые пути или повторяющиеся имена");
    names.add(name.toLowerCase());
    return {name, input};
  });
  const size = Number(predictLength(entries));
  const name = entries[0].name.split("/")[0] + ".zip";
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  let remaining = new Uint8Array(0) as Uint8Array;
  let position = 0, closed = false;
  async function read(start: number, end: number) {
    if (closed || start !== position || end > size || end < start) throw Error("Invalid ZIP range");
    reader ??= makeZip(entries).getReader();
    const out = new Uint8Array(end - start);
    while (position < end) {
      if (!remaining.length) {
        const chunk = await reader.read();
        if (closed || chunk.done) throw Error("Short ZIP stream");
        remaining = chunk.value;
      }
      const n = Math.min(end - position, remaining.length);
      out.set(remaining.subarray(0,n), position - start);
      position += n;
      remaining = remaining.subarray(n);
    }
    if (end === size && (remaining.length || !(await reader.read()).done)) throw Error("Invalid ZIP length");
    return out.buffer;
  }
  return {
    name, size,
    arrayBuffer: () => read(0,size),
    slice: (start: number, end: number) => ({arrayBuffer: () => read(start,end)}),
    dispose() { closed = true; void reader?.cancel().catch(() => {}); }
  };
}
