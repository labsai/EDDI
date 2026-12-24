## 🐛 fix(documents): slow pages and slow models no longer cost the turn (2026-12-24)

**Repo:** EDDI (`fix/document-rendering-live-findings`)

Live tests on MongoDB and PostgreSQL ran the document tools, the team libraries and their operator surfaces. This change repairs what they found where a turn draws, describes and reads documents.

### Document work in a turn

- **A slow description or transcription model no longer costs the whole turn.** The bridge waited up to 120 seconds, a turn is abandoned after 60 by default, so the turn ended without an answer and the main model was never asked. The turn now waits for it at most half of the time it has left; what does not fit is a placeholder that says so, and what was described is stored for the next turn. 60 seconds per call and 120 per pass stay as the upper bounds. A call that ends after its conversation is gone is still charged to the owner of a document in a personal library, and a call the shutdown ends is settled as the organization that made it (only `eddi.org.mode=multi`, which this release does not offer, could tell the difference).
- **A single call longer than that is not thrown away.** It runs on without its turn, its text is stored, and asking again finds it or waits for the same call. It is charged once, at its real usage, or at the estimate when it fails or the node stops. At most 8 per node run on; nothing is stored for a file deleted meanwhile.
- **Drawing pages has the same bound**, for all files of a message together, waiting for a free render thread included. Before, a healthy 20-page scan at two seconds a page was never drawn again, because the page being drawn when the 30 seconds ended counted as too slow.
- **A page that is too slow costs only itself.** It used to end rendering for the whole document. Pages nobody tried come first, then those cut off, then those that failed; only a page that had nearly the operator's whole limit to itself, without what opening the file took, is given up for good, and named in the manifest with the limit it had, where the entries of several instances are joined, never overwritten because the store could not be read; it is tried again once the operator raises that limit by more than a quarter; one that a turn cannot finish is left alone for 30 minutes. A document where one page after the other is too slow is still stopped: after four in a row without any drawing kept (every page of a shorter document), reads of several pages draw nothing for up to 30 minutes. Once four pages are given up for good and nothing was ever drawn, that has no end, and past 20 the document is not rendered any more.
- **What one node counted is not lost to another's timeout.** Of two versions of a manifest, the better image count and the better list of embedded files stay, with the warning that belongs to them; a warning of a count that failed used to stay for good. A writer of a manifest waits at most five seconds for another one of its node that hangs in the store.
- **Pages already drawn are shown in every such state**, and the placeholder names the limit that was reached: the document's, not the read's.
- **One page with a huge drawing program no longer costs the whole part.** It used up the decode budget, and the model was told "those pages have no extractable text". The other pages now arrive and that one is named. The budget is unchanged. When a part cannot be read, its real reason is given, and logged as a warning.
- **`eddi.documents.structure.read-deadline-seconds` takes effect in a turn.** Finding a PDF's structure, counting its images, listing its files and reading a part had a fixed 60 seconds each. They now have 60 seconds, or what the turn has left when a longer `systemRuntime.agentTimeoutInSeconds` gives more, and never more than that setting (600). With the defaults nothing changes; a value below 60 now shortens them.
- **At the limit of stored renderings, the stored ones are shown.** They were replaced by the placeholder too.
- **A damaged page is named** where a PDF is read as text and figures, not handed on as an empty picture or left out. The note is not searched or indexed. A blank page is still a blank page.
- **A PDF with only an owner password** gave its text through one tool and "encrypted, upload a copy without a password" through another. The text is still delivered, now with a note that tables, figures and audio cannot be read; the tools that refuse the file say the same.
- `docs/metrics.md` lists the block types it lacked.

### Design decisions

- **Half of the turn, not a fixed reserve.** How long the main model takes is not known. A fixed reserve leaves nothing for the document work in a short turn and wastes a long one. The end of the turn is a transient value on the conversation memory, set by `ConversationStepRunner`; the turn's own handling is unchanged.
- **A call that outlives its turn settles itself.** The turn only waits for its result, so its charge, the release of its hold and the stored text cannot depend on who is still there. Which calls run is known per node: a next turn on another node sends its own.
- **The bridge keeps its rule that a call is only started when one as long as the longest of the turn still fits.** A slow first call can therefore end the descriptions early, but a call that is cut brings nothing to its turn.

### After merging main

- A bridge call that brings no answer is charged at the estimate that also counts configured image prompts, which arrived from main while the charge moved into the call itself.
- `DocumentManifestNodesIT` names its two databases with `Named` instead of an unused test parameter.

### After review

- **The time for drawing is counted when the drawing starts.** It was fixed before the file was read, so reading and then drawing could together pass the half of the turn. `RenderTime` now carries the end of that share, and the executor's 2 second grace no longer reaches past it.
- A description call admitted before a slow cache lookup is waited for only as long as the pass still has.
- **A call settled after its turn names a user only when the store can say the file still does.** When the owner cannot be read, the team and the tenant pay. The erasure guard does not cover this: it judges a charge by when it is incurred, and a settlement comes after the erasure. A store outage at that moment therefore costs that user's daily counter the call.
- **One failed write no longer loses a paid description.** A busy lock or a failed database call is tried twice more, 200 ms apart; a file that is gone, refused, damaged or full is not.
- `docs/configuration-reference.md`: what a rolling upgrade does to page-level render stops, and the exact rule for giving a page up.
