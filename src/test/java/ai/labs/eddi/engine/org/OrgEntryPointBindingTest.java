/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build guard (plan §14.2): every REST resource and every MCP tool class says
 * which plane it belongs to, so a new entry point cannot run without an org
 * binding by accident.
 * <ul>
 * <li>Org-plane classes carry {@link OrgBound}: {@link OrgBoundInterceptor}
 * binds the request's org around every business method.</li>
 * <li>Platform-plane classes carry {@link PlatformPlane} with a reason, and the
 * list of them is pinned here, so adding one is a reviewed decision.</li>
 * </ul>
 * The binding must sit on the implementation class: an interceptor binding on
 * an {@code IRest*} interface is not inherited by its implementation (plan
 * §3.2).
 * <p>
 * The plan schedules the build guards as report-only in Phase 1. This one fails
 * the build already, because every entry point is classified as of this change.
 */
class OrgEntryPointBindingTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    private static final Pattern REST_IMPL = Pattern.compile("class \\w+(<[^>{]*>)?\\s+(extends [^{]*?\\s)?implements [^{]*\\bIRest\\w+");
    private static final Pattern CLASS_PATH = Pattern.compile("(?m)^@Path\\(");
    private static final Pattern TOP_LEVEL_CLASS = Pattern.compile("(?m)^(public |protected )?(final |abstract |sealed |non-sealed )*class ");
    /**
     * An MCP feature method: a tool, a resource, a resource template or a prompt.
     */
    private static final Pattern MCP_FEATURE = Pattern.compile("(?m)^\\s+@(Tool|Resource|ResourceTemplate|Prompt)\\(");
    private static final Pattern MCP_IMPORT = Pattern
            .compile("import io\\.quarkiverse\\.mcp\\.server\\.(\\*|Tool|Resource|ResourceTemplate|Prompt);");
    private static final Pattern SCHEDULED = Pattern.compile("(?m)^\\s+@(io\\.quarkus\\.scheduler\\.)?Scheduled\\b");
    /** A {@code StartupEvent} observer's parameter list, up to its body's brace. */
    private static final Pattern STARTUP_OBSERVER = Pattern
            .compile(
                    "@Observes(\\([^)]*\\))?\\s*(@Priority\\((?:[^()]|\\([^()]*\\))*\\)\\s*)?(final\\s+)?(\\w+\\.)*StartupEvent\\s+\\w+(\\s*,(?:[^()]|\\([^()]*\\))*)?\\)"
                            + "(\\s*throws[^{]*)?\\s*\\{");
    private static final Pattern SHUTDOWN_OBSERVER = Pattern
            .compile("@Observes(\\([^)]*\\))?\\s*(@Priority\\((?:[^()]|\\([^()]*\\))*\\)\\s*)?(final\\s+)?(\\w+\\.)*ShutdownEvent\\s");
    /**
     * The brace that opens a method body ends its line; one in "${config}" does
     * not.
     */
    private static final Pattern METHOD_BODY = Pattern.compile("(?m)\\{\\s*$");
    private static final Pattern PLATFORM = Pattern.compile("(?m)^@PlatformPlane\\(\"([^\"]+)\"\\)\\s*$");
    private static final Pattern ORG_BOUND = Pattern.compile("(?m)^@OrgBound\\s*$");
    /** The end of whatever precedes a class's own annotations. */
    private static final Pattern BEFORE_HEADER = Pattern.compile("(?m)^(import .*;|package .*;|\\}|\\s*\\*/)\\s*$");

    /** Classes that implement an IRest* interface without being a resource. */
    private static final List<String> NOT_RESOURCES = List.of("RestInterfaceFactory",
            // the shared delegate the IRest*Store resources call; not a bean, no @Path
            "RestVersionInfo");

    /**
     * The platform-plane entry points. Adding one here is a decision: the class
     * then runs without an org binding.
     */
    private static final List<String> PLATFORM_PLANE = List.of("McpDocResources", "McpDocTools", "McpVersionTools", "RestAuditCheckpoints",
            "RestBuildInfo",
            "RestClusterAdmin", "RestCoordinatorAdmin", "RestDocs", "RestTenantQuota", "RestUpdateCheck",
            "RestUserSurvey");

    private record Source(String name, String text) {
    }

    private static List<Source> sources() throws IOException {
        List<Source> all = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            files.filter(f -> f.toString().endsWith(".java")).filter(f -> !f.toString().replace('\\', '/').contains("/engine/org/"))
                    .forEach(f -> {
                        try {
                            String name = f.getFileName().toString().replace(".java", "");
                            all.add(new Source(name, Files.readString(f)));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        }
        return all;
    }

    private static boolean isEntryPoint(Source s) {
        boolean rest = REST_IMPL.matcher(s.text()).find() || CLASS_PATH.matcher(s.text()).find() && TOP_LEVEL_CLASS.matcher(s.text()).find();
        boolean mcp = MCP_IMPORT.matcher(s.text()).find() && MCP_FEATURE.matcher(s.text()).find();
        return (rest || mcp) && !NOT_RESOURCES.contains(s.name());
    }

    @Test
    void everyRestResourceAndMcpToolClassDeclaresItsPlane() throws IOException {
        List<String> unclassified = new ArrayList<>();
        List<String> both = new ArrayList<>();
        int entryPoints = 0;
        for (Source s : sources()) {
            if (!isEntryPoint(s)) {
                continue;
            }
            entryPoints++;
            boolean bound = isOrgBound(s);
            boolean platform = PLATFORM.matcher(classHeader(s)).find();
            if (!bound && !platform) {
                unclassified.add(s.name());
            }
            if (bound && platform) {
                both.add(s.name());
            }
        }
        assertTrue(entryPoints >= 100, "the scan found only " + entryPoints + " entry points; the patterns are probably broken");
        assertTrue(unclassified.isEmpty(), "Annotate each REST resource or MCP tool class with @OrgBound (org plane) or "
                + "@PlatformPlane(\"why\") (platform plane), on the implementation class: " + unclassified);
        assertTrue(both.isEmpty(), "A class is either @OrgBound or @PlatformPlane, not both: " + both);
    }

    @Test
    void thePlatformPlaneEntryPointsArePinnedAndEachSaysWhy() throws IOException {
        Map<String, String> found = new TreeMap<>();
        for (Source s : sources()) {
            if (!isEntryPoint(s)) {
                continue;
            }
            Matcher m = PLATFORM.matcher(classHeader(s));
            if (m.find()) {
                found.put(s.name(), m.group(1));
            }
        }
        assertEquals(PLATFORM_PLANE, List.copyOf(found.keySet()), "The platform-plane entry points changed. A new one runs without an org "
                + "binding: update PLATFORM_PLANE only after deciding that is right.");
        found.forEach((name, reason) -> assertTrue(reason.length() >= 20, name + " needs a reason that says why: '" + reason + "'"));
    }

    private static boolean isOrgBound(Source s) {
        return ORG_BOUND.matcher(classHeader(s)).find();
    }

    /**
     * The annotation block directly before the top-level class declaration. The
     * class-level bindings are read from here only, so a look-alike annotation on a
     * method or any other declaration never classifies a class.
     */
    private static String classHeader(Source s) {
        String text = s.text();
        Matcher cls = TOP_LEVEL_CLASS.matcher(text);
        if (!cls.find()) {
            return text;
        }
        String before = text.substring(0, cls.start());
        int from = 0;
        Matcher end = BEFORE_HEADER.matcher(before);
        while (end.find()) {
            from = end.end();
        }
        return before.substring(from);
    }

    /**
     * A scheduler thread has no request to resolve an org from, so a job on an
     * {@link OrgBound} class would fail closed in multi mode, and so would every
     * non-private helper it calls on itself, since ArC intercepts self-invocation.
     * Jobs live in their own bean and bind through {@link OrgJobs} (plan §7.4).
     */
    @Test
    void anOrgBoundClassHasNoScheduledMethod() throws IOException {
        List<String> scheduledOnOrgBound = new ArrayList<>();
        for (Source s : sources()) {
            if (isOrgBound(s) && SCHEDULED.matcher(s.text()).find()) {
                scheduledOnOrgBound.add(s.name());
            }
        }
        assertTrue(scheduledOnOrgBound.isEmpty(), "Move the @Scheduled methods of these @OrgBound classes to a job bean that binds "
                + "through OrgJobs: " + scheduledOnOrgBound);
    }

    /**
     * Every background entry point binds through {@link OrgJobs} as its first
     * statement (plan §7.4). Checked per method, not per file: a file that calls
     * {@code OrgJobs} somewhere says nothing about its other jobs.
     */
    @Test
    void everyScheduledJobAndStartupObserverBindsThroughOrgJobsFirst() throws IOException {
        List<String> unbound = new ArrayList<>();
        int scheduled = 0;
        int startup = 0;
        for (Source s : sources()) {
            Matcher job = SCHEDULED.matcher(s.text());
            while (job.find()) {
                scheduled++;
                Matcher body = METHOD_BODY.matcher(s.text());
                if (!body.find(job.end()) || !bindsFirst(s.text(), body.end())) {
                    unbound.add(s.name() + " (@Scheduled at offset " + job.start() + ")");
                }
            }
            Matcher observer = STARTUP_OBSERVER.matcher(s.text());
            while (observer.find()) {
                startup++;
                if (!bindsFirst(s.text(), observer.end())) {
                    unbound.add(s.name() + " (StartupEvent observer at offset " + observer.start() + ")");
                }
            }
        }
        // the counts after the merge with main: a pattern that stops seeing some of
        // them fails
        // here
        assertTrue(scheduled >= 32, "the scan found only " + scheduled + " @Scheduled methods; the pattern is probably broken");
        assertTrue(startup >= 37, "the scan found only " + startup + " StartupEvent observers; the pattern is probably broken");
        assertTrue(unbound.isEmpty(), "Start each @Scheduled method and StartupEvent observer with OrgJobs.run(\"job:…\" or "
                + "\"startup:…\", …): a background thread has no request to bind an org from (plan §7.4): " + unbound);
    }

    /**
     * The {@code ShutdownEvent} observers, which run on a thread without an org as
     * well. They cannot bind through {@link OrgJobs}: what they finish belongs to
     * the org that started it. A class listed here that has no observer is allowed,
     * since it may get one in another change; an observer that is not listed fails.
     */
    private static final Map<String, String> SHUTDOWN_OBSERVERS = Map.of(
            "AuditLedgerService", "writes one ledger for the deployment, not split by org yet",
            "DocumentJobSweeper", "sets a flag",
            "DocumentModalityBridge", "settles each call under the org captured when it started",
            "GracefulShutdownService", "waits for running turns",
            "RagSourceIngestionService", "closes its runs by id in one collection, not split by org yet",
            "SseStreams", "closes streams");

    @Test
    void theShutdownObserversArePinnedAndEachSaysHowItTreatsTheOrg() throws IOException {
        List<String> found = sources().stream().filter(s -> SHUTDOWN_OBSERVER.matcher(s.text()).find()).map(Source::name).sorted().toList();
        assertTrue(found.contains("GracefulShutdownService"), "the scan misses a known observer; the pattern is probably broken: " + found);
        List<String> unlisted = found.stream().filter(name -> !SHUTDOWN_OBSERVERS.containsKey(name)).toList();
        assertEquals(List.of(), unlisted, "The ShutdownEvent observers changed. The shutdown "
                + "thread has no org: work on org data must be restored to the org that started it (OrgPropagation.capture()). Add the "
                + "class here with how it does that.");
    }

    /**
     * Whether the first statement after {@code bodyStart} enters {@link OrgJobs}.
     */
    private static boolean bindsFirst(String text, int bodyStart) {
        String rest = text.substring(bodyStart).stripLeading();
        return rest.startsWith("OrgJobs.run(") || rest.startsWith("OrgJobs.call(") || rest.startsWith("return OrgJobs.call(");
    }

    private static final String HEAD = "package x;\n\nimport a.B;\n\n";

    @Test
    void theStartupObserverScanMatchesSingleAndMultiParameterObservers() {
        assertTrue(STARTUP_OBSERVER.matcher("void on(@Observes StartupEvent event) {").find());
        assertTrue(STARTUP_OBSERVER.matcher("void on(@Observes @Priority(10) StartupEvent event, Instance<Foo> foos) {").find());
        assertTrue(STARTUP_OBSERVER.matcher("void on(@Observes StartupEvent event, @Named(\"x\") Foo foo, Bar bar) throws Exception {").find());
        assertTrue(!STARTUP_OBSERVER.matcher("void on(@Observes ShutdownEvent event) {").find());
    }
    @Test
    void aMethodLevelLookAlikeDoesNotClassifyAClass() {
        Source methodOnly = new Source("RestFoo", HEAD + "@Path(\"/foo\")\npublic class RestFoo implements IRestFoo {\n\n@OrgBound\n"
                + "@PlatformPlane(\"a reason that is long enough\")\n    public void b() {\n    }\n}\n");
        assertTrue(!isOrgBound(methodOnly), "an @OrgBound on a method must not classify the class");
        assertTrue(!PLATFORM.matcher(classHeader(methodOnly)).find(), "a @PlatformPlane on a method must not classify the class");
        Source classLevel = new Source("RestBar", HEAD + "/** doc. */\n@Path(\"/bar\")\n@OrgBound\npublic class RestBar implements IRestBar {\n}\n");
        assertTrue(isOrgBound(classLevel));
    }

    /** Code that runs outside resource methods (plan Appendix A.12). */
    private static final Pattern OUTSIDE_RESOURCE_METHODS = Pattern.compile(
            "implements[^{]*\\b(ContainerRequestFilter|ContainerResponseFilter|SecurityIdentityAugmentor|ExceptionMapper"
                    + "|ReaderInterceptor|WriterInterceptor|MessageBodyReader|MessageBodyWriter|HttpAuthenticationMechanism"
                    + "|InitialResponseInfo|ToolFilter)\\b"
                    + "|@Server(Request|Response)Filter|@ServerExceptionMapper|@Observes\\s+(Router|Filters)\\b|@Route\\(");
    private static final Pattern BINDS_REQUEST = Pattern.compile("orgRequest\\.(runBound|callBound)\\(");
    private static final Pattern NEUTRAL = Pattern.compile("(?m)^@OrgNeutral\\(\"([^\"]+)\"\\)\\s*$");

    @Test
    void everyFilterMapperAugmentorAndRouteSaysHowItTreatsTheOrg() throws IOException {
        List<String> unclassified = new ArrayList<>();
        int found = 0;
        for (Source s : sources()) {
            if (!OUTSIDE_RESOURCE_METHODS.matcher(s.text()).find() || isEntryPoint(s)) {
                continue;
            }
            found++;
            Matcher neutral = NEUTRAL.matcher(s.text());
            boolean classified = BINDS_REQUEST.matcher(s.text()).find() || PLATFORM.matcher(s.text()).find()
                    || neutral.find() && neutral.group(1).length() >= 20;
            if (!classified) {
                unclassified.add(s.name());
            }
        }
        assertTrue(found >= 25, "the scan found only " + found + " filters, mappers and routes; the pattern is probably broken");
        assertTrue(unclassified.isEmpty(), "Code outside resource methods runs without the resource's org binding (plan §6.2). "
                + "Bind the work that touches org data with OrgRequest.runBound/callBound, or mark the class "
                + "@OrgNeutral(\"why it touches no org data\") or @PlatformPlane(\"why\"): " + unclassified);
    }

    @Test
    void noRestInterfaceCarriesTheBinding() throws IOException {
        List<String> onInterfaces = new ArrayList<>();
        for (Source s : sources()) {
            if (s.name().startsWith("IRest") && (s.text().contains("@OrgBound") || s.text().contains("@PlatformPlane"))) {
                onInterfaces.add(s.name());
            }
        }
        assertTrue(onInterfaces.isEmpty(), "Interceptor bindings on an IRest* interface are not inherited by the implementation; "
                + "annotate the implementation class instead: " + onInterfaces);
    }
}
