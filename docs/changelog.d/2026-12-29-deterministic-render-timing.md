## 🧪 test(documents): the render tests that measured the machine decide their own timing (2026-12-29)

**Repo:** EDDI (`test/deterministic-render-timing`)

### What changed and why

Two tests failed CI at random, on pull requests that had nothing to do with rendering.

- `DocumentStructureServiceRenderTest.healthyPagesOverSeveralReads` timed one real page and allowed
  three and a half times that for eight. When the machine got faster afterwards, all eight fitted
  and nothing was cut. It and `healthyPagesOverSeveralTurns` now run the real renderer on a played
  clock (`RenderFixtures.drawingOneImageIn`): a page takes ten minutes of it, a read has 35, so the
  reads always end after 3, 6 and 8 pages.
- `RenderExecutorTest.queueWaitIsItsOwnLimit` got `Busy` for a render on a free thread. That was a
  fault of `RenderExecutor`, not of the test: a render its caller had given up on kept its place in
  the queue, so the next one was refused at once. It was fixed with `withdrawnRenderFreesItsPlace`
  the same day; the failing run did not have the fix yet. The test still relied on a thread
  starting within two seconds. It is now two tests: the thread is held until the caller has its
  answer, and `queueWaitDoesNotLimitTheWork` starts the queue wait only once the work runs.

- Repeated on a fully loaded machine, `flagStopsCooperatingRender` and
  `uncooperativeRenderIsAbandoned` failed too: a thread had to start within 200 to 300 ms. No test
  of `RenderExecutorTest` has such a margin any more. A limit that must not end a test is an hour,
  and what must not wait is caught by a 60-second bound that only a hanging caller reaches.
  `timeoutDisables` plays its slow page as well; that a page which really never ends is stopped is
  covered by `PdfPageRendererTest.loopingPageTimesOut`.

### Design decisions

- `RenderExecutor` has one new package-private constructor that takes its threads, so that a test decides when
  work is taken. Its behaviour is unchanged, and `DocumentStructureService` is not touched.
- `RenderFixtures.slowPages`, which existed only to be measured, is gone.

**Files:** [`RenderExecutor.java`](../../src/main/java/ai/labs/eddi/modules/ingestion/extract/RenderExecutor.java),
[`RenderExecutorTest.java`](../../src/test/java/ai/labs/eddi/modules/ingestion/extract/RenderExecutorTest.java),
[`RenderFixtures.java`](../../src/test/java/ai/labs/eddi/modules/ingestion/extract/RenderFixtures.java),
[`DocumentStructureServiceRenderTest.java`](../../src/test/java/ai/labs/eddi/engine/documents/DocumentStructureServiceRenderTest.java)
