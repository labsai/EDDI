/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.EmbeddedFileInfo;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("what two versions of a manifest say together, and how long a drawing's end holds")
class RenderVerdictsTest {

    private static final String OLD_PAGE = "Drawing these pages of this PDF took too long, so they are no longer rendered as images: 3.";
    private static final String OLD_DOCUMENT = "Rendering a page of this PDF took too long, so its pages are no longer rendered as images.";

    private static String page(int page, int seconds) {
        return RenderVerdicts.slowPage(page, Duration.ofSeconds(seconds));
    }

    private static List<String> under(int seconds, String... warnings) {
        return RenderVerdicts.of(List.of(warnings)).under(Duration.ofSeconds(seconds)).warnings();
    }

    @Test
    @DisplayName("a page counts under the longest limit it had, and holds until the limit is raised by more than a quarter")
    void pagesHold() {
        String[] both = {page(5, 30), page(7, 60), page(5, 20)};
        assertEquals(List.of("Drawing these pages of this PDF took longer than 30 seconds, so they are no longer rendered as images: 5.",
                "Drawing these pages of this PDF took longer than 60 seconds, so they are no longer rendered as images: 7."), under(37, both));
        assertEquals(List.of(page(7, 60)), under(38, both));
        assertEquals(List.of(), under(76, both));
        assertEquals(2, under(5, both).size(), "a shorter limit changes nothing");
    }

    @Test
    @DisplayName("what was judged before the limit was recorded stays")
    void olderEntriesHold() {
        assertTrue(RenderVerdicts.isOne(OLD_PAGE) && RenderVerdicts.isOne(OLD_DOCUMENT));
        assertEquals(List.of(OLD_PAGE), under(600, OLD_PAGE));
        assertEquals(List.of(OLD_DOCUMENT), under(600, OLD_DOCUMENT, page(5, 30)));
        assertFalse(RenderVerdicts.isOne("This PDF has no text layer."));
    }

    @Test
    @DisplayName("one second is written, and read, in the singular")
    void oneSecond() {
        assertEquals(List.of("Drawing these pages of this PDF took longer than 1 second, so they are no longer rendered as images: 5."),
                under(1, page(5, 1)));
    }

    @Test
    @DisplayName("numbers no page and no limit can have: the page is passed over, the limit is one nobody knows; nothing is thrown")
    void longNumbers() {
        String none = "99999999999999999999";
        assertEquals(List.of(page(4, 30)), under(30, "Drawing these pages of this PDF took longer than 30 seconds, so they are no longer "
                + "rendered as images: 1234567890123, 4, " + none + "."));
        assertEquals(List.of(OLD_PAGE), under(600, OLD_PAGE.replace("too long", "longer than " + none + " seconds")));
        assertEquals(List.of(OLD_DOCUMENT), under(600, OLD_DOCUMENT.replace("too long", "longer than " + none + " seconds")));
    }

    @Test
    @DisplayName("more than twenty pages end the document, under the limit that many had; the pages judged under a longer one stay named")
    void manyPages() {
        List<String> warnings = new ArrayList<>(IntStream.rangeClosed(1, 20).mapToObj(page -> page(page, 30)).toList());
        assertEquals(RenderVerdicts.NONE, RenderVerdicts.of(warnings).disabledUnder());
        warnings.add(page(21, 120));
        RenderVerdicts all = RenderVerdicts.of(warnings);
        assertEquals(30, all.disabledUnder());
        assertEquals(Set.of(21), all.pages().keySet());
        assertEquals(all, RenderVerdicts.of(all.warnings()), "as it is stored");
        assertEquals(List.of(page(21, 120)), all.under(Duration.ofSeconds(120)).warnings());
        assertEquals(List.of(RenderVerdicts.disabled(Duration.ofSeconds(60))),
                RenderVerdicts.of(List.of(RenderVerdicts.disabled(Duration.ofSeconds(60)), page(4, 60), page(5, 30))).warnings());
    }

    // --- joining two versions ---

    private static DocumentManifest version(int images, int audio, List<String> repeated, boolean listed, String... warnings) {
        List<EmbeddedFileInfo> files = List.of();
        return new DocumentManifest(null, "sha", 3, SplitStrategy.PAGES, List.of(new DocumentUnit("u1", "All", 1, null, 1, 3, 100, images, 0, audio)),
                files, List.of(warnings), repeated, listed);
    }

    private static void assertJoined(DocumentManifest wins, DocumentManifest loses) {
        for (DocumentManifest joined : List.of(DocumentStructureService.merged(wins, loses), DocumentStructureService.merged(loses, wins))) {
            assertEquals(wins.units(), joined.units());
            assertEquals(wins.repeatedImages(), joined.repeatedImages());
            assertEquals(wins.embeddedFilesListed(), joined.embeddedFilesListed());
            assertEquals(Set.copyOf(wins.warnings()), Set.copyOf(joined.warnings()));
        }
    }

    @Test
    @DisplayName("a count of the images that was made wins over one that could not be, or only partly, with its warning")
    void imageCounts() {
        DocumentManifest none = version(0, 0, null, false);
        DocumentManifest failed = version(0, 0, List.of(), false, DocumentStructureService.WARNING_IMAGES_NOT_COUNTED);
        DocumentManifest partly = version(2, 0, List.of("a"), false, DocumentStructureService.WARNING_IMAGES_PARTLY_COUNTED);
        DocumentManifest all = version(5, 0, List.of("a", "b"), false);
        assertJoined(all, failed);
        assertJoined(all, partly);
        assertJoined(partly, failed);
        assertJoined(failed, none);
    }

    @Test
    @DisplayName("a list of the embedded files that was made wins over one that could not be, or only partly, with its warning")
    void fileLists() {
        DocumentManifest failed = version(0, 0, null, true, DocumentStructureService.WARNING_FILES_NOT_LISTED);
        DocumentManifest partly = version(0, 1, null, true, DocumentStructureService.WARNING_FILES_PARTLY_LISTED);
        DocumentManifest all = version(0, 4, null, true);
        assertJoined(all, failed);
        assertJoined(all, partly);
        assertJoined(partly, failed);
        assertJoined(failed, version(0, 0, null, false));
    }
}
