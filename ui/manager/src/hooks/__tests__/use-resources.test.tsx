import { describe, expect, it, vi } from "vitest";
import { renderHook, waitFor, act } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router-dom";
import { ThemeProvider } from "@eddi/ui";
import { type ReactNode } from "react";
import { delay, http, HttpResponse } from "msw";
import { toast } from "sonner";
import { server } from "@eddi/app-kit/test/mocks/server";
import {
  useResourceDescriptors,
  useInfiniteResourceDescriptors,
  useResource,
  useResourceVersions,
  useCreateResource,
  useDeleteResource,
  useDuplicateResource,
} from "@/hooks/use-resources";

function createWrapper() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return function Wrapper({ children }: { children: ReactNode }) {
    return (
      <MemoryRouter>
        <QueryClientProvider client={queryClient}>
          <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
            {children}
          </ThemeProvider>
        </QueryClientProvider>
      </MemoryRouter>
    );
  };
}

describe("useResourceDescriptors", () => {
  it("fetches rules descriptors", async () => {
    const { result } = renderHook(
      () => useResourceDescriptors("rules"),
      { wrapper: createWrapper() }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toBeDefined();
    expect(Array.isArray(result.current.data)).toBe(true);
  });

  it("fetches llm descriptors", async () => {
    const { result } = renderHook(
      () => useResourceDescriptors("llm"),
      { wrapper: createWrapper() }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toBeDefined();
  });

  it("handles API error", async () => {
    server.use(
      http.get("*/rulestore/rulesets/descriptors", () => {
        return HttpResponse.json({}, { status: 500 });
      })
    );
    const { result } = renderHook(
      () => useResourceDescriptors("rules"),
      { wrapper: createWrapper() }
    );
    await waitFor(() => expect(result.current.isError).toBe(true));
  });
});

describe("useInfiniteResourceDescriptors", () => {
  it("does not show the previous type's rows while another type loads", async () => {
    let calls = 0;
    server.use(
      http.get("*/descriptors", async () => {
        calls += 1;
        if (calls > 1) await delay("infinite");
        return HttpResponse.json([]);
      })
    );
    const { result, rerender } = renderHook(
      ({ slug }: { slug: string }) => useInfiniteResourceDescriptors(slug),
      { wrapper: createWrapper(), initialProps: { slug: "rules" } }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    rerender({ slug: "llm" });
    await waitFor(() => expect(result.current.isFetching).toBe(true));
    expect(result.current.data).toBeUndefined();
    expect(result.current.isPlaceholderData).toBe(false);
  });

  it("keeps the previous page while a search within the same type loads", async () => {
    let calls = 0;
    server.use(
      http.get("*/descriptors", async () => {
        calls += 1;
        if (calls > 1) await delay("infinite");
        return HttpResponse.json([]);
      })
    );
    const { result, rerender } = renderHook(
      ({ filter }: { filter: string }) => useInfiniteResourceDescriptors("rules", filter),
      { wrapper: createWrapper(), initialProps: { filter: "" } }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    rerender({ filter: "abc" });
    await waitFor(() => expect(result.current.isFetching).toBe(true));
    expect(result.current.isPlaceholderData).toBe(true);
    expect(result.current.data).toBeDefined();
  });
});

describe("useResource", () => {
  it("fetches a single resource", async () => {
    const { result } = renderHook(
      () => useResource("rules", "beh1", 1),
      { wrapper: createWrapper() }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toBeDefined();
  });

  it("is disabled when id is empty", () => {
    const { result } = renderHook(
      () => useResource("rules", "", 0),
      { wrapper: createWrapper() }
    );
    expect(result.current.fetchStatus).toBe("idle");
  });
});

describe("useResourceVersions", () => {
  it("fetches versions for a resource", async () => {
    const { result } = renderHook(
      () => useResourceVersions("rules", "beh1"),
      { wrapper: createWrapper() }
    );
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toBeDefined();
  });

  it("is disabled when id is empty", () => {
    const { result } = renderHook(
      () => useResourceVersions("rules", ""),
      { wrapper: createWrapper() }
    );
    expect(result.current.fetchStatus).toBe("idle");
  });
});

describe("useCreateResource", () => {
  it("creates a resource", async () => {
    const { result } = renderHook(() => useCreateResource("rules"), {
      wrapper: createWrapper(),
    });
    await act(async () => {
      result.current.mutate({
        body: { behaviorGroups: [] },
      });
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data).toHaveProperty("location");
  });
});

describe("useDeleteResource", () => {
  it("deletes a resource", async () => {
    const { result } = renderHook(() => useDeleteResource("rules"), {
      wrapper: createWrapper(),
    });
    await act(async () => {
      result.current.mutate({ id: "beh1", version: 1 });
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
  });
});

describe("useDeleteResource — a knowledge base whose vectors stayed in its store", () => {
  it("says what was left behind and what to do, in a warning that stays until dismissed", async () => {
    const leftBehind =
      "The vectors of this knowledge base are still in its vector store. Open the secret's grant and they are removed.";
    server.use(
      http.delete("*/ragstore/rags/:id", () =>
        HttpResponse.json({ warnings: [leftBehind], code: "VECTORS_LEFT_BEHIND" }),
      ),
    );
    const warned = vi.spyOn(toast, "warning");
    const { result } = renderHook(() => useDeleteResource("rag"), { wrapper: createWrapper() });
    await act(async () => {
      result.current.mutate({ id: "kb1", version: 1 });
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(warned).toHaveBeenCalledWith(leftBehind, expect.objectContaining({ duration: Infinity, closeButton: true }));
    // An id would let the next deletion's warning take the place of this one.
    expect(warned.mock.calls[0]![1]).not.toHaveProperty("id");
    warned.mockRestore();
  });

  it("says nothing after an ordinary delete", async () => {
    const warned = vi.spyOn(toast, "warning");
    const { result } = renderHook(() => useDeleteResource("rules"), { wrapper: createWrapper() });
    await act(async () => {
      result.current.mutate({ id: "beh1", version: 1 });
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(warned).not.toHaveBeenCalled();
    warned.mockRestore();
  });
});

describe("useDuplicateResource", () => {
  it("duplicates a resource", async () => {
    const { result } = renderHook(() => useDuplicateResource("rules"), {
      wrapper: createWrapper(),
    });
    await act(async () => {
      result.current.mutate({ id: "beh1", version: 1 });
    });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
  });
});
