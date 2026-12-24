import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createAttachmentApi, PROGRESS_MIN_BYTES } from "./attachments";
import { ApiError, errorPayload, HttpClient } from "./http";

/** An XMLHttpRequest the test answers. */
class FakeXhr {
  static sent: FakeXhr[] = [];
  status = 0;
  statusText = "";
  responseText = "";
  aborted = false;
  url = "";
  headers: Record<string, string> = {};
  upload: { onprogress?: (e: object) => void; onload?: () => void } = {};
  onload?: () => void;
  onerror?: () => void;
  onabort?: () => void;
  open(_method: string, url: string) {
    this.url = url;
  }
  setRequestHeader(name: string, value: string) {
    this.headers[name.toLowerCase()] = value;
  }
  getResponseHeader() {
    return "application/json";
  }
  send() {
    FakeXhr.sent.push(this);
  }
  abort() {
    this.aborted = true;
    this.onabort?.();
  }
  answer(status: number, body: unknown) {
    this.status = status;
    this.responseText = JSON.stringify(body);
    this.onload?.();
  }
}

const big = () => new File([new Uint8Array(PROGRESS_MIN_BYTES)], "big.pdf", { type: "application/pdf" });
const client = (fetchImpl = vi.fn()) =>
  createAttachmentApi(new HttpClient({ baseUrl: "http://eddi.test", fetch: fetchImpl, auth: { getToken: () => "tok" } }));

beforeEach(() => {
  FakeXhr.sent = [];
  vi.stubGlobal("XMLHttpRequest", FakeXhr);
});
afterEach(() => vi.unstubAllGlobals());

const sent = async (n = 1) => {
  await vi.waitFor(() => expect(FakeXhr.sent).toHaveLength(n));
  return FakeXhr.sent[n - 1]!;
};

describe("uploadAttachment with progress", () => {
  it("reports what went up and sends the client's token", async () => {
    const onProgress = vi.fn();
    const upload = client().uploadAttachment("c1", big(), { onProgress });
    const xhr = await sent();
    expect(xhr.url).toBe("http://eddi.test/conversations/c1/attachments");
    expect(xhr.headers.authorization).toBe("Bearer tok");
    xhr.upload.onprogress?.({ lengthComputable: true, loaded: 1, total: 4 });
    expect(onProgress).toHaveBeenCalledWith(0.25);
    xhr.answer(201, { storageRef: "r1", fileName: "big.pdf", processingState: "queued" });
    await expect(upload).resolves.toMatchObject({ storageRef: "r1", processingState: "queued" });
  });

  it("rejects a refusal with the server's code and quota", async () => {
    const upload = client().uploadAttachment("c1", big(), { onProgress: vi.fn() });
    (await sent()).answer(400, { error: "full", code: "ATTACHMENT_REJECTED", quota: "user" });
    const err = await upload.catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(errorPayload(err)).toEqual({ code: "ATTACHMENT_REJECTED", message: "full", quota: "user" });
  });

  it("aborts while bytes go up", async () => {
    const controller = new AbortController();
    const upload = client().uploadAttachment("c1", big(), { onProgress: vi.fn(), signal: controller.signal });
    const xhr = await sent();
    controller.abort();
    expect(xhr.aborted).toBe(true);
    await expect(upload).rejects.toMatchObject({ name: "AbortError" });
  });

  it("waits for the answer once everything was sent, so the stored file can be deleted", async () => {
    const controller = new AbortController();
    const upload = client().uploadAttachment("c1", big(), { onProgress: vi.fn(), signal: controller.signal });
    const xhr = await sent();
    xhr.upload.onload?.();
    controller.abort();
    expect(xhr.aborted).toBe(false);
    xhr.answer(201, { storageRef: "late" });
    await expect(upload).resolves.toMatchObject({ storageRef: "late" });
  });
});

describe("cancelling a small upload", () => {
  const small = () => new File(["x"], "note.txt", { type: "text/plain" });

  it("lets the request finish, so a file the server has already can be deleted", async () => {
    const controller = new AbortController();
    let answer: (r: Response) => void = () => {};
    const fetchImpl = vi.fn((_url: string, _init?: RequestInit) => new Promise<Response>((resolve) => (answer = resolve)));
    const upload = client(fetchImpl).uploadAttachment("c1", small(), { onProgress: vi.fn(), signal: controller.signal });
    await vi.waitFor(() => expect(fetchImpl).toHaveBeenCalled());
    expect(fetchImpl.mock.calls[0]![1]?.signal).toBeUndefined();
    controller.abort();
    answer(new Response(JSON.stringify({ storageRef: "late" }), { status: 201 }));
    await expect(upload).resolves.toMatchObject({ storageRef: "late" });
  });

  it("sends nothing when it was cancelled before", async () => {
    const fetchImpl = vi.fn();
    const upload = client(fetchImpl).uploadAttachment("c1", small(), { signal: AbortSignal.abort() });
    await expect(upload).rejects.toMatchObject({ name: "AbortError" });
    expect(fetchImpl).not.toHaveBeenCalled();
  });
});

describe("uploadAttachmentFromUrl", () => {
  it("hands the link to the server and never opens it", async () => {
    const fetchImpl = vi.fn(async () => new Response(JSON.stringify({ storageRef: "r2" }), { status: 201 }));
    await client(fetchImpl).uploadAttachmentFromUrl("c1", "https://files.example/a.pdf");
    expect(fetchImpl).toHaveBeenCalledTimes(1);
    const [url, init] = fetchImpl.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("http://eddi.test/conversations/c1/attachments/from-url");
    expect(init.method).toBe("POST");
    expect(JSON.parse(String(init.body))).toEqual({ url: "https://files.example/a.pdf" });
  });
});
