/* ──────────────────────────────────────────────
   @eddi/core — an upload that reports its progress

   `fetch` cannot say how much of a body has gone up; XMLHttpRequest is the one
   browser API that can. This is it in the shape of a `fetch`, so an upload keeps
   its client's token handling, retry and errors.
   ────────────────────────────────────────────── */

/** Rejects a cancelled or broken request the way `fetch` does. */
const cancelled = () => new DOMException("The upload was cancelled", "AbortError");

/**
 * A `fetch` over XMLHttpRequest for one multipart upload.
 *
 * `init.signal` aborts the upload while bytes are going up. Once all of them
 * have arrived the server stores the file whether or not anyone listens, so the
 * request is left to finish: its answer names the stored file, which is the only
 * way the caller can delete it again. A caller therefore still checks its signal
 * when the promise resolves.
 */
export function xhrUpload(onProgress: (fraction: number) => void) {
  return (url: string, init: RequestInit = {}): Promise<Response> =>
    new Promise((resolve, reject) => {
      const signal = init.signal;
      if (signal?.aborted) {
        reject(cancelled());
        return;
      }
      const xhr = new XMLHttpRequest();
      let allSent = false;
      signal?.addEventListener("abort", () => { if (!allSent) xhr.abort(); }, { once: true });
      xhr.open(init.method ?? "POST", url);
      const headers = init.headers ?? {};
      const pairs = headers instanceof Headers || Array.isArray(headers) ? new Headers(headers).entries() : Object.entries(headers);
      for (const [name, value] of pairs) xhr.setRequestHeader(name, value);
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable && e.total > 0) onProgress(Math.min(1, e.loaded / e.total));
      };
      xhr.upload.onload = () => {
        allSent = true;
      };
      xhr.onerror = () => reject(new TypeError("Network error: unable to reach server"));
      xhr.onabort = () => reject(cancelled());
      xhr.onload = () =>
        resolve(
          new Response(xhr.status === 204 ? null : xhr.responseText, {
            status: xhr.status,
            statusText: xhr.statusText,
            headers: { "Content-Type": xhr.getResponseHeader("Content-Type") ?? "application/json" },
          }),
        );
      xhr.send(init.body as XMLHttpRequestBodyInit);
    });
}
