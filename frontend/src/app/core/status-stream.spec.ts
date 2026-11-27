import { readEvents } from './status-stream.service';

function streamOf(...chunks: string[]): ReadableStream<Uint8Array> {
  const enc = new TextEncoder();
  return new ReadableStream({
    start(c) {
      chunks.forEach((x) => c.enqueue(enc.encode(x)));
      c.close();
    },
  });
}

describe('SSE frame parser', () => {
  it('parses event/data frames and ignores keep-alive comments', async () => {
    const frames: [string, string][] = [];
    await readEvents(
      streamOf(': keep-alive\n\n', 'event:status\ndata:{"status":"PROCESSING","progress":40}\n\n'),
      (e, d) => frames.push([e, d]),
    );
    expect(frames).toEqual([['status', '{"status":"PROCESSING","progress":40}']]);
  });

  it('reassembles a frame split across network chunks (and CRLF line endings)', async () => {
    const frames: [string, string][] = [];
    await readEvents(
      streamOf('event: status\r\nda', 'ta: {"a":1}\r\n', '\r\nevent: status\ndata: {"a":2}\n\n'),
      (e, d) => frames.push([e, d]),
    );
    expect(frames).toEqual([['status', '{"a":1}'], ['status', '{"a":2}']]);
  });
});
