/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.ingestion.extract.PdfPageRenderer;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;

import java.util.function.Supplier;

/**
 * Probes once, at startup, whether this server can render PDF pages
 * ({@link PdfPageRenderer#availability()}): a container image without
 * fontconfig and fonts cannot. Without it, {@code images.pageRender} and
 * {@code tables.image} count as {@code NEVER}, the image tool says so, and this
 * logs one WARN. The probe renders a test page on the render executor, which
 * also warms PDFBox's font cache, so the first real render does not pay for the
 * font scan and time out. It runs on its own thread: startup does not wait.
 */
@ApplicationScoped
public class PageRenderAvailability {

    private static final Logger LOGGER = Logger.getLogger(PageRenderAvailability.class);

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:PageRenderAvailability.onStart", this::startProbe);
    }

    private void startProbe() {
        Thread probe = new Thread(OrgPropagation.wrap((Runnable) () -> report(PdfPageRenderer::availability)), "eddi-pdf-render-probe");
        probe.setDaemon(true);
        probe.start();
    }

    /**
     * Runs the probe and logs its answer: one WARN when rendering is unavailable.
     */
    static PdfPageRenderer.Availability report(Supplier<PdfPageRenderer.Availability> probe) {
        PdfPageRenderer.Availability availability;
        try {
            availability = probe.get();
        } catch (RuntimeException e) {
            availability = new PdfPageRenderer.Availability(false, e.getClass().getSimpleName());
        }
        if (availability.available()) {
            LOGGER.info("PDF page rendering is available");
        } else {
            LOGGER.warnf("PDF page rendering is not available on this server (%s): documents.images.pageRender and documents.tables.image "
                    + "are treated as NEVER. The container image needs fontconfig and a font family.", availability.reason());
        }
        return availability;
    }
}
